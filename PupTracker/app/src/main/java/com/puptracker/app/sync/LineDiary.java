package com.puptracker.app.sync;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * A small diary of what the connection did each day (2.15.0): relay pings heard, reconnections, lines that died
 * without a word, times Pup Tracker woke the phone, direct-connection tries, background checks, letters in and out
 * and their size. Only counts, for the last DAYS days: nothing about what was sent, to whom, or where the phone was.
 * Shown under Settings → Stay in sync when apart, so battery use can be judged on a phone without a cable.
 *
 * <p>Plain Java, unit tested.
 */
public final class LineDiary {
    public enum Kind { PINGS, CONNECTS, SILENT, WAKES, SLOTS, CHECKS, IN, OUT, BYTES_IN, BYTES_OUT }

    static final int DAYS = 7;
    private static final int N = Kind.values().length;

    /** Gets the whole diary as text whenever it changed. */
    public interface Saver { void save(String data); }

    private final TreeMap<String, long[]> days = new TreeMap<>();
    private final Saver saver;

    public LineDiary(String saved, Saver saver) {
        this.saver = saver;
        if (saved == null) return;
        for (String line : saved.split("\n")) {
            String[] f = line.split("\t");
            if (f.length != 2 || !f[0].matches("\\d{4}-\\d{2}-\\d{2}")) continue;
            String[] c = f[1].split(",");
            long[] v = new long[N];
            try { for (int i = 0; i < Math.min(N, c.length); i++) v[i] = Math.max(0, Long.parseLong(c[i])); }
            catch (NumberFormatException e) { continue; }
            days.put(f[0], v);
        }
        trim();
    }

    /** The local date of a moment, as the diary keeps days. */
    public static String day(long at) { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(at)); }

    public void add(Kind k, long at) { add(k, 1, at); }

    public synchronized void add(Kind k, long n, long at) {
        if (n <= 0) return;
        String d = day(at);
        long[] v = days.get(d);
        if (v == null) { v = new long[N]; days.put(d, v); trim(); }
        v[k.ordinal()] += n;
        if (saver != null) saver.save(saved());
    }

    /** One day's counts (zeros when nothing was written down). */
    public synchronized long[] get(String day) {
        long[] v = days.get(day);
        return v == null ? new long[N] : v.clone();
    }

    /** The days written down, newest first, with their counts. */
    public synchronized List<Map.Entry<String, long[]>> all() {
        List<Map.Entry<String, long[]>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : days.descendingMap().entrySet()) out.add(new java.util.AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue().clone()));
        return out;
    }

    /** Start over (to measure from now on). */
    public synchronized void clear() {
        days.clear();
        if (saver != null) saver.save("");
    }

    public synchronized String saved() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, long[]> e : days.entrySet()) {
            b.append(e.getKey()).append('\t');
            long[] v = e.getValue();
            for (int i = 0; i < N; i++) { if (i > 0) b.append(','); b.append(v[i]); }
            b.append('\n');
        }
        return b.toString();
    }

    private void trim() { while (days.size() > DAYS) days.remove(days.firstKey()); }
}
