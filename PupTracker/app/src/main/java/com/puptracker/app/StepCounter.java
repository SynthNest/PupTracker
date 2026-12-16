package com.puptracker.app;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Steps (2.20.0), from the phone's own step counter: a low-power chip that counts steps all the time, screen on or
 * off, and keeps a running total since the phone was switched on. Nothing is sent anywhere; the app only reads the
 * total now and then and works out the difference.
 *
 * Two users: a walk (WalkService adds "steps since the walk began" to each GPS fix, so a stretch covered without
 * steps shows up), and a step-goal task ("count my steps": a session that remembers where the total stood when it
 * began, kept in prefs "pup_steps", and survives the phone restarting).
 *
 * Debug builds only: a number in files/test-steps is used as the counter's total (the emulator has no step sensor).
 */
public final class StepCounter implements SensorEventListener {
    private static final String TAG = "PupSteps";
    private static final String PREFS = "pup_steps";
    private static StepCounter instance;

    private final Context app;
    private final SensorManager sm;
    private final Sensor sensor;
    private int listeners;
    private volatile long latest = -1;      // the counter's total since boot, -1 = not read yet
    private volatile long latestAt;          // when (elapsedRealtime)

    private StepCounter(Context c) {
        app = c.getApplicationContext();
        sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        sensor = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
    }

    public static synchronized StepCounter get(Context c) {
        if (instance == null) instance = new StepCounter(c);
        return instance;
    }

    /** "none" (no step counter), "ask" (Android hasn't been asked or the person said no), or "ok". */
    public String status() {
        if (sensor == null && testTotal() < 0) return "none";
        if (Build.VERSION.SDK_INT >= 29 && app.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return "ask";
        return "ok";
    }

    /** Start reading (counted: each start needs a stop). The first total arrives within a second or so. */
    public synchronized void listen() {
        listeners++;
        if (listeners > 1 || sensor == null || !"ok".equals(status())) return;
        try {
            // Batched by the chip (up to 5 s late), so the phone isn't woken for each step.
            sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, 5_000_000);
        } catch (RuntimeException e) { Log.w(TAG, "no step counter: " + e.getClass().getSimpleName()); }
    }

    public synchronized void stop() {
        if (listeners == 0) return;
        listeners--;
        if (listeners == 0 && sensor != null) try { sm.unregisterListener(this); } catch (RuntimeException ignored) { }
    }

    /** The counter's total since the phone was switched on, or -1 while unknown. */
    public long total() {
        long t = testTotal();
        return t >= 0 ? t : latest;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (e.values == null || e.values.length == 0) return;
        latest = (long) e.values[0];
        latestAt = SystemClock.elapsedRealtime();
        touchSession();
    }

    @Override public void onAccuracyChanged(Sensor s, int accuracy) { }

