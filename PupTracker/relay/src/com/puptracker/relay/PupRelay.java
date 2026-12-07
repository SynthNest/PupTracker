package com.puptracker.relay;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Pup Tracker relay: a tiny program for a computer one of the couple leaves on (no account, no cloud). When two
 * paired phones can't reach each other directly, both connect here at the same moment and the relay joins the two
 * connections. It only passes bytes along: everything the phones say to each other is encrypted with their pairing
 * key, which the relay never sees.
 *
 * <pre>
 * phone â†’ relay : "PUPRLY1" | token(32) | phone(16)
 *                 token: HMAC(pairing key or invite secret, "PUPRLY-T"), the same on both phones of a pair
 *                 phone: a random id per app start, so a phone that reaches the relay twice isn't joined to itself
 * relay â†’ phone : 'W'                          heard you, waiting for your partner
 *                 'G' | match(8)               your partner is here: from now on every byte goes straight to them
 *                 'X' | reason(1)              not now (busy, timed out, already joined); the connection closes
 * </pre>
 * An all-zero token is a check: the relay answers 'W' and closes. A web browser opening the relay's address gets a short
 * page saying it's running, so it's easy to check from a phone.
 *
 * <p>Run: {@code java PupRelay.java [--port 48400]}. Plain Java 11+, no libraries.
 */
public final class PupRelay {
    public static final int DEFAULT_PORT = 48400;
    public static final byte[] MAGIC = "PUPRLY1".getBytes(StandardCharsets.US_ASCII);
    public static final int TOKEN_LEN = 32, PHONE_LEN = 16, HELLO_LEN = 7 + TOKEN_LEN + PHONE_LEN;
    public static final byte WAIT = 'W', GO = 'G', NO = 'X';
    public static final byte NO_BUSY = 1, NO_TIMEOUT = 2, NO_DUPLICATE = 3, NO_FULL = 4;

    // Limits, so a stranger who finds the relay can't tie it up.
    public int helloTimeoutMs = 10_000;
    public int waitMs = 45_000;            // how long a phone waits for its partner
    public int idleMs = 120_000;           // a joined pair that says nothing for this long is closed
    public long maxSessionMs = 30 * 60_000L;
    public long maxSessionBytes = 512L << 20;
    public int maxConnections = 400;
    public int maxPerAddress = 40;
    public int maxWaitingPerToken = 4;
    /** A phone reaching the relay twice in one meeting (IPv6 and IPv4) is joined to its partner only once. */
    public static final long DUPLICATE_MS = 8000;

    private final ServerSocket server;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    private final Map<String, List<Waiting>> waiting = new HashMap<>();    // by token, guarded by lock
    private final Map<String, Long> recentMatches = new HashMap<>();       // token|phone|phone â†’ when (DUPLICATE_MS), guarded by lock
    private final Map<String, Integer> perAddress = new HashMap<>();       // guarded by lock
    private final AtomicInteger open = new AtomicInteger();
    private final AtomicLong matches = new AtomicLong();
    private volatile boolean quiet;
    private volatile boolean closed;

    private static final class Waiting {
        final Socket s;
        final String phone;
        Socket partner;   // set (under lock) when matched
        byte[] match;
        PupRelay.Session session; // set (under this) once matched
        Waiting(Socket s, String phone) { this.s = s; this.phone = phone; }
    }

