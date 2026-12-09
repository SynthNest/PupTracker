package com.puptracker.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Location sharing (2.11), on the phone being looked for. Only this phone decides whether it answers: the page keeps
 * the list of partners this person shares with (they switched it on themselves, under an agreement both made), and a
 * question from anyone else gets "off". Every time someone starts looking, this person gets a notification, and while
 * anyone looks, the app and the Live notification say "GPS: Live".
 *
 * <p>The position comes from the phone's own GPS. While nobody is looking, nothing runs. Only the latest fix is kept,
 * in memory, and forgotten a few minutes after the last question: there is no history.
 */
final class LocationShare {
    private static final String TAG = "PupLocation";
    private static final String PREFS = "pup_location";
    /** The viewer asks every ~10 s while the tracker is open; this long after the last question we stop. */
    static final long WATCH_MS = 45_000;
    private static final long NOTIFY_GAP_MS = 5 * 60_000;    // one "is looking" notification per look, not per question
    private static final long FIX_KEEP_MS = 3 * 60_000;      // the last fix is forgotten this long after looking stops
    private static final long FRESH_MS = 60_000;             // a fix older than this is shown with its age, and GPS keeps on
    private static final long OLD_MS = 30 * 60_000;          // a cached fix older than this isn't sent at all
    private static final long PUSH_GAP_MS = 6_000;

    private static final Map<String, Long> watchers = new ConcurrentHashMap<>();
    private static final Map<String, Long> notified = new ConcurrentHashMap<>();
    private static volatile Location best;
    private static volatile long bestAt;            // elapsedRealtime when `best` was taken in
    private static volatile long lastPush;
    private static LocationListener gps;            // main thread only
    private static volatile Context appCtx;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private LocationShare() { }

    // ----------------------------------------------------------------- who this phone shares with

    /** The page's list of partner ids this person shares their location with (only under an active agreement). */
    static void setShares(Context c, String jsonArray) {
        Set<String> ids = new HashSet<>();
        try {
            JSONArray a = new JSONArray(jsonArray == null ? "[]" : jsonArray);
            for (int i = 0; i < a.length() && i < 8; i++) { String id = a.optString(i, ""); if (id.matches("[A-Za-z0-9_-]{1,64}")) ids.add(id); }
        } catch (JSONException ignored) { }
        Set<String> before = shares(c);
        prefs(c).edit().putStringSet("shares", ids).apply();
        for (String id : watchers.keySet()) if (!ids.contains(id)) watchers.remove(id);
        if (ids.isEmpty()) main.post(() -> stopNow(c.getApplicationContext()));
        if (!ids.equals(before)) LiveService.refreshIfRunning();
    }

    static Set<String> shares(Context c) { return new HashSet<>(prefs(c).getStringSet("shares", new HashSet<String>())); }

    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** "" (not sharing with anyone), "on" (sharing, nobody looking) or "live" (someone is looking now). */
    static String status(Context c) {
        if (shares(c).isEmpty()) return "";
        return watching().isEmpty() ? "on" : "live";
    }

