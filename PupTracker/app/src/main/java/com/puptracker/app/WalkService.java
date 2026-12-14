package com.puptracker.app;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Walking routes (2.19.0): records GPS fixes while a walk (or the recording of a new route) runs, also with the screen
 * off or the app closed. Android requires a visible notification for that ("location" foreground service). Started
 * only by the person tapping Start in the app, stopped by them (or after 4 hours). The fixes stay in this app's own
 * files until the app has used them; nothing is sent anywhere from here. On a walk it buzzes when the walker has left
 * the route for real (RouteGuide) and again when they're back.
 */
public class WalkService extends Service {
    private static final String TAG = "PupWalk";
    static final int NOTIFICATION_ID = 7300;
    static final String CHANNEL = "walk";
    static final long MAX_MS = 4 * 3_600_000L;
    private static final long FIX_MS = 2_000;
    private static final Object LOCK = new Object();
    private static volatile WalkService running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private LocationListener listener;
    private RouteGuide.Watch watch;
    private RouteGuide.Turns turns;     // 2.22.0: the bends to say, with spoken directions on
    private boolean feet;
    /** The newest fix of a running walk ({lat, lng}), for the compass's true north; null when none runs. */
    static volatile double[] lastSpot;
    private JSONObject config;
    private int count;
    private boolean gpsOff;
    private StepCounter steps;          // 2.20.0: steps since the walk began go with each fix
    private long stepBase = -1;
    private PowerManager.WakeLock awake; // 2.23.2: the phone stays awake (screen off) while the walk runs
    private Speaker voice;              // 2.20.0: spoken directions, when the walker switched them on
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (running != WalkService.this) return;
            long started = config.optLong("startedAt", System.currentTimeMillis());
            if (System.currentTimeMillis() - started > MAX_MS) { finish("time"); return; }
            show();
            handler.postDelayed(this, 60_000);
        }
    };

    static File dir(Context c) { File d = new File(c.getFilesDir(), "walk"); if (!d.isDirectory() && !d.mkdirs()) Log.w(TAG, "no walk folder"); return d; }
    private static File configFile(Context c) { return new File(dir(c), "config.json"); }
    private static File fixesFile(Context c) { return new File(dir(c), "fixes.jsonl"); }

    static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean gpsOn(Context c) {
        LocationManager m = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        try { return m != null && m.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (RuntimeException e) { return false; }
    }

    /**
     * What could stop GPS with the phone in a pocket (2.23.2): { battery: "restricted" (Android stops us in the background),
     * "optimized" (the normal setting) or "free", saver: power saving is on, saverGps: …and it stops GPS with the screen
     * off }. core.js (walkPowerWarnings) decides what to say about it.
     */
    @android.annotation.SuppressLint("InlinedApi") // the modes are only compared with what Android 9+ answers
    static String power(Context c) {
        JSONObject o = new JSONObject();
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            boolean restricted = Build.VERSION.SDK_INT >= 28 && am != null && am.isBackgroundRestricted();
            boolean free = pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
            o.put("battery", restricted ? "restricted" : free ? "free" : "optimized");
            boolean saver = pm != null && pm.isPowerSaveMode();
            int mode = saver && Build.VERSION.SDK_INT >= 28 ? pm.getLocationPowerSaveMode() : PowerManager.LOCATION_MODE_NO_CHANGE;
            o.put("saver", saver);
            o.put("saverGps", mode == PowerManager.LOCATION_MODE_GPS_DISABLED_WHEN_SCREEN_OFF
                    || mode == PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF
                    || mode == PowerManager.LOCATION_MODE_THROTTLE_REQUESTS_WHEN_SCREEN_OFF);
        } catch (JSONException | RuntimeException e) { Log.w(TAG, "power state unknown"); }
        return o.toString();
    }

    /**
     * Start a walk or a recording: "ok", or why not ("permission", "gps-off", "busy", "bad"). cfg: { mode: "walk" |
     * "record", taskId, title, route: [[latE5, lngE5]…] (walks), corridor, voice, turns: [[metres, degrees]…], feet }.
     */
    static String start(Context c, String json) {
        JSONObject cfg;
        try { cfg = new JSONObject(json); } catch (JSONException e) { return "bad"; }
        String mode = cfg.optString("mode");
        if (!"walk".equals(mode) && !"record".equals(mode)) return "bad";
        if ("walk".equals(mode) && guideFrom(cfg) == null) return "bad";
        if (!hasPermission(c)) return "permission";
        if (!gpsOn(c)) return "gps-off";
        if (running != null) return "busy";
        synchronized (LOCK) {
            try {
                cfg.put("startedAt", System.currentTimeMillis());
                cfg.put("running", true);
                cfg.put("stop", "");
                write(configFile(c), cfg.toString());
                write(fixesFile(c), "");
            } catch (JSONException | IOException e) { return "bad"; }
        }
        Intent i = new Intent(c, WalkService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "walk not started: " + e.getClass().getSimpleName());
            return "bad";
        }
        return "ok";
    }

    static void stop(Context c) {
        WalkService s = running;
        if (s != null) s.handler.post(() -> s.finish("person"));
        else markStopped(c, "person");
    }

    /** { running, mode, taskId, title, startedAt, count, stop, gps } — what the app shows. */
    static String state(Context c) {
        synchronized (LOCK) {
            try {
                File f = configFile(c);
                JSONObject o = f.isFile() ? new JSONObject(read(f)) : new JSONObject();
                o.remove("route");
                boolean alive = running != null;
                // The service was ended by Android (or the phone restarted) while the walk was on: say so.
                if (o.optBoolean("running") && !alive) { o.put("running", false); if (o.optString("stop").isEmpty()) o.put("stop", "ended"); }
                o.put("count", countLines(fixesFile(c)));
                o.put("gps", gpsOn(c));
                o.put("permission", hasPermission(c));
                return o.toString();
            } catch (JSONException | IOException e) { return "{}"; }
        }
    }

    /** The fixes recorded so far, from the from-th on: [{lat, lng, acc, at, mock}…]. */
    static String fixes(Context c, int from) {
        synchronized (LOCK) {
            JSONArray out = new JSONArray();
            File f = fixesFile(c);
            if (!f.isFile()) return "[]";
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                int i = 0;
                while ((line = r.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    if (i++ < from) continue;
                    try { out.put(new JSONObject(line)); } catch (JSONException ignored) { }
                    if (out.length() >= 20_000) break;
                }
            } catch (IOException e) { return "[]"; }
            return out.toString();
        }
    }

    /** Forget the last walk's files (the app has saved what it needs). */
    static void clear(Context c) {
        if (running != null) return;
        synchronized (LOCK) {
            File[] files = dir(c).listFiles();
            if (files != null) for (File f : files) if (!f.delete()) Log.w(TAG, "couldn't delete " + f.getName());
        }
    }

    private static RouteGuide guideFrom(JSONObject cfg) {
        JSONArray r = cfg.optJSONArray("route");
        if (r == null || r.length() < 2 || r.length() > 400) return null;
        int[][] pts = new int[r.length()][];
        for (int i = 0; i < r.length(); i++) {
            JSONArray p = r.optJSONArray(i);
            if (p == null || p.length() != 2) return null;
            int la = p.optInt(0, Integer.MIN_VALUE), lo = p.optInt(1, Integer.MIN_VALUE);
            if (Math.abs(la) > 9_000_000 || Math.abs(lo) > 18_000_000) return null;
            pts[i] = new int[]{la, lo};
        }
        int corridor = cfg.optInt("corridor", 40);
        return new RouteGuide(pts, corridor >= 25 && corridor <= 100 ? corridor : 40);
    }

    /** The bends the app found ([metres along the route, degrees]…), checked; none when there's anything odd. */
    private static double[][] turnsFrom(JSONObject cfg) {
        JSONArray a = cfg.optJSONArray("turns");
        if (a == null || a.length() > 4000) return new double[0][];
        double[][] out = new double[a.length()][];
        double last = 0;
        for (int i = 0; i < out.length; i++) {
            JSONArray t = a.optJSONArray(i);
            double s = t == null ? Double.NaN : t.optDouble(0), d = t == null ? Double.NaN : t.optDouble(1);
            if (!(s >= last && s <= 200_000) || !(Math.abs(d) <= 180)) return new double[0][];
            out[i] = new double[]{s, d};
            last = s;
        }
        return out;
    }

    private String turnWords(double deg) {
        double a = Math.abs(deg);
        boolean left = deg < 0;
        if (a > 155) return getString(R.string.walk_turn_around);
        if (a > 115) return getString(left ? R.string.walk_turn_sharp_left : R.string.walk_turn_sharp_right);
        if (a < 50) return getString(left ? R.string.walk_turn_slight_left : R.string.walk_turn_slight_right);
        return getString(left ? R.string.walk_turn_left : R.string.walk_turn_right);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        synchronized (LOCK) {
            try { config = new JSONObject(read(configFile(this))); } catch (JSONException | IOException e) { config = null; }
        }
        if (config == null || !config.optBoolean("running")) { stopSelf(); return START_NOT_STICKY; }
        ensureChannel(this);
        try {
            Notification n = notification();
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else startForeground(NOTIFICATION_ID, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "can't run in the foreground: " + e.getClass().getSimpleName());
            markStopped(this, "ended");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running == this) return START_NOT_STICKY;
        running = this;
        RouteGuide g = "walk".equals(config.optString("mode")) ? guideFrom(config) : null;
        watch = g == null ? null : new RouteGuide.Watch(g);
        feet = config.optBoolean("feet");
        turns = g != null && config.optBoolean("voice") ? new RouteGuide.Turns(g, turnsFrom(config)) : null;
        count = countLines(fixesFile(this));
        if ("ok".equals(StepCounter.get(this).status())) { steps = StepCounter.get(this); steps.listen(); }
        if (watch != null && config.optBoolean("voice")) voice = new Speaker(this, true);
        stayAwake();
        listen();
        handler.postDelayed(tick, 60_000);
        return START_NOT_STICKY; // never restarted by Android in the background: the app offers to go on or finish
    }

    /** Keep the processor running with the screen off, so every position is saved. Let go in quiet(), or by itself. */
    private void stayAwake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            awake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PupTracker:walk");
            awake.setReferenceCounted(false);
            awake.acquire(MAX_MS + 120_000);
        } catch (RuntimeException e) { Log.w(TAG, "can't keep the phone awake"); }
    }

    private void listen() {
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        listener = new LocationListener() {
            @Override public void onLocationChanged(Location l) { onFix(l); }
            @Override public void onProviderDisabled(String p) { gpsOff = true; show(); }
            @Override public void onProviderEnabled(String p) { gpsOff = false; show(); }
            @Override public void onStatusChanged(String p, int s, Bundle b) { }
        };
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, FIX_MS, 0, listener, Looper.getMainLooper());
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "no GPS: " + e.getClass().getSimpleName());
            finish("ended");
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isMock(Location l) {
        if (Build.VERSION.SDK_INT >= 31) return l.isMock();
        return l.isFromMockProvider();
    }

    private void onFix(Location l) {
        long now = System.currentTimeMillis();
        float acc = l.hasAccuracy() ? l.getAccuracy() : 0;
        boolean mock = isMock(l);
        lastSpot = new double[]{l.getLatitude(), l.getLongitude()};
        try {
            JSONObject f = new JSONObject();
            f.put("lat", Math.round(l.getLatitude() * 1e6) / 1e6);
            f.put("lng", Math.round(l.getLongitude() * 1e6) / 1e6);
            f.put("acc", Math.round(acc * 10) / 10.0);
            f.put("at", now);
            if (mock) f.put("mock", true);
            long total = steps == null ? -1 : steps.total();
            if (total >= 0) {
                if (stepBase < 0 || total < stepBase) stepBase = total;
                f.put("steps", total - stepBase);
            }
            synchronized (LOCK) { append(fixesFile(this), f.toString() + "\n"); }
            count++;
        } catch (JSONException | IOException e) { Log.w(TAG, "fix not saved"); return; }
        if (watch == null) { if (count % 15 == 1) show(); return; }
        int what = watch.update(l.getLatitude(), l.getLongitude(), acc, now);
        if (what == RouteGuide.Watch.WENT_OFF) {
            buzz(new long[]{0, 300, 200, 300, 200, 300});
            if (voice != null) voice.speak(getString(R.string.walk_say_off, RouteGuide.distance(watch.lastDistance, feet, true), RouteGuide.compass(watch.lastBearing)));
        } else if (what == RouteGuide.Watch.CAME_BACK) {
            buzz(new long[]{0, 120});
            if (voice != null) voice.speak(getString(R.string.walk_say_back));
        }
        int bend = turns == null ? 0 : turns.update(l.getLatitude(), l.getLongitude(), acc);
        if (bend != 0 && voice != null && what == RouteGuide.Watch.NOTHING) {
            String say = bend == RouteGuide.Turns.FINISH ? getString(R.string.walk_say_finish)
                    : bend == RouteGuide.Turns.NOW ? getString(R.string.walk_say_turn_now, turnWords(turns.degrees))
                    : getString(R.string.walk_say_turn, RouteGuide.distance(turns.distance, feet, true), turnWords(turns.degrees));
            if (BuildConfig.DEBUG) Log.d(TAG, "say: " + say);
            voice.speak(say);
        }
        if (what != RouteGuide.Watch.NOTHING || count % 15 == 1) show();
    }

    private void buzz(long[] pattern) {
        Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null) return;
        try {
            // As navigation guidance, so a phone that mutes touch vibrations still buzzes for "you left the route".
            android.media.AudioAttributes how = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).build();
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, -1), how);
            else v.vibrate(pattern, -1);
        } catch (RuntimeException ignored) { }
    }

    private void show() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && running == this) nm.notify(NOTIFICATION_ID, notification());
    }

    private Notification notification() {
        boolean record = "record".equals(config.optString("mode"));
        long mins = Math.max(0, (System.currentTimeMillis() - config.optLong("startedAt", System.currentTimeMillis())) / 60_000);
        String text;
        if (gpsOff) text = getString(R.string.walk_gps_off);
        else if (watch != null && watch.toldOff())
            text = getString(R.string.walk_off_route, RouteGuide.distance(watch.lastDistance, feet, false), RouteGuide.compass(watch.lastBearing));
        else text = getString(record ? R.string.walk_recording_text : R.string.walk_on_text, (int) mins);
        return LiveAlerts.builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(getString(record ? R.string.walk_recording_title : R.string.walk_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(LiveAlerts.openApp(this, 7))
                .build();
    }

    private void quiet() {
        lastSpot = null;
        if (awake != null) { try { if (awake.isHeld()) awake.release(); } catch (RuntimeException ignored) { } awake = null; }
        if (steps != null) { steps.stop(); steps = null; }
        if (voice != null) { voice.shutdown(); voice = null; }
    }

    private void finish(String why) {
        markStopped(this, why);
        quiet();
        if (lm != null && listener != null) try { lm.removeUpdates(listener); } catch (RuntimeException ignored) { }
        handler.removeCallbacks(tick);
        if (running == this) running = null;
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        stopSelf();
    }

    private static void markStopped(Context c, String why) {
        synchronized (LOCK) {
            try {
                File f = configFile(c);
                if (!f.isFile()) return;
                JSONObject o = new JSONObject(read(f));
                if (!o.optBoolean("running")) return;
                o.put("running", false);
                o.put("stop", why);
                o.put("stoppedAt", System.currentTimeMillis());
                write(f, o.toString());
            } catch (JSONException | IOException e) { Log.w(TAG, "couldn't mark the walk stopped"); }
        }
    }

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.channel_walk), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(c.getString(R.string.channel_walk_description));
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override public void onDestroy() {
        if (running == this) {
            // Ended without the person stopping it (Android, or the app being force-stopped): keep what was recorded.
            markStopped(this, "ended");
            if (lm != null && listener != null) try { lm.removeUpdates(listener); } catch (RuntimeException ignored) { }
            quiet();
            running = null;
        }
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // --- small file helpers (callers hold LOCK)

    private static String read(File f) throws IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    private static void write(File f, String s) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(f)) {
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
            if (!tmp.delete()) Log.w(TAG, "tmp left");
        }
    }

    private static void append(File f, String s) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f, true)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    private static int countLines(File f) {
        if (!f.isFile()) return 0;
        int n = 0;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) { String l; while ((l = r.readLine()) != null) if (!l.isEmpty()) n++; }
        catch (IOException e) { return 0; }
        return n;
    }
}