    public PupRelay(InetSocketAddress bind) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(bind, 128);
    }

    public int port() { return server.getLocalPort(); }
    public long matches() { return matches.get(); }
    public int openConnections() { return open.get(); }
    public PupRelay quiet() { quiet = true; return this; }

    /** Accept connections until {@link #close()}, on a background thread. */
    public PupRelay start() {
        Thread t = new Thread(this::acceptLoop, "relay-accept");
        t.setDaemon(true);
        t.start();
        return this;
    }

    public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        synchronized (lock) {
            for (List<Waiting> l : waiting.values()) for (Waiting w : l) closeQuietly(w.s);
            waiting.clear();
        }
    }

    private void acceptLoop() {
        while (!closed) {
            Socket s;
            try { s = server.accept(); } catch (IOException e) { if (closed) return; continue; }
            String addr = s.getInetAddress().getHostAddress();
            boolean ok;
            synchronized (lock) {
                int n = perAddress.getOrDefault(addr, 0);
                ok = open.get() < maxConnections && n < maxPerAddress;
                if (ok) { perAddress.put(addr, n + 1); open.incrementAndGet(); }
            }
            if (!ok) { refuse(s, NO_FULL); continue; }
            Thread t = new Thread(() -> {
                try { handle(s); }
                catch (Exception e) { /* the phone went away */ }
                finally {
                    closeQuietly(s);
                    synchronized (lock) {
                        open.decrementAndGet();
                        int n = perAddress.getOrDefault(addr, 1) - 1;
                        if (n <= 0) perAddress.remove(addr); else perAddress.put(addr, n);
                    }
                }
            }, "relay-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private void refuse(Socket s, byte why) {
        try { s.setSoTimeout(1000); s.getOutputStream().write(new byte[]{NO, why}); } catch (IOException ignored) { }
        closeQuietly(s);
    }

    private void handle(Socket s) throws IOException {
        s.setSoTimeout(helloTimeoutMs);
        s.setTcpNoDelay(true);
        InputStream in = s.getInputStream();
        byte[] hello = new byte[HELLO_LEN];
        int got = 0;
        while (got < 4) { int n = in.read(hello, got, 4 - got); if (n < 0) return; got += n; }
        String start = new String(hello, 0, 4, StandardCharsets.US_ASCII);
        if (start.equals("GET ") || start.equals("HEAD")) { webPage(s, in, start.equals("GET ")); return; }
        while (got < HELLO_LEN) { int n = in.read(hello, got, HELLO_LEN - got); if (n < 0) return; got += n; }
        for (int i = 0; i < MAGIC.length; i++) if (hello[i] != MAGIC[i]) return;
        String token = hex(hello, 7, TOKEN_LEN);
        String phone = hex(hello, 7 + TOKEN_LEN, PHONE_LEN);
        OutputStream out = s.getOutputStream();
        if (token.matches("^0+$")) { out.write(WAIT); out.flush(); return; } // a check from the app's settings

        Waiting me = new Waiting(s, phone);
        Waiting partner = null;
        byte refuse = 0;
        synchronized (lock) {
            pruneMatches();
            List<Waiting> list = waiting.computeIfAbsent(token, k -> new ArrayList<>());
            for (Iterator<Waiting> it = list.iterator(); it.hasNext(); ) {
                Waiting w = it.next();
                if (w.s.isClosed()) { it.remove(); continue; }
                if (w.phone.equals(phone)) continue;
                if (recentMatches.containsKey(pairKey(token, phone, w.phone))) { refuse = NO_DUPLICATE; it.remove(); refuseLater(w); break; }
                partner = w;
                it.remove();
                break;
            }
            if (refuse == 0 && partner == null && list.size() >= maxWaitingPerToken) refuse = NO_BUSY;
            if (partner != null) {
                byte[] match = new byte[8];
                random.nextBytes(match);
                partner.match = match;
                partner.partner = s;
                me.match = match;
                me.partner = partner.s;
                recentMatches.put(pairKey(token, phone, partner.phone), System.currentTimeMillis());
            } else if (refuse == 0) {
                list.add(me);
            }
            if (list.isEmpty()) waiting.remove(token);
        }
        if (refuse != 0) { out.write(new byte[]{NO, refuse}); out.flush(); return; }
        if (partner != null) {
            // Tell both, then pass bytes along. The waiting side's thread wakes up and does the same the other way.
            byte[] g = concat(new byte[]{GO}, me.match);
            Session session = new Session();
            synchronized (partner) {
                partner.notifyAll();
                partner.session = session;
            }
            synchronized (out) { out.write(WAIT); out.write(g); out.flush(); }
            OutputStream po = partner.s.getOutputStream();
            synchronized (po) { po.write(g); po.flush(); }
            matches.incrementAndGet();
            log("joined two phones (" + matches.get() + " so far, " + open.get() + " connections open)");
            session.ready();
            pump(s, partner.s, session);
            session.finish();
            return;
        }
        // Wait for the partner. Meanwhile notice if this phone goes away, so nobody gets joined to a closed connection.
        out.write(WAIT);
        out.flush();
        long until = System.currentTimeMillis() + waitMs;
        s.setSoTimeout(500);
        while (true) {
            Session session;
            synchronized (me) { session = me.session; }
            if (session != null) { session.awaitReady(); pump(s, me.partner, session); session.finish(); return; }
            if (System.currentTimeMillis() > until) {
                boolean stillWaiting;
                synchronized (lock) {
                    List<Waiting> list = waiting.get(token);
                    stillWaiting = list != null && list.remove(me);
                    if (list != null && list.isEmpty()) waiting.remove(token);
                }
                if (stillWaiting) { out.write(new byte[]{NO, NO_TIMEOUT}); out.flush(); return; }
                continue; // matched just now: the session arrives in a moment
            }
            try {
                int b = in.read();
                if (b < 0) {
                    synchronized (lock) {
                        List<Waiting> list = waiting.get(token);
                        if (list != null) { list.remove(me); if (list.isEmpty()) waiting.remove(token); }
                    }
                    synchronized (me) { if (me.session == null) return; }
                    closeQuietly(me.partner); // it left just as its partner arrived
                    return;
                }
                Session session2;
                synchronized (me) { session2 = me.session; }
                if (session2 == null) return; // a phone never speaks before it's joined
                // Joined a moment ago, and this phone has already started talking: pass that first byte along too.
                session2.awaitReady();
                OutputStream po = me.partner.getOutputStream();
                synchronized (po) { po.write(b); po.flush(); }
                session2.bytes.incrementAndGet();
                pump(s, me.partner, session2);
                session2.finish();
                return;
            } catch (SocketTimeoutException e) {
                // still waiting
            }
        }
    }

    private void refuseLater(Waiting w) {
        Thread t = new Thread(() -> refuse(w.s, NO_DUPLICATE), "relay-refuse");
        t.setDaemon(true);
        t.start();
    }

    /** One joined pair: both directions share its limits. */
    private final class Session {
        final long started = System.currentTimeMillis();
        final AtomicLong lastActive = new AtomicLong(started);
        final AtomicLong bytes = new AtomicLong();
        private boolean ready;
        synchronized void ready() { ready = true; notifyAll(); }
        private int ended;
        /** One direction is done: wait for the other (or a limit), so neither phone loses the last bytes. */
        synchronized void finish() {
            ended++;
            notifyAll();
            while (ended < 2 && !over()) { try { wait(1000); } catch (InterruptedException e) { return; } }
        }
        synchronized void awaitReady() { long until = System.currentTimeMillis() + 5000; while (!ready && System.currentTimeMillis() < until) { try { wait(500); } catch (InterruptedException e) { return; } } }
        boolean over() {
            long now = System.currentTimeMillis();
            return now - lastActive.get() > idleMs || now - started > maxSessionMs || bytes.get() > maxSessionBytes;
        }
    }

    /** Copy from one phone to the other until either side closes or a limit is reached; then close both. */
    private void pump(Socket from, Socket to, Session session) {
        byte[] buf = new byte[16 * 1024];
        try {
            from.setSoTimeout(1000);
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            while (!session.over()) {
                int n;
                try { n = in.read(buf); } catch (SocketTimeoutException e) { continue; }
                if (n < 0) break;
                session.lastActive.set(System.currentTimeMillis());
                session.bytes.addAndGet(n);
                synchronized (out) { out.write(buf, 0, n); out.flush(); }
            }
        } catch (IOException ignored) {
            // either phone went away
        } finally {
            // Let the other side finish sending what it has, then close: a half-close keeps the last bytes.
            try { to.shutdownOutput(); } catch (IOException ignored) { }
            try { from.shutdownInput(); } catch (IOException ignored) { }
            if (session.over()) { closeQuietly(from); closeQuietly(to); }
        }
    }

    private void pruneMatches() {
        long cutoff = System.currentTimeMillis() - DUPLICATE_MS;
        recentMatches.values().removeIf(t -> t < cutoff);
    }

    private static String pairKey(String token, String a, String b) { return token + "|" + (a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a); }

    private void webPage(Socket s, InputStream in, boolean body) throws IOException {
        byte[] buf = new byte[2048];
        int got = 0;
        try { while (got < buf.length) { int n = in.read(buf, got, buf.length - got); if (n < 0) break; got += n; if (new String(buf, 0, got, StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) break; } }
        catch (SocketTimeoutException ignored) { }
        String html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Pup Tracker relay</title></head>"
                + "<body style=\"font-family:sans-serif;padding:2em;max-width:30em\"><h1>&#x1F43E; Pup Tracker relay is running</h1>"
                + "<p>Your phone reached it, so the app can use it. Put this address in Pup Tracker under Settings &rarr; Stay in sync when apart &rarr; Relay computer.</p></body></html>";
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        if (body) out.write(b);
        out.flush();
    }

    private void log(String m) {
        if (!quiet) System.out.println(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "  " + m);
    }

    static String hex(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = off; i < off + len; i++) sb.append(Character.forDigit((b[i] >> 4) & 15, 16)).append(Character.forDigit(b[i] & 15, 16));
        return sb.toString();
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static void closeQuietly(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }

    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else { System.err.println("Usage: java PupRelay.java [--port " + DEFAULT_PORT + "]"); System.exit(2); }
        }
        // "::" listens on IPv6 and IPv4 together.
        PupRelay r = new PupRelay(new InetSocketAddress(InetAddress.getByName("::"), port));
        r.log("Pup Tracker relay listening on port " + r.port() + " (IPv6 and IPv4). Leave this running; Ctrl+C stops it.");
        r.acceptLoop();
    }
}
