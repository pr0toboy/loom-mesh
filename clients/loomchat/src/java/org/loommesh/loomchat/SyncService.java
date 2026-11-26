package org.loommesh.loomchat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/** Keeps the Matrix /sync long-poll running while the app is in the background, so new
 *  messages are already on the phone when it is opened. The page drains the queue via Pont. */
public class SyncService extends Service {
    private static final Object LOCK = new Object();
    private static final List<String> queue = new ArrayList<>();
    private static volatile String error = "";
    private static volatile Runnable ping;
    private static volatile int gen = 0;
    private static volatile String lastQueued = null;
    private static Context app;
    private int workerGen = -1;
    private Thread worker;

    static void setPing(Runnable r) { ping = r; }
    static volatile int visible = 0;
    private static final java.util.Set<Integer> posted = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    static void clearMessages(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        synchronized (posted) { for (int id : posted) nm.cancel(id); posted.clear(); }
    }
    private static volatile org.json.JSONObject names = new org.json.JSONObject();
    static void setNames(String json) { try { names = new org.json.JSONObject(json); } catch (Exception e) { } }

    /** Posts one notification per room for new messages from others, only while no LoomChat screen is visible. */
    private void notifyNew(String body, String self, boolean initial) {
        if (initial || visible > 0) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel("msg", "Messages", NotificationManager.IMPORTANCE_HIGH));
            org.json.JSONObject join = new org.json.JSONObject(body).optJSONObject("rooms");
            join = join == null ? null : join.optJSONObject("join");
            if (join == null) return;
            for (java.util.Iterator<String> it = join.keys(); it.hasNext();) {
                String room = it.next();
                org.json.JSONObject tl = join.getJSONObject(room).optJSONObject("timeline");
                org.json.JSONArray evs = tl == null ? null : tl.optJSONArray("events");
                if (evs == null) continue;
                SharedPreferences np = getSharedPreferences("notified", MODE_PRIVATE);
                String seen = np.getString(room, ""), lastId = null;
                String last = null; int count = 0;
                for (int i = 0; i < evs.length(); i++) {
                    org.json.JSONObject ev = evs.getJSONObject(i);
                    // Already notified before a service restart: everything up to it is old.
                    if (!seen.isEmpty() && seen.equals(ev.optString("event_id"))) { last = null; count = 0; lastId = null; continue; }
                    if (!"m.room.message".equals(ev.optString("type")) || self.equals(ev.optString("sender"))) continue;
                    org.json.JSONObject c = ev.optJSONObject("content");
                    if (c == null || c.has("m.relates_to") && "m.replace".equals(c.getJSONObject("m.relates_to").optString("rel_type"))) continue;
                    String t = c.optString("msgtype");
                    last = "m.image".equals(t) ? "Image" : "m.file".equals(t) ? "File: " + c.optString("body") : c.optString("body");
                    count++; lastId = ev.optString("event_id");
                }
                if (last == null) continue;
                if (lastId != null && !lastId.isEmpty()) np.edit().putString(room, lastId).apply();
                String title = names.optString(room, "LoomChat");
                Intent open = new Intent(this, MainActivity.class).setAction(Intent.ACTION_VIEW).putExtra("room", room)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent pi = PendingIntent.getActivity(this, room.hashCode(), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                if (last.length() > 300) last = last.substring(0, 300) + "…";
                Notification n = new Notification.Builder(this, "msg").setSmallIcon(R.mipmap.ic_launcher)
                        .setContentTitle(title).setContentText(last).setStyle(new Notification.BigTextStyle().bigText(last))
                        .setContentIntent(pi).setAutoCancel(true).setNumber(count).build();
                int nid = ("m" + room).hashCode(); posted.add(nid); nm.notify(nid, n);
            }
        } catch (Exception e) { /* malformed batch: skip notifications */ }
    }

    /** Returns {"batches":[...],"err":"..."} and empties the queue. */
    static String take() {
        StringBuilder sb = new StringBuilder("{\"batches\":[");
        synchronized (LOCK) {
            for (int i = 0; i < queue.size(); i++) { if (i > 0) sb.append(','); sb.append(queue.get(i)); }
            queue.clear();
            if (lastQueued != null && app != null) app.getSharedPreferences("sync", MODE_PRIVATE).edit().putString("since", lastQueued).apply();
        }
        sb.append("],\"err\":").append(org.json.JSONObject.quote(error)).append('}');
        return sb.toString();
    }

    static void start(Context c, String token, String since, String filter, String user, String hs) {
        SharedPreferences p = c.getSharedPreferences("sync", MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit().putString("token", token).putString("filter", filter).putString("user", user).putString("hs", hs == null ? "" : hs.replaceAll("/+$", ""));
        if (!token.equals(p.getString("runTok", "")) || p.getString("since", "").isEmpty()) e.putString("since", since == null ? "" : since);
        e.apply();
        error = "";
        app = c.getApplicationContext();
        c.startForegroundService(new Intent(c, SyncService.class));
    }

    static void stop(Context c) {
        gen++;
        error = "";
        c.getSharedPreferences("sync", MODE_PRIVATE).edit().clear().apply();
        c.getSharedPreferences("notified", MODE_PRIVATE).edit().clear().apply();
        synchronized (LOCK) { queue.clear(); lastQueued = null; }
        c.stopService(new Intent(c, SyncService.class));
    }

    @Override public int onStartCommand(Intent it, int flags, int id) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("sync", "Background sync", NotificationManager.IMPORTANCE_MIN));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "sync").setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("LoomChat").setContentText("Keeping messages up to date").setContentIntent(open).setOngoing(true).build();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
            else startForeground(1, n);
        } catch (Exception e) { stopSelf(); return START_NOT_STICKY; }   // background restart refused by the system
        app = getApplicationContext();
        if (worker == null || !worker.isAlive() || workerGen != gen) { workerGen = gen; worker = new Thread(this::loop, "loom-sync"); worker.start(); }
        return START_STICKY;
    }

    private void loop() {
        final int g = gen;
        SharedPreferences p = getSharedPreferences("sync", MODE_PRIVATE);
        int fails = 0;
        String since = p.getString("since", "");
        while (g == gen) {
            String tok = p.getString("token", ""), filter = p.getString("filter", "{}"), hs = p.getString("hs", "");
            if (tok.isEmpty() || !hs.startsWith("http")) break;
            p.edit().putString("runTok", tok).apply();
            HttpURLConnection c = null;
            try {
                String q = hs + "/_matrix/client/v3/sync?filter=" + URLEncoder.encode(filter, "UTF-8")
                        + "&timeout=" + (since.isEmpty() ? 0 : 30000) + (since.isEmpty() ? "" : "&since=" + URLEncoder.encode(since, "UTF-8"));
                c = (HttpURLConnection) new URL(q).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(45000);
                c.setRequestProperty("Authorization", "Bearer " + tok);
                int code = c.getResponseCode();
                InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int r;
                while (in != null && (r = in.read(buf)) > 0) bo.write(buf, 0, r);
                String body = bo.toString("UTF-8");
                if (code == 401) { if (g == gen) error = "Session expired, sign in again"; break; }
                if (code >= 400) throw new Exception("HTTP " + code);
                String next = new org.json.JSONObject(body).getString("next_batch");
                if (g != gen) break;
                synchronized (LOCK) { if (queue.size() >= 2000) { queue.clear(); since = ""; lastQueued = null; continue; } queue.add(body); lastQueued = next; }
                notifyNew(body, p.getString("user", ""), since.isEmpty());
                since = next;
                error = ""; fails = 0;
                Runnable pg = ping; if (pg != null) pg.run();
            } catch (Exception e) {
                fails++;
                if (fails >= 3) { error = "net"; Runnable pg = ping; if (pg != null) pg.run(); }
                try { Thread.sleep(Math.min(30000, 700L * fails)); } catch (InterruptedException ie) { break; }
            } finally { if (c != null) c.disconnect(); }
        }
        if (g == gen) stopSelf();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
