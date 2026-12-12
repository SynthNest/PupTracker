package com.puptracker.app;

import static org.junit.Assert.assertEquals;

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
}
