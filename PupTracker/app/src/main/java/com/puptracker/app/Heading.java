package com.puptracker.app;

import android.content.Context;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Which way the phone is pointing (2.22.0), for the walking view. Reads the phone's own motion sensors, which need no
 * permission, and only while the page keeps asking: it switches itself off IDLE_MS after the last question, so closing
 * the walk or the app can't leave the compass running. Nothing is stored or sent.
 */
final class Heading implements SensorEventListener {
    private static final String TAG = "PupHeading";
    static final long IDLE_MS = 3_000;
    private static Heading instance;

    private final Context app;
    private final SensorManager sm;
    private final Sensor rotation, gravity, magnet;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float[] matrix = new float[9];
    private final float[] g = new float[3], m = new float[3];
    private boolean haveG, haveM;
    private boolean on;
    private long askedAt;
    private volatile int screen;              // Surface.ROTATION_*
    private volatile double degrees = Double.NaN;
    private volatile int accuracy = -1;       // SensorManager.SENSOR_STATUS_*, -1 = not told yet
    private double declination;
    private long declinedAt;

    private final Runnable idle = new Runnable() {
        @Override public void run() {
            synchronized (Heading.this) {
                if (!on) return;
                long left = askedAt + IDLE_MS - SystemClock.elapsedRealtime();
                if (left > 0) { main.postDelayed(this, left); return; }
                on = false;
                haveG = haveM = false;
                degrees = Double.NaN;
                try { sm.unregisterListener(Heading.this); } catch (RuntimeException ignored) { }
                Log.i(TAG, "compass off");
            }
        }
    };

    private Heading(Context c) {
        app = c.getApplicationContext();
        sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        Sensor r = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (r == null && sm != null) r = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        rotation = r;
        gravity = sm == null || r != null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        magnet = sm == null || r != null ? null : sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
    }

    static synchronized Heading get(Context c) {
        if (instance == null) instance = new Heading(c);
        return instance;
    }

    /**
     * { "deg": where the phone points (0 = true north) or null while unknown, "acc": 0-3 (0 and 1: the compass needs a
     * figure-8) or -1 }, or { "none": true } on a phone without a compass. Asking keeps the compass on.
     */
    String read(int screenRotation) {
        screen = screenRotation;
        double test = testDegrees();
        if (!Double.isNaN(test)) return json(test, 3);
        if (rotation == null && (gravity == null || magnet == null)) return "{\"none\":true}";
        synchronized (this) {
            askedAt = SystemClock.elapsedRealtime();
            if (!on) {
                on = true;
                accuracy = -1;
                try {
                    if (rotation != null) sm.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME, main);
                    else {
                        sm.registerListener(this, gravity, SensorManager.SENSOR_DELAY_GAME, main);
                        sm.registerListener(this, magnet, SensorManager.SENSOR_DELAY_GAME, main);
                    }
                } catch (RuntimeException e) { Log.w(TAG, "no compass: " + e.getClass().getSimpleName()); }
                main.postDelayed(idle, IDLE_MS);
            }
        }
        return json(degrees, accuracy);
    }

    private static String json(double deg, int acc) {
        return "{\"deg\":" + (Double.isNaN(deg) ? "null" : String.format(Locale.ROOT, "%.1f", deg)) + ",\"acc\":" + acc + "}";
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (e.values == null || e.values.length < 3) return;
        try {
            if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                for (int i = 0; i < 3; i++) g[i] = haveG ? g[i] + 0.15f * (e.values[i] - g[i]) : e.values[i];
                haveG = true;
                return;
            }
            if (e.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                for (int i = 0; i < 3; i++) m[i] = haveM ? m[i] + 0.15f * (e.values[i] - m[i]) : e.values[i];
                haveM = true;
                if (!haveG || !SensorManager.getRotationMatrix(matrix, null, g, m)) return;
            } else {
                // Some phones send more numbers than older Android versions accept.
                float[] v = e.values.length > 4 ? java.util.Arrays.copyOf(e.values, 4) : e.values;
                SensorManager.getRotationMatrixFromVector(matrix, v);
            }
        } catch (IllegalArgumentException bad) { return; }
        double d = pointing(matrix, screen);
        if (!Double.isNaN(d)) degrees = (d + declination() + 360) % 360;
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
        if (s.getType() != Sensor.TYPE_ACCELEROMETER) accuracy = a;
    }

    /**
     * The way someone looking at the screen faces, in degrees from magnetic north, from the phone's rotation matrix
     * (device axes to east/north/up). Flat in the hand that is where the top of the screen points; held upright, where the
     * back of the phone points; in between, both agree. NaN when neither points anywhere level.
     */
    static double pointing(float[] r, int screenRotation) {
        double ux, uy; // the top of the screen, level part: east, north
        switch (screenRotation) {
            case Surface.ROTATION_90: ux = r[0]; uy = r[3]; break;
            case Surface.ROTATION_180: ux = -r[1]; uy = -r[4]; break;
            case Surface.ROTATION_270: ux = -r[0]; uy = -r[3]; break;
            default: ux = r[1]; uy = r[4];
        }
        double east = ux - r[2], north = uy - r[5]; // minus the screen's normal = out of the back
        if (Math.hypot(east, north) < 0.2) return Double.NaN;
        return (Math.toDegrees(Math.atan2(east, north)) + 360) % 360;
    }

    /** How far magnetic north is from true north here (from Android's built-in model of the Earth, nothing is asked). */
    private double declination() {
        long now = SystemClock.elapsedRealtime();
        double[] at = WalkService.lastSpot;
        if (at != null && (declinedAt == 0 || now - declinedAt > 600_000)) {
            declinedAt = now;
            declination = new GeomagneticField((float) at[0], (float) at[1], 0, System.currentTimeMillis()).getDeclination();
        }
        return declination;
    }

    /** Debug builds: a file files/test-heading with degrees in it stands in for the compass (emulators can't turn). */
    private double testDegrees() {
        if (!BuildConfig.DEBUG) return Double.NaN;
        File f = new File(app.getFilesDir(), "test-heading");
        if (!f.isFile()) return Double.NaN;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[32];
            int n = in.read(b);
            return n <= 0 ? Double.NaN : Double.parseDouble(new String(b, 0, n, StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) { return Double.NaN; }
    }
}
