package com.puptracker.app.sync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What each network taught the relay lines (2.15.0): how far apart the relay's pings may be there, the longest step
 * that failed lately, and which way (plain, web, web on 443) reaches each relay. Kept for a dozen networks, so moving
 * between home Wi-Fi and mobile data, or Live notifications starting again, no longer starts the pings over at 8
 * minutes and climbs for two hours (more pings and three extra reconnects each time, all radio wake-ups).
 *
 * <p>Networks and relays are kept only as short hashes: nothing here says where the phone was. A failure is believed for
 * CEILING_KEEP_MS, then the longer step is tried again once (it may have been the relay computer that was off).
 * Until a network is known ({@link #useNetwork}), nothing is remembered or answered, which is how the app was before.
 *
 * <p>2.18.0: a relay reached over both IPv4 and IPv6 is two entries (see RelayLine.memoryKey), each with its own pings;
 * a kind of address that couldn't be reached on a network is marked for a while, so the line doesn't wait for it on
 * every connection there. 2.24.2: the first failure is believed for 15 minutes only, then 1 h, 4 h and at most
 * UNREACHABLE_KEEP_MS while it keeps failing; one success forgets them all. A single bad moment (the relay computer
 * restarting, a phone that has just joined Wi-Fi and has no IPv6 address yet) used to cost IPv6 for 12 hours.
 *
 * <p>Plain Java, unit tested on the JVM.
 */
public final class NetMemory {
    static final int MAX_NETS = 12, MAX_RELAYS = 8;
    static final long CEILING_KEEP_MS = 2L * 24 * 3600_000;
    static final long FORGET_MS = 90L * 24 * 3600_000;
    static final long UNREACHABLE_KEEP_MS = 12L * 3600_000;
    /** How long a failed kind of address is skipped after 1, 2, 3, 4+ failures in a row (2.24.2). */
    static final long[] UNREACHABLE_STEPS_MS = {15L * 60_000, 3600_000L, 4L * 3600_000, UNREACHABLE_KEEP_MS};

    static long unreachableFor(int failures) {
        return UNREACHABLE_STEPS_MS[Math.max(0, Math.min(failures, UNREACHABLE_STEPS_MS.length) - 1)];
    }

    /** Gets the whole memory as text whenever it changed (to keep it across restarts). */
    public interface Saver { void save(String data); }

    private static final class Relay {
        int ping, ceiling = RelayLine.MAX_PING_MINUTES;
        long ceilingAt;
        String way = "";
        long unreachableAt; // 2.18.0: couldn't be reached on this network then (0: fine)
        int failures;       // 2.24.2: times in a row it couldn't be reached (the wait grows with each)
    }

    private static final class Net {
        long used;
        final Map<String, Relay> relays = new LinkedHashMap<>();
    }

    private final Map<String, Net> nets = new LinkedHashMap<>();
    private final Saver saver;
    private String current = "";
    private long currentSince; // when the current network was taken up (a network kept from now on is "used" then)

    public NetMemory(String saved, Saver saver) {
        this.saver = saver;
        if (saved == null) return;
        for (String line : saved.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length < 7 || f.length > 9 || f[0].isEmpty() || f[2].isEmpty()) continue; // 8 since 2.18.0, 9 since 2.24.2
            try {
                Net n = nets.get(f[0]);
                if (n == null) { n = new Net(); nets.put(f[0], n); }
                n.used = Math.max(n.used, Long.parseLong(f[1]));
                Relay r = new Relay();
                int ping = Integer.parseInt(f[3]);
                r.ping = ping <= 0 ? 0 : clampPing(ping); // 0: only the way is known yet, no pings learned
                r.ceiling = clampPing(Integer.parseInt(f[4]));
                r.ceilingAt = Long.parseLong(f[5]);
                r.way = f[6];
                if (f.length >= 8) r.unreachableAt = Long.parseLong(f[7]);
                if (f.length == 9) r.failures = Math.max(0, Math.min(Integer.parseInt(f[8]), UNREACHABLE_STEPS_MS.length));
                if (r.unreachableAt > 0 && r.failures == 0) r.failures = 1; // marked by 2.18-2.24.1: the short wait
                if (n.relays.size() < MAX_RELAYS) n.relays.put(f[2], r);
            } catch (NumberFormatException ignored) { /* a damaged line is forgotten */ }
        }
    }

    /** The phone is on this network now (its description, see LanSync.networkKey; "" when unknown). */
    public synchronized void useNetwork(String description, long now) {
        String key = description == null || description.isEmpty() ? "" : hash(description);
        if (key.equals(current)) return;
        current = key;
        currentSince = now;
        if (key.isEmpty()) return;
        Net n = nets.get(key);
        if (n != null) n.used = now;
        prune(now);
    }

    /** Whether a network is known now (otherwise nothing is remembered). */
    public synchronized boolean knowsNetwork() { return !current.isEmpty(); }

    /**
     * What this network taught about a relay's pings: {interval, ceiling} in minutes, or null when nothing yet. A
     * ceiling older than CEILING_KEEP_MS is no longer believed.
     */
    public synchronized int[] ping(String relay, long now) {
        Relay r = relay(relay, false);
        if (r == null || r.ping <= 0) return null;
        int ceiling = r.ceiling < RelayLine.MAX_PING_MINUTES && now - r.ceilingAt > CEILING_KEEP_MS ? RelayLine.MAX_PING_MINUTES : r.ceiling;
        return new int[]{Math.min(r.ping, ceiling), ceiling};
    }

    /** A line's pings changed on this network (climbed, or halved after a silent drop). */
    public synchronized void notePing(String relay, int ping, int ceiling, long now) {
        Relay r = relay(relay, true);
        if (r == null) return;
        int oldPing = r.ping, oldCeiling = r.ceiling;
        long oldAt = r.ceilingAt;
        ping = clampPing(ping);
        ceiling = clampPing(ceiling);
        if (ceiling < RelayLine.MAX_PING_MINUTES) {
            // A new or lower failure starts the clock; the same one carried along doesn't keep it believed forever.
            boolean expired = oldCeiling < RelayLine.MAX_PING_MINUTES && now - oldAt > CEILING_KEEP_MS;
            if (oldCeiling >= RelayLine.MAX_PING_MINUTES || ceiling < oldCeiling || expired) r.ceilingAt = now;
        }
        r.ping = ping;
        r.ceiling = ceiling;
        if (r.ping != oldPing || r.ceiling != oldCeiling || r.ceilingAt != oldAt) save();
    }

    /** The way (a RelayTransport.Way name) that last reached this relay on this network, or null. */
    public synchronized String way(String relayId) {
        Relay r = relay(relayId, false);
        return r == null || r.way.isEmpty() ? null : r.way;
    }

    public synchronized void noteWay(String relayId, String way) {
        Relay r = relay(relayId, true);
        if (r == null || way == null || way.equals(r.way)) return;
        r.way = way;
        save();
    }

    /** Whether this (relay, kind of address) couldn't be reached on this network lately (2.18.0). */
    public synchronized boolean unreachable(String relay, long now) {
        Relay r = relay(relay, false);
        return r != null && marked(r, now);
    }

    private static boolean marked(Relay r, long now) {
        return r.unreachableAt > 0 && now >= r.unreachableAt && now - r.unreachableAt < unreachableFor(r.failures);
    }

    /** It couldn't be reached: skip it for a while, longer each time it fails again after its wait (2.24.2). */
    public synchronized void noteUnreachable(String relay, long now) {
        Relay r = relay(relay, true);
        if (r == null) return;
        if (!marked(r, now)) r.failures = Math.min(r.failures + 1, UNREACHABLE_STEPS_MS.length);
        r.unreachableAt = now;
        save();
    }

    /** It was reached: forget that it once wasn't. */
    public synchronized void noteReachable(String relay) {
        Relay r = relay(relay, false);
        if (r == null || (r.unreachableAt == 0 && r.failures == 0)) return;
        r.unreachableAt = 0;
        r.failures = 0;
        save();
    }

    /** Everything, as one line per relay per network. */
    public synchronized String saved() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Net> n : nets.entrySet()) {
            for (Map.Entry<String, Relay> e : n.getValue().relays.entrySet()) {
                Relay r = e.getValue();
                b.append(n.getKey()).append('\t').append(n.getValue().used).append('\t').append(e.getKey()).append('\t')
                        .append(r.ping).append('\t').append(r.ceiling).append('\t').append(r.ceilingAt).append('\t').append(r.way)
                        .append('\t').append(r.unreachableAt).append('\t').append(r.failures).append('\n');
            }
        }
        return b.toString();
    }

    synchronized int networks() { return nets.size(); }

    // ----------------------------------------------------------------- inside

    private Relay relay(String relay, boolean create) {
        if (current.isEmpty() || relay == null) return null;
        Net n = nets.get(current);
        if (n == null) {
            if (!create) return null;
            n = new Net();
            n.used = currentSince;
            nets.put(current, n);
            prune(n.used);
        }
        String id = hash(relay);
        Relay r = n.relays.get(id);
        if (r == null && create) {
            if (n.relays.size() >= MAX_RELAYS) {
                Iterator<String> it = n.relays.keySet().iterator();
                it.next();
                it.remove();
            }
            r = new Relay();
            n.relays.put(id, r);
        }
        return r;
    }

    /** Keep the MAX_NETS used last, none unused for FORGET_MS (the one in use always stays). */
    private void prune(long now) {
        List<Map.Entry<String, Net>> all = new ArrayList<>(nets.entrySet());
        boolean changed = false;
        for (Map.Entry<String, Net> e : all) {
            if (!e.getKey().equals(current) && now - e.getValue().used > FORGET_MS) { nets.remove(e.getKey()); changed = true; }
        }
        while (nets.size() > MAX_NETS) {
            String oldest = null;
            long at = Long.MAX_VALUE;
            for (Map.Entry<String, Net> e : nets.entrySet()) {
                if (e.getKey().equals(current)) continue;
                if (e.getValue().used < at) { at = e.getValue().used; oldest = e.getKey(); }
            }
            if (oldest == null) break;
            nets.remove(oldest);
            changed = true;
        }
        if (changed) save();
    }

    private void save() { if (saver != null) saver.save(saved()); }

    private static int clampPing(int m) { return Math.max(RelayLine.MIN_PING_MINUTES, Math.min(RelayLine.MAX_PING_MINUTES, m)); }

    static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(("pup-net|" + s).getBytes(StandardCharsets.UTF_8));
            return RelayLine.hex(d, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
