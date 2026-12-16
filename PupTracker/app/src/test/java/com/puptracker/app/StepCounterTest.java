package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Counting steps for a step-goal task across readings and a phone restart (2.20.0). */
public class StepCounterTest {
    private static final long BOOT = 1_000_000L;

    @Test public void countsFromTheFirstReading() {
        // Started before the counter was read: the first reading becomes the start.
        long[] r = StepCounter.since(-1, 0, 0, 0, 5000, BOOT);
        assertEquals(0, r[0]); assertEquals(5000, r[1]);
        r = StepCounter.since(r[1], r[2], r[3], r[0], 6200, BOOT);
        assertEquals(1200, r[0]);
    }

    @Test public void noReadingKeepsWhatWasSeen() {
        long[] r = StepCounter.since(5000, 0, BOOT, 800, -1, BOOT);
        assertEquals(800, r[0]); assertEquals(5000, r[1]);
    }

    @Test public void aRestartKeepsTheStepsBeforeIt() {
        long[] r = StepCounter.since(5000, 0, BOOT, 0, 7000, BOOT);   // 2000 before the restart
        assertEquals(2000, r[0]);
        // The phone restarted: the counter is at 300 since then.
        long boot2 = BOOT + 3_600_000L;
        r = StepCounter.since(r[1], r[2], r[3], r[0], 300, boot2);
        assertEquals(2300, r[0]); assertEquals(0, r[1]); assertEquals(2000, r[2]);
        // Counting on after the restart.
        r = StepCounter.since(r[1], r[2], r[3], r[0], 1000, boot2);
        assertEquals(3000, r[0]);
    }

    @Test public void aCounterBelowItsStartMeansARestartToo() {
        long[] r = StepCounter.since(5000, 0, BOOT, 400, 100, BOOT);
        assertEquals(500, r[0]);
    }

    @Test public void goingOnAfterAPauseCountsOnlyNewSteps() {
        // 1200 counted, then paused; the phone took 800 steps during the break that nobody read.
        // Going on: carried = 1200, base = -1, and an old reading (from before the break) isn't a start.
        assertFalse(StepCounter.freshEnough(5_000, 9_000, BOOT, BOOT));
        long[] r = StepCounter.since(-1, 1200, BOOT, 1200, -1, BOOT);   // no usable reading yet: still 1200
        assertEquals(1200, r[0]); assertEquals(-1, r[1]);
        // The first new reading (total 7800, after the break) is the start: the break's steps don't count.
        assertTrue(StepCounter.freshEnough(9_500, 9_000, BOOT, BOOT));
        r = StepCounter.since(r[1], r[2], r[3], r[0], 7800, BOOT);
        assertEquals(1200, r[0]);
        r = StepCounter.since(r[1], r[2], r[3], r[0], 8100, BOOT);
        assertEquals(1500, r[0]);
    }

    @Test public void aRestartMakesTheWaitMeaningless() {
        assertTrue(StepCounter.freshEnough(100, 9_000, BOOT, BOOT + 3_600_000L));
        assertTrue(StepCounter.freshEnough(0, 0, BOOT, BOOT));
    }

    @Test public void aPauseThatArrivedLateKeepsOnlyTheStepsBeforeIt() {
        long[][] r = StepCounter.addReading(null, 0, 1_000_000);                 // counting began
        for (int i = 1; i <= 12; i++) r = StepCounter.addReading(r, i * 50, 1_000_000 + i * 5_000);  // walking, app open
        assertEquals(600, r[r.length - 1][0]);
        // Readings closer than 20 s replace each other, so the list reaches back in time.
        assertTrue(r.length < 13);
        // The app was closed at 1 060 000; the pause was made at 1 300 000; the app was opened at 2 000 000 (3 000 steps).
        r = StepCounter.addReading(r, 3000, 2_000_000);
        assertEquals("the break's steps don't count", 600, StepCounter.countAt(r, 1_300_000, 3000));
        assertEquals(3000, StepCounter.countAt(r, 2_100_000, 0));
        assertEquals("before the first reading: the start", 0, StepCounter.countAt(r, 999_000, 3000));
        assertEquals(42, StepCounter.countAt(new long[0][], 5, 42));
    }

    @Test public void readingsAreCapped() {
        long[][] r = null;
        for (int i = 0; i < 100; i++) r = StepCounter.addReading(r, i, i * 60_000L);
        assertEquals(30, r.length);
        assertEquals(99, r[29][0]); assertEquals(70, r[0][0]);
    }
}
