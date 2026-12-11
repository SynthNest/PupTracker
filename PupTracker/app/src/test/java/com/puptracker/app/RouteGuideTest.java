package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Walking routes (2.19.0): the walk service's buzz when the walker leaves the route, and the maps link check. */
public class RouteGuideTest {
    // A made-up L-shaped route in a field in the Alps: 600 m east, then 400 m north.
    private static final double LAT0 = 46.5, LNG0 = 8.0;
    private static final double M_LAT = 111195, M_LNG = 111195 * Math.cos(Math.toRadians(46.5));
    private static double lat(double north) { return LAT0 + north / M_LAT; }
    private static double lng(double east) { return LNG0 + east / M_LNG; }
    private static int[] e5(double east, double north) { return new int[]{(int) Math.round(lat(north) * 1e5), (int) Math.round(lng(east) * 1e5)}; }
    private static RouteGuide route() { return new RouteGuide(new int[][]{e5(0, 0), e5(600, 0), e5(600, 400)}, 40); }

    @Test public void distanceAndDirectionBackToTheRoute() {
        RouteGuide g = route();
        double[] on = g.toRoute(lat(1), lng(300));
        assertTrue("on the route: " + on[0], on[0] < 3);
        double[] south = g.toRoute(lat(-150), lng(200));
        assertEquals(150, south[0], 3);
        assertEquals("north", RouteGuide.compass(south[1]));
        double[] west = g.toRoute(lat(200), lng(800));
        assertEquals(200, west[0], 3);
        assertEquals("west", RouteGuide.compass(west[1]));
        assertEquals("north", RouteGuide.compass(359));
        assertEquals("south-west", RouteGuide.compass(225));
    }

    @Test public void buzzesOnlyAfterARealDetourAndAgainWhenBack() {
        RouteGuide.Watch w = new RouteGuide.Watch(route());
        long t = 1_000_000;
        // Walking along: nothing.
        for (int x = 0; x <= 200; x += 4) assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(0), lng(x), 8, t += 3000));
        // Crossing the street (30 m out) for a minute: inside the corridor, nothing.
        for (int i = 0; i < 20; i++) assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(30), lng(210), 8, t += 3000));
        // One wild GPS jump: nothing.
        assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(250), lng(210), 8, t += 3000));
        assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(0), lng(214), 8, t += 3000));
        // A vague fix far away is ignored entirely.
        assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(500), lng(214), 120, t += 3000));
        assertFalse(w.toldOff());
        // A real detour: 120 m south. The buzz comes once, after 30 s.
        int buzzes = 0;
        long offStart = t + 3000;
        long buzzAt = 0;
        for (int i = 0; i < 30; i++) {
            int r = w.update(lat(-120), lng(220 + i), 8, t += 3000);
            if (r == RouteGuide.Watch.WENT_OFF) { buzzes++; buzzAt = t; }
            else assertEquals(RouteGuide.Watch.NOTHING, r);
        }
        assertEquals(1, buzzes);
        assertTrue(buzzAt - offStart >= RouteGuide.OFF_MS);
        assertTrue(w.toldOff());
        assertEquals("north", RouteGuide.compass(w.lastBearing));
        // Back on the route: one short buzz.
        assertEquals(RouteGuide.Watch.CAME_BACK, w.update(lat(2), lng(260), 8, t += 3000));
        assertFalse(w.toldOff());
        assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(0), lng(264), 8, t += 3000));
    }

    @Test public void aShortStepOffIsNotADetour() {
        RouteGuide.Watch w = new RouteGuide.Watch(route());
        long t = 0;
        // 70 m out but only 20 s: not off for real.
        for (int i = 0; i < 7; i++) assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(-70), lng(100), 8, t += 3000));
        assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(0), lng(100), 8, t += 3000));
        // Just outside the corridor (55 m) for a long time, never 60 m out: not off for real either.
        for (int i = 0; i < 30; i++) assertEquals(RouteGuide.Watch.NOTHING, w.update(lat(-55), lng(120), 5, t += 3000));
        assertFalse(w.toldOff());
    }

    @Test public void onlyGoogleMapsWalkingLinksBuiltByTheAppOpen() {
        String ok = "https://www.google.com/maps/dir/?api=1&origin=46.50000%2C8.00000&destination=46.50360%2C8.00782"
                + "&waypoints=46.50000%2C8.00391%7C46.50000%2C8.00782%7C46.50180%2C8.00782&travelmode=walking";
        assertTrue(AppActivity.DIRECTIONS.matcher(ok).matches());
        assertTrue(AppActivity.DIRECTIONS.matcher("https://www.google.com/maps/dir/?api=1&origin=-33.86000%2C151.20000&destination=-33.87000%2C151.21000&travelmode=walking").matches());
        String[] bad = {
            "http://www.google.com/maps/dir/?api=1&origin=1%2C2&destination=3%2C4&travelmode=walking",
            "https://www.google.com.evil.example/maps/dir/?api=1&origin=1%2C2&destination=3%2C4&travelmode=walking",
            "https://www.google.com/maps/dir/?api=1&origin=1%2C2&destination=3%2C4&travelmode=driving",
            "https://www.google.com/maps/dir/?api=1&origin=Home&destination=3%2C4&travelmode=walking",
            "https://www.google.com/maps/dir/?api=1&origin=1%2C2&destination=3%2C4&travelmode=walking&x=1",
            "https://www.google.com/maps/dir/?api=1&origin=1%2C2&travelmode=walking",
            "intent://maps#Intent;end",
            "javascript:alert(1)",
        };
        for (String b : bad) assertFalse(b, AppActivity.DIRECTIONS.matcher(b).matches());
    }
}
