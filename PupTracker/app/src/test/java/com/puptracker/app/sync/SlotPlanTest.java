package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Direct-connection slots slow down for partners not met in hours, and still meet older apps (2.15.0). */
public class SlotPlanTest {
    private static final long MIN = 60_000, HOUR = 60 * MIN, DAY = 24 * HOUR;

    @Test public void slotsSlowDownTheLongerAPartnerIsAway() {
        assertEquals(30_000, SlotPlan.every(true, -1, 0, 30 * DAY));
        assertEquals("used lately", 2 * MIN, SlotPlan.every(false, -1, 10 * MIN, 30 * DAY));
        assertEquals("something new to send", 2 * MIN, SlotPlan.every(false, 20 * MIN, 2 * HOUR, 30 * DAY));
        assertEquals(6 * MIN, SlotPlan.every(false, -1, 2 * HOUR, 5 * HOUR));
        assertEquals(30 * MIN, SlotPlan.every(false, -1, 2 * HOUR, 7 * HOUR));
        assertEquals(60 * MIN, SlotPlan.every(false, -1, 2 * HOUR, 3 * DAY));
        assertEquals("waiting over an hour: no longer keen", 60 * MIN, SlotPlan.every(false, 2 * HOUR, 2 * HOUR, 3 * DAY));
    }

    @Test public void aSlowerPhonesSlotsAreAlwaysSlotsForAFasterOne() {
        long[] all = {SlotPlan.WINDOW_MS, SlotPlan.RECENT_MS, SlotPlan.IDLE_MS, SlotPlan.APART_MS, SlotPlan.LONG_APART_MS};
        for (long slow : all) for (long fast : all) if (fast <= slow) assertEquals(slow + " / " + fast, 0, slow % fast);
        // Walk a day and a half in odd steps: every slot of the hourly phone is also a slot of a 6-minute (old) phone.
        long t = 1_765_000_000_000L + 12_345;
        for (int i = 0; i < 400; i++, t += 7 * MIN + 13_000) {
            long slow = SlotPlan.next(t, SlotPlan.LONG_APART_MS);
            assertTrue(slow >= t - 1500);
            assertEquals(slow, SlotPlan.next(slow, SlotPlan.IDLE_MS));
            assertEquals(slow, SlotPlan.next(slow, SlotPlan.RECENT_MS));
            assertEquals(slow, SlotPlan.next(slow, SlotPlan.WINDOW_MS));
        }
    }
}