    private long testTotal() {
        if (!BuildConfig.DEBUG) return -1;
        File f = new File(app.getFilesDir(), "test-steps");
        if (!f.isFile()) return -1;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[32];
            int n = in.read(b);
            return n <= 0 ? -1 : Long.parseLong(new String(b, 0, n, StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) { return -1; }
    }

    // --- a counting session for a step-goal task

    /** When the phone was switched on (ms), to notice a restart (the counter starts again from 0 then). */
    static long bootAt() { return System.currentTimeMillis() - SystemClock.elapsedRealtime(); }

    /**
     * Steps since a session began, and the session's numbers to keep: pure, so it can be tested. base = the total when
     * the session began (or -1 if not read yet), carried = steps counted before the phone restarted, boot = when the phone
     * was on when base was taken. Returns { steps, base, carried, boot }.
     */
    static long[] since(long base, long carried, long boot, long seen, long total, long bootNow) {
        if (total < 0) return new long[]{Math.max(0, seen), base, carried, boot};
        if (base < 0) return new long[]{carried, total, carried, bootNow};          // the first reading: start here
        boolean restarted = Math.abs(bootNow - boot) > 60_000 || total < base;
        if (restarted) {
            // The counter began again from 0: keep what was counted before, and count on from the new start.
            long kept = Math.max(seen, carried);
            return new long[]{kept + total, 0, kept, bootNow};
        }
        return new long[]{carried + (total - base), base, carried, boot};
    }

    private SharedPreferences prefs() { return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /**
     * Whether the counter's last reading can be the start of a count (2.24.1): it arrived after the count began or went
     * on again (waitFrom, elapsedRealtime). An older reading may be from before steps the phone took while nobody read it
     * (the app closed, or while counting was paused), and those mustn't count. After a restart waitFrom means nothing.
     */
    static boolean freshEnough(long latestAt, long waitFrom, long boot, long bootNow) {
        return waitFrom <= 0 || Math.abs(bootNow - boot) > 60_000 || latestAt >= waitFrom;
    }

    /**
     * The count at a moment (2.24.1), from the readings kept: { count, when (ms) } pairs, oldest first. The newest
     * reading at or before `at`; before all of them, the oldest. A pause that reached the phone later (the app was
     * closed) is dated to when it was made, so steps taken in the break don't count.
     */
    static long countAt(long[][] readings, long at, long fallback) {
        if (readings == null || readings.length == 0) return fallback;
        long best = readings[0][0];
        for (long[] r : readings) if (r[1] <= at) best = r[0];
        return best;
    }

    private static final int READINGS = 30;            // kept readings, at least READING_GAP apart: 10 minutes or more
    private static final long READING_GAP = 20_000;

    /** Keep a reading, at most READINGS of them. */
    static long[][] addReading(long[][] list, long count, long when) {
        int n = list == null ? 0 : list.length;
        // The newest is always current; the one before it stays if it's READING_GAP older, so the list keeps going back.
        boolean replace = n >= 2 && when - list[n - 2][1] < READING_GAP;
        int keep = replace ? n - 1 : n, from = Math.max(0, keep - (READINGS - 1));
        long[][] out = new long[keep - from + 1][];
        for (int i = from; i < keep; i++) out[i - from] = list[i];
        out[keep - from] = new long[]{count, when};
        return out;
    }

    private static JSONArray json(long[][] list) throws JSONException {
        JSONArray out = new JSONArray();
        for (long[] r : list) out.put(new JSONArray().put(r[0]).put(r[1]));
        return out;
    }

    static long[][] readings(JSONArray list) throws JSONException {
        int n = list == null ? 0 : list.length();
        long[][] out = new long[n][];
        for (int i = 0; i < n; i++) out[i] = new long[]{list.getJSONArray(i).getLong(0), list.getJSONArray(i).getLong(1)};
        return out;
    }

    /** Begin counting for a task (replaces any other session), from the counter's next reading. */
    public synchronized void startSession(String taskId) {
        JSONObject s = new JSONObject();
        try {
            s.put("taskId", taskId);
            long now = System.currentTimeMillis();
            s.put("startedAt", now);
            s.put("hist", json(addReading(null, 0, now)));
            s.put("base", -1);
            s.put("carried", 0);
            s.put("seen", 0);
            s.put("boot", bootAt());
            s.put("waitFrom", SystemClock.elapsedRealtime());
        } catch (JSONException ignored) { }
        prefs().edit().putString("session", s.toString()).apply();
    }

    /**
     * Pause the count (2.24.1: the task was paused, or the person is): the steps up to `at` (when the pause was made, ms;
     * 0 = now) are kept and nothing more is added until resumeSession. No-op without a session or when already paused.
     */
    public synchronized void pauseSession(long at) {
        String raw = prefs().getString("session", "");
        if (raw.isEmpty()) return;
        try {
            JSONObject s = new JSONObject(raw);
            if (s.optBoolean("paused")) return;
            session(); // brings "seen" up to date
            s = new JSONObject(prefs().getString("session", raw));
            if (at > 0 && at < System.currentTimeMillis()) s.put("seen", countAt(readings(s.optJSONArray("hist")), at, s.optLong("seen")));
            s.put("paused", true);
            s.put("pausedAt", System.currentTimeMillis());
            prefs().edit().putString("session", s.toString()).apply();
        } catch (JSONException e) { Log.w(TAG, "bad session"); }
    }

    /** Go on counting after a pause: from the counter's next reading, on top of the steps kept. */
    public synchronized void resumeSession() {
        String raw = prefs().getString("session", "");
        if (raw.isEmpty()) return;
        try {
            JSONObject s = new JSONObject(raw);
            if (!s.optBoolean("paused")) return;
            long kept = s.optLong("seen");
            s.put("paused", false);
            s.remove("pausedAt");
            long now = System.currentTimeMillis();
            s.put("resumedAt", now);
            s.put("hist", json(addReading(null, kept, now)));
            s.put("base", -1);
            s.put("carried", kept);
            s.put("boot", bootAt());
            s.put("waitFrom", SystemClock.elapsedRealtime());
            prefs().edit().putString("session", s.toString()).apply();
        } catch (JSONException e) { Log.w(TAG, "bad session"); }
    }

    public synchronized void clearSession() { prefs().edit().remove("session").apply(); }

    /**
     * The session now: { taskId, startedAt, resumedAt, steps, waiting (no reading yet), paused, pausedAt, status }, or
     * { status } when there's none.
     */
    public synchronized String session() {
        JSONObject out = new JSONObject();
        try {
            out.put("status", status());
            String raw = prefs().getString("session", "");
            if (raw.isEmpty()) return out.toString();
            JSONObject s = new JSONObject(raw);
            out.put("taskId", s.optString("taskId"));
            out.put("startedAt", s.optLong("startedAt"));
            if (s.has("resumedAt")) out.put("resumedAt", s.optLong("resumedAt"));
            if (s.optBoolean("paused")) {
                out.put("steps", s.optLong("seen"));
                out.put("waiting", false);
                out.put("paused", true);
                out.put("pausedAt", s.optLong("pausedAt"));
                return out.toString();
            }
            long total = total(), base = s.optLong("base", -1);
            if (base < 0 && testTotal() < 0 && !freshEnough(latestAt, s.optLong("waitFrom"), s.optLong("boot"), bootAt())) total = -1;
            long[] r = since(base, s.optLong("carried"), s.optLong("boot"), s.optLong("seen"), total, bootAt());
            if (total >= 0 && r[1] >= 0) {
                long when = testTotal() >= 0 || latestAt <= 0 ? System.currentTimeMillis() : bootAt() + latestAt;
                s.put("hist", json(addReading(readings(s.optJSONArray("hist")), r[0], when)));
            }
            s.put("base", r[1]); s.put("carried", r[2]); s.put("boot", r[3]); s.put("seen", r[0]);
            prefs().edit().putString("session", s.toString()).apply();
            out.put("steps", r[0]);
            out.put("waiting", r[1] < 0);
        } catch (JSONException e) { Log.w(TAG, "bad session"); }
        return out.toString();
    }

    private void touchSession() {
        if (!prefs().getString("session", "").isEmpty()) session();
    }
}
