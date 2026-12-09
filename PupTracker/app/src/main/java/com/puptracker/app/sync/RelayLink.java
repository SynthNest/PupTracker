package com.puptracker.app.sync;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Meeting the partner through a relay: a computer one of the couple leaves on, running the Pup Tracker relay
 * (relay/PupRelay.java). Plain Java, unit tested on the JVM against the real relay.
 *
 * <p>When the phones can't reach each other directly, both connect to the relay in the same meeting slot and say which
 * pair they belong to. The relay joins the two connections and from then on only passes bytes along; the phones then
 * talk exactly as after a firewall punch ({@link RemoteLink#negotiate}), encrypted with their pairing key.
 *
 * <p>What the relay learns: the phones' IP addresses, when they meet and how much they send. Not the key, not the
 * content. The pair's token is an HMAC of the pairing key (or the invite's secret), so it can't be turned back into
 * the key; someone who copies it can at most take the partner's place at the relay for one slot, and the knock that
 * follows fails without the key.
 */
public final class RelayLink {
    public static final int DEFAULT_PORT = 48400;
    static final byte[] MAGIC = ascii("PUPRLY1");
    static final int TOKEN_LEN = 32, PHONE_LEN = 16;
    static final byte WAIT = 'W', GO = 'G', NO = 'X';
    /** After the first relay joins us, how long to wait for another (when there are several) before picking one. */
    static final long SETTLE_MS = 400;
    private static final byte[] TOKEN_LABEL = ascii("PUPRLY-T");

    private RelayLink() {}

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    /** The pair's meeting token at the relay: the same on both phones, and not the key. */
    public static byte[] token(byte[] key) throws GeneralSecurityException { return RemoteLink.hmac(key, TOKEN_LABEL); }

    static byte[] hello(byte[] token, byte[] phone) { return SyncProtocol.concat(MAGIC, token, phone); }

    /** A relay that joined this phone to its partner. */
    public static final class Met {
        public final Socket socket;
        final byte[] match;
        Met(Socket socket, byte[] match) { this.socket = socket; this.match = match; }
    }

    /** How a try at the relays went, for telling the person what's wrong. */
    public static final class Outcome {
        public volatile boolean reached;  // some relay answered
        public volatile boolean refused;  // a relay said it's busy
        public volatile boolean needsKey; // a relay is private and this phone has no key for it (2.7)
        public volatile boolean wrongKey; // a relay didn't take this phone's key for it (2.7)
    }

    /**
     * Connect to one relay and wait there for the partner until the deadline. Returns the joined connection, or null
     * (couldn't connect, the relay said no, the partner didn't come, or {@code stop} was set).
     */
    public static Met meet(InetSocketAddress relay, byte[] token, byte[] phone, long deadlineMs, AtomicBoolean stop, Outcome outcome) {
        long left0 = deadlineMs - System.currentTimeMillis();
        if (left0 < 500) return null;
        Socket s;
        try { s = RelayTransport.open(relay, (int) Math.min(left0, 5000), true); } // 2.8: plainly, or as web traffic
        catch (IOException e) { return null; }
        boolean answered = false;
        try {
            try { RelayKey.prove(s, relay, (int) Math.max(1000, Math.min(deadlineMs - System.currentTimeMillis(), 8000))); }
            catch (RelayKey.Refused e) {
                RelayTransport.worked(relay, s);
                if (outcome != null) { outcome.reached = true; outcome.refused = true; if (e.reason == RelayKey.PRIVATE) outcome.needsKey = true; else outcome.wrongKey = true; }
                close(s);
                return null;
            }
            OutputStream out = s.getOutputStream();
            out.write(hello(token, phone));
            out.flush();
            InputStream in = s.getInputStream();
            s.setSoTimeout(300);
            boolean waiting = false;
            while (true) {
                if (stop.get() || System.currentTimeMillis() > deadlineMs) { close(s); return null; }
                int b;
                try { b = in.read(); } catch (SocketTimeoutException e) { continue; }
                if (b < 0) { if (!answered) RelayTransport.failed(relay, s); close(s); return null; }
                if (b == WAIT && !waiting) { waiting = true; answered = true; RelayTransport.worked(relay, s); if (outcome != null) outcome.reached = true; continue; }
                if (b == GO && waiting) {
                    byte[] match = readFully(in, 8, deadlineMs);
                    if (match == null) { close(s); return null; }
                    s.setSoTimeout(0);
                    return new Met(s, match);
                }
                if (b == NO) { answered = true; RelayTransport.worked(relay, s); }
                if (b == NO && outcome != null) {
                    outcome.reached = true; outcome.refused = true;
                    int why = -1;
                    try { s.setSoTimeout(1000); why = in.read(); } catch (IOException ignored) { }
                    if (why == RelayKey.PRIVATE) outcome.needsKey = true;
                    if (why == RelayKey.WRONG_KEY) outcome.wrongKey = true;
                }
                close(s);
                return null;
            }
        } catch (IOException e) {
            if (!answered) RelayTransport.failed(relay, s); // connected, but the relay never answered this way
            close(s);
            return null;
        }
    }

    /**
     * Wait at every relay at once. The first one that joins us wins; if another joins us within {@link #SETTLE_MS},
     * both phones keep the one with the smallest match id (the relay gives both ends of a join the same id), so they
     * always end up on the same connection.
     */
    public static Socket meetAny(List<InetSocketAddress> relays, final byte[] token, final byte[] phone, final long deadlineMs, final AtomicBoolean stop, final Outcome outcome) {
        if (relays.isEmpty()) return null;
        final LinkedBlockingQueue<Object> results = new LinkedBlockingQueue<>();
        final AtomicInteger running = new AtomicInteger(relays.size());
        final AtomicBoolean done = new AtomicBoolean();
        for (final InetSocketAddress r : relays) {
            Thread t = new Thread(() -> {
                Met m = meet(r, token, phone, deadlineMs, stop, outcome);
                synchronized (results) {
                    if (m != null && done.get()) close(m.socket);
                    else results.add(m != null ? m : "none");
                }
                running.decrementAndGet();
            }, "pup-relay-try");
            t.setDaemon(true);
            t.start();
        }
        List<Met> got = new ArrayList<>();
        int finished = 0;
        long settleUntil = 0;
        try {
            while (finished < relays.size()) {
                long now = System.currentTimeMillis();
                long until = got.isEmpty() ? deadlineMs + 1000 : settleUntil;
                if (now >= until || stop.get()) break;
                Object o = results.poll(Math.min(until - now, 300), TimeUnit.MILLISECONDS);
                if (o == null) continue;
                finished++;
                if (o instanceof Met) { got.add((Met) o); if (settleUntil == 0) settleUntil = System.currentTimeMillis() + SETTLE_MS; }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (results) {
            done.set(true);
            Object o;
            while ((o = results.poll()) != null) if (o instanceof Met) got.add((Met) o);
        }
        Met best = null;
        for (Met m : got) if (best == null || RemoteLink.compareUnsigned(m.match, best.match) < 0) best = m;
        for (Met m : got) if (m != best) close(m.socket);
        if (best == null || stop.get()) { if (best != null) close(best.socket); return null; }
        return best.socket;
    }

    /** Is a relay there? Returns how long it took to answer, in ms. Throws with a reason when it isn't. */
    public static long check(InetSocketAddress relay, int timeoutMs) throws IOException {
        long t0 = System.currentTimeMillis();
        RelayTransport.attempt(relay, timeoutMs, true, s -> {
            s.setSoTimeout(timeoutMs);
            RelayKey.prove(s, relay, timeoutMs);
            s.getOutputStream().write(hello(new byte[TOKEN_LEN], new byte[PHONE_LEN]));
            s.getOutputStream().flush();
            int b = s.getInputStream().read();
            if (b == NO) { int why = s.getInputStream().read(); if (why == RelayKey.PRIVATE || why == RelayKey.WRONG_KEY) throw new RelayKey.Refused(why); }
            if (b != WAIT) throw new IOException("not a Pup Tracker relay");
            return null;
        });
        return System.currentTimeMillis() - t0;
    }

    private static byte[] readFully(InputStream in, int n, long deadlineMs) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            if (System.currentTimeMillis() > deadlineMs + 2000) return null;
            int r;
            try { r = in.read(b, got, n - got); } catch (SocketTimeoutException e) { continue; }
            if (r < 0) return null;
            got += r;
        }
        return b;
    }

    static void close(Socket s) { try { s.close(); } catch (IOException ignored) { } }
}
