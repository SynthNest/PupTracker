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

    /** Begin counting for a task (replaces any other session). */
    public synchronized void startSession(String taskId) {
        JSONObject s = new JSONObject();
        try {
            s.put("taskId", taskId);
            s.put("startedAt", System.currentTimeMillis());
            long total = total();
            s.put("base", total);
            s.put("carried", 0);
            s.put("seen", 0);
            s.put("boot", bootAt());
        } catch (JSONException ignored) { }
        prefs().edit().putString("session", s.toString()).apply();
    }

    public synchronized void clearSession() { prefs().edit().remove("session").apply(); }

    /** The session now: { taskId, startedAt, steps, waiting (no reading yet), status }, or { status } when there's none. */
    public synchronized String session() {
        JSONObject out = new JSONObject();
        try {
            out.put("status", status());
            String raw = prefs().getString("session", "");
            if (raw.isEmpty()) return out.toString();
            JSONObject s = new JSONObject(raw);
            long[] r = since(s.optLong("base", -1), s.optLong("carried"), s.optLong("boot"), s.optLong("seen"), total(), bootAt());
            s.put("base", r[1]); s.put("carried", r[2]); s.put("boot", r[3]); s.put("seen", r[0]);
            prefs().edit().putString("session", s.toString()).apply();
            out.put("taskId", s.optString("taskId"));
            out.put("startedAt", s.optLong("startedAt"));
            out.put("steps", r[0]);
            out.put("waiting", r[1] < 0);
        } catch (JSONException e) { Log.w(TAG, "bad session"); }
        return out.toString();
    }

    private void touchSession() {
        if (!prefs().getString("session", "").isEmpty()) session();
    }
}