    /** Partners who asked within the last WATCH_MS. */
    static Set<String> watching() {
        long now = SystemClock.elapsedRealtime();
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, Long> e : watchers.entrySet()) if (now - e.getValue() < WATCH_MS) out.add(e.getKey());
        return out;
    }

    // ----------------------------------------------------------------- permission

    /** "none", "foreground" (only while the app is open) or "always". */
    static String permission(Context c) {
        boolean fine = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return "none";
        if (Build.VERSION.SDK_INT < 29) return "always";
        return c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED ? "always" : "foreground";
    }

    /** Whether location is switched on in the phone's settings. */
    static boolean locationOn(Context c) {
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        try { return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER); }
        catch (RuntimeException e) { return false; }
    }

    // ----------------------------------------------------------------- a question from a partner

    /**
     * A partner's phone asks where this phone is (already checked to be from that partner). Returns the answer JSON:
     * {"off":1} not shared with them; {"noperm":1} Android won't let the app read the location now; {"gpsoff":1};
     * otherwise {"fix":{lat,lng,acc,age}} (age in seconds) and/or {"wait":1} while GPS is still finding a fresh fix.
     */
    static String ask(Context c, String peer, String json) {
        Context app = c.getApplicationContext();
        String name = "Your partner";
        try { name = cleanName(new JSONObject(json).optString("name", "")); } catch (JSONException ignored) { }
        if (!shares(app).contains(peer)) return "{\"off\":1}";
        long now = SystemClock.elapsedRealtime();
        boolean first = !watching().contains(peer);
        watchers.put(peer, now);
        Long told = notified.get(peer);
        if (told == null || now - told > NOTIFY_GAP_MS) { notified.put(peer, now); notifyWatched(app, peer, name); }
        if (first) {
            LiveService.refreshIfRunning();
            tellPage("locationWatched", peer);
        }
        String perm = permission(app);
        boolean open = MainActivity.resumedActivity() != null;
        if ("none".equals(perm) || ("foreground".equals(perm) && !open)) return "{\"noperm\":1}";
        if (!locationOn(app)) return "{\"gpsoff\":1}";
        main.post(() -> startGps(app));
        considerCached(app);
        return answer(false);
    }

    /** The answer for the current best fix. */
    private static String answer(boolean pushed) {
        try {
            JSONObject o = new JSONObject();
            Location l = best;
            long age = l == null ? Long.MAX_VALUE : ageMs(l);
            if (l != null && age < OLD_MS) {
                JSONObject f = new JSONObject();
                f.put("lat", Math.round(l.getLatitude() * 1e6) / 1e6);
                f.put("lng", Math.round(l.getLongitude() * 1e6) / 1e6);
                f.put("acc", l.hasAccuracy() ? Math.round(l.getAccuracy()) : -1);
                f.put("age", age / 1000);
                f.put("gps", LocationManager.GPS_PROVIDER.equals(l.getProvider()));
                o.put("fix", f);
            }
            if (l == null || age > FRESH_MS) o.put("wait", 1);
            if (pushed) o.put("push", 1);
            return o.toString();
        } catch (JSONException e) {
            return "{\"wait\":1}";
        }
    }

    private static long ageMs(Location l) {
        if (Build.VERSION.SDK_INT >= 17 && l.getElapsedRealtimeNanos() > 0) return Math.max(0, (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000);
        return Math.max(0, System.currentTimeMillis() - l.getTime());
    }

    /** Fixes Android already has (from any app or provider): used until our own GPS fix comes in. Asks nobody. */
    private static void considerCached(Context c) {
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || ageMs(l) < ageMs(best))) take(l);
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
    }

    private static void take(Location l) { best = l; bestAt = SystemClock.elapsedRealtime(); }

    // ----------------------------------------------------------------- GPS while someone looks

    private static void startGps(Context c) {
        appCtx = c.getApplicationContext();
        main.removeCallbacks(checkStop);
        main.postDelayed(checkStop, 15_000);
        if (gps != null) return;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        LocationListener l = new LocationListener() {
            @Override public void onLocationChanged(Location loc) { onFix(c, loc); }
            @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
            @Override public void onProviderEnabled(String provider) { }
            @Override public void onProviderDisabled(String provider) { }
        };
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3_000, 0, l, Looper.getMainLooper());
            gps = l;
            Log.i(TAG, "GPS on: someone is looking");
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "GPS not available: " + e.getClass().getSimpleName());
        }
    }

    private static void onFix(Context c, Location loc) {
        if (loc == null) return;
        take(loc);
        long now = SystemClock.elapsedRealtime();
        if (now - lastPush < PUSH_GAP_MS) return;
        lastPush = now;
        // Partners looking from afar get each new fix through the relay at once (on the same Wi-Fi they ask again).
        String a = answer(true);
        for (String peer : watching()) if (shares(c).contains(peer)) SyncHub.lanSync(c).pushLocation(peer, a);
    }

    private static final Runnable checkStop = new Runnable() {
        @Override public void run() {
            if (!watching().isEmpty()) { main.postDelayed(this, 15_000); return; }
            stopGps();
            LiveService.refreshIfRunning();
            tellPage("locationWatched", "");
            main.postDelayed(forget, FIX_KEEP_MS);
        }
    };

    private static final Runnable forget = () -> { if (watching().isEmpty()) { best = null; bestAt = 0; } };

    private static void stopNow(Context c) {
        watchers.clear();
        stopGps();
        best = null;
        LiveService.refreshIfRunning();
        tellPage("locationWatched", "");
    }

    private static void stopGps() {
        LocationListener l = gps;
        gps = null;
        if (l == null) return;
        try {
            Context c = appCtx;
            LocationManager lm = c == null ? null : (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) lm.removeUpdates(l);
        } catch (RuntimeException ignored) { }
        Log.i(TAG, "GPS off: nobody is looking");
    }

    // ----------------------------------------------------------------- telling this person

    private static void notifyWatched(Context c, String peer, String name) {
        if (!LiveAlerts.canNotify(c)) return;
        LiveAlerts.ensureChannels(c);
        Notification n = LiveAlerts.builder(c, LiveAlerts.CH_PARTNER)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(c.getString(R.string.loc_watched_title, name))
                .setContentText(c.getString(R.string.loc_watched_text))
                .setAutoCancel(true)
                .setContentIntent(LiveAlerts.openApp(c, 6))
                .build();
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        try { if (nm != null) nm.notify(7100 + (peer.hashCode() & 0xff), n); } catch (RuntimeException ignored) { }
    }

    private static void tellPage(String type, String peer) {
        main.post(() -> {
            MainActivity a = MainActivity.currentActivity();
            if (a == null) return;
            try {
                JSONObject d = new JSONObject();
                d.put("peer", peer);
                d.put("status", status(a));
                a.sendEvent(type, d);
            } catch (JSONException ignored) { }
        });
    }

    /** A name for the notification: printable, at most 32 characters. */
    static String cleanName(String s) {
        String t = s == null ? "" : s.replaceAll("[\\p{Cntrl}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "").trim();
        if (t.length() > 32) t = t.substring(0, 32);
        return t.isEmpty() ? "Your partner" : t;
    }
}
