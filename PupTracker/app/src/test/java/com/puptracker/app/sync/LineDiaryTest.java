package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;

/** The connection diary: counts per day, a week kept, across restarts (2.15.0). */
public class LineDiaryTest {
    private static final long DAY = 24 * 3600_000L;

    @Test public void countsPerDayForAWeekAndKeptAcrossRestarts() {
        AtomicReference<String> saved = new AtomicReference<>("");
        LineDiary d = new LineDiary("", saved::set);
        long t = 1_765_000_000_000L;
        for (int i = 0; i < 10; i++) {
            d.add(LineDiary.Kind.PINGS, t + i * DAY);
            d.add(LineDiary.Kind.BYTES_IN, 1500, t + i * DAY);
        }
        d.add(LineDiary.Kind.PINGS, t + 9 * DAY);
        d.add(LineDiary.Kind.WAKES, 0, t + 9 * DAY); // nothing to count
        assertEquals(LineDiary.DAYS, d.all().size());
        assertEquals("newest first", LineDiary.day(t + 9 * DAY), d.all().get(0).getKey());
        long[] last = d.get(LineDiary.day(t + 9 * DAY));
        assertEquals(2, last[LineDiary.Kind.PINGS.ordinal()]);
        assertEquals(1500, last[LineDiary.Kind.BYTES_IN.ordinal()]);
        assertEquals(0, last[LineDiary.Kind.WAKES.ordinal()]);
        assertEquals("the oldest days are gone", 0, d.get(LineDiary.day(t))[LineDiary.Kind.PINGS.ordinal()]);

        LineDiary again = new LineDiary(saved.get(), null);
        assertEquals(LineDiary.DAYS, again.all().size());
        assertEquals(2, again.get(LineDiary.day(t + 9 * DAY))[LineDiary.Kind.PINGS.ordinal()]);

        again.clear();
        assertTrue(again.all().isEmpty());
        assertEquals(0, new LineDiary("junk\n2026-13\tx\n", null).all().size());
    }
}
