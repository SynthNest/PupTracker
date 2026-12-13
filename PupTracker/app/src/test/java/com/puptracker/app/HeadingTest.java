package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.view.Surface;

import org.junit.Test;

/** The walking view's compass (2.22.0): where the person looking at the screen faces, however the phone is held. */
public class HeadingTest {
    /** Device axes to east/north/up: facing `az` degrees, the top of the screen tipped up by `tilt` (0 flat, 90 upright). */
    private static float[] held(double az, double tilt) {
        double a = Math.toRadians(az), t = Math.toRadians(tilt), fe = Math.sin(a), fn = Math.cos(a);
        double[] x = {fn, -fe, 0};                                             // right hand side
        double[] y = {fe * Math.cos(t), fn * Math.cos(t), Math.sin(t)};         // top of the phone
        double[] z = {-fe * Math.sin(t), -fn * Math.sin(t), Math.cos(t)};       // out of the screen
        return new float[]{(float) x[0], (float) y[0], (float) z[0], (float) x[1], (float) y[1], (float) z[1], (float) x[2], (float) y[2], (float) z[2]};
    }

    private static void near(double want, double got) { assertTrue(got + " should be " + want, Math.abs(((got - want + 540) % 360) - 180) < 1); }

    @Test public void sameDirectionFlatTiltedAndUpright() {
        for (int az = 0; az < 360; az += 30)
            for (int tilt : new int[]{0, 20, 45, 70, 90, 110}) near(az, Heading.pointing(held(az, tilt), Surface.ROTATION_0));
    }

    @Test public void sidewaysScreenFacesTheSameWay() {
        // The phone turned a quarter to the left (its right side up): the screen's top is the device's +x side.
        float[] r = held(40, 45), s = new float[9];
        for (int i = 0; i < 3; i++) { s[3 * i] = r[3 * i + 1]; s[3 * i + 1] = -r[3 * i]; s[3 * i + 2] = r[3 * i + 2]; }
        near(40, Heading.pointing(s, Surface.ROTATION_90));
        for (int i = 0; i < 3; i++) { s[3 * i] = -r[3 * i + 1]; s[3 * i + 1] = r[3 * i]; }
        near(40, Heading.pointing(s, Surface.ROTATION_270));
    }

    @Test public void saysNothingWhenNothingPointsAnywhereLevel() {
        assertEquals(Double.NaN, Heading.pointing(new float[]{1, 0, 0, 0, 0, 0, 0, 1, 1}, Surface.ROTATION_0), 0);
    }
}
