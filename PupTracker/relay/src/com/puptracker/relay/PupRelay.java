package com.puptracker.relay;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.net.SocketAddress;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Locale;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.File;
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
 * phone → relay : "PUPRLY1" | token(32) | phone(16)
 *                 token: HMAC(pairing key or invite secret, "PUPRLY-T"), the same on both phones of a pair
 *                 phone: a random id per app start, so a phone that reaches the relay twice isn't joined to itself
 * relay → phone : 'W'                          heard you, waiting for your partner
 *                 'G' | match(8)               your partner is here: from now on every byte goes straight to them
 *                 'X' | reason(1)              not now (busy, timed out, already joined); the connection closes
 * </pre>
 * An all-zero token is a check: the relay answers 'W' and closes. A web browser opening the relay's address gets a short
 * page saying it's running, so it's easy to check from a phone.
 *
 * <p>Since 2.5 phones also keep a line open to the relay, and it holds sealed messages for a phone that's offline (see
 * "always-on lines and the mailbox" below).
 *
 * <p>Run: {@code java PupRelay.java [--port 48400] [--data mailbox]}. Plain Java 11+, no libraries.
 */
public final class PupRelay {
    public static final int DEFAULT_PORT = 48400;
    /** The web's own port. Phones try it when the relay's port is blocked (2.8); the relay can answer there too (2.9.11). */
    public static final int WEB_PORT = 443;
    public static final byte[] MAGIC = "PUPRLY1".getBytes(StandardCharsets.US_ASCII);
    public static final int TOKEN_LEN = 32, PHONE_LEN = 16, HELLO_LEN = 7 + TOKEN_LEN + PHONE_LEN;
    public static final byte WAIT = 'W', GO = 'G', NO = 'X';
    public static final byte NO_BUSY = 1, NO_TIMEOUT = 2, NO_DUPLICATE = 3, NO_FULL = 4;
    /** 2.7: this relay is private and the phone didn't show its key / showed a wrong one (or too many wrong ones). */
    public static final byte NO_PRIVATE = 9, NO_WRONG_KEY = 10;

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
    // 2.9.11: more ports the same relay answers on (port 443, for routers that can only forward a port to the same
    // port). Same relay, same rules and limits: only the way in differs.
    private final List<ServerSocket> extraPorts = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    private final Map<String, List<Waiting>> waiting = new HashMap<>();    // by token, guarded by lock
    private final Map<String, Long> recentMatches = new HashMap<>();       // token|phone|phone → when (DUPLICATE_MS), guarded by lock
    private final Map<String, Integer> perAddress = new HashMap<>();       // guarded by lock
    // 2.9.7: connections that haven't yet shown they're a phone (no key proven, no line or meet-up started), oldest
    // first. When the relay is full, the oldest of these makes room, so strangers holding silent connections from many
    // addresses can't keep real phones out.
    private final java.util.LinkedHashMap<Socket, Boolean> unproven = new java.util.LinkedHashMap<>(); // guarded by lock
    private final ThreadLocal<Socket> acceptedHere = new ThreadLocal<>(); // the connection this thread serves
    private final AtomicInteger open = new AtomicInteger();
    private final AtomicInteger lineIds = new AtomicInteger();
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
    /** Connections that came as secure web traffic (2.8) since the relay started. */
    public int webConnections() { return webConnections.get(); }
    public int openConnections() { return open.get(); }
    public PupRelay quiet() { quiet = true; return this; }

    // ----------------------------------------------------------------- app updates (2.5.12)
    // The relay can hand out the newest version of the app, so phones update themselves with no store and no cloud.
    // publish-update.ps1 puts the APK and latest.json in the updates folder. Phones fetch them over plain HTTP:
    //   GET /pup-update/latest.json   {versionCode, versionName, file, size, sha256, notes}
    //   GET /pup-update/<file>.apk
    // Nothing here has to be trusted: a phone only installs an APK that matches the size and SHA-256 in latest.json,
    // is newer than what it has and is signed with the same key, and Android asks the person before installing it.
    public static final String UPDATE_PREFIX = "/pup-update/";
    static final java.util.regex.Pattern UPDATE_FILE =
            java.util.regex.Pattern.compile("^(latest\\.json|PupTracker-[0-9][0-9A-Za-z._-]{0,40}\\.apk)$");
    public static final long MAX_UPDATE_BYTES = 150L << 20;
    private volatile File updatesDir;                                    // null: no updates handed out

    /** Hand out app updates from this folder (see "app updates" above). */
    public PupRelay serveUpdatesFrom(File dir) { updatesDir = dir; return this; }

    /** Accept connections until {@link #close()}, on a background thread. */
    public PupRelay start() {
        Thread t = new Thread(() -> acceptLoop(server), "relay-accept");
        t.setDaemon(true);
        t.start();
        return this;
    }

    /**
     * Also answer on another port (2.9.11), e.g. 443 on a computer whose router can only forward outside port 443 to
     * port 443. Returns false, changing nothing, when that port can't be had (another program has it).
     */
    public boolean alsoListen(InetSocketAddress bind) {
        if (closed) return false;
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(bind, 128);
        } catch (IOException | RuntimeException e) {
            if (ss != null) try { ss.close(); } catch (IOException ignored) { }
            return false;
        }
        extraPorts.add(ss);
        final ServerSocket accepting = ss;
        Thread t = new Thread(() -> acceptLoop(accepting), "relay-accept-" + ss.getLocalPort());
        t.setDaemon(true);
        t.start();
        if (closed) { try { ss.close(); } catch (IOException ignored) { } return false; }
        return true;
    }

    /** The other ports this relay answers on (2.9.11). */
    public List<Integer> extraPorts() {
        List<Integer> l = new ArrayList<>();
        for (ServerSocket ss : extraPorts) if (!ss.isClosed()) l.add(ss.getLocalPort());
        return l;
    }

    public void close() {
        closed = true;
        saveInboxes();
        try { server.close(); } catch (IOException ignored) { }
        for (ServerSocket ss : extraPorts) try { ss.close(); } catch (IOException ignored) { }
        synchronized (lock) {
            for (List<Waiting> l : waiting.values()) for (Waiting w : l) closeQuietly(w.s);
            waiting.clear();
            for (Line l : lines) closeQuietly(l.s);
        }
    }

    private void acceptLoop(ServerSocket server) {
        while (!closed && !server.isClosed()) {
            Socket s;
            try { s = server.accept(); } catch (IOException e) { if (closed || server.isClosed()) return; continue; }
            String addr = addrKey(s.getInetAddress());
            boolean ok;
            Socket makeRoom = null;
            synchronized (lock) {
                int n = perAddress.getOrDefault(addr, 0);
                long[] c = counts(addr, System.currentTimeMillis());
                boolean fromHereOk = n < maxPerAddress && ++c[1] <= maxConnectsPerMinute;
                boolean room = open.get() < maxConnections;
                if (fromHereOk && !room) {
                    java.util.Iterator<Socket> oldest = unproven.keySet().iterator();
                    if (oldest.hasNext()) { makeRoom = oldest.next(); oldest.remove(); room = true; }
                }
                ok = fromHereOk && room;
                if (ok) { perAddress.put(addr, n + 1); open.incrementAndGet(); unproven.put(s, Boolean.TRUE); }
            }
            if (makeRoom != null) { vlog("full: dropped the oldest connection that hadn't shown it's a phone"); closeQuietly(makeRoom); }
            if (!ok) { refuse(s, NO_FULL); continue; }
            Thread t = new Thread(() -> {
                acceptedHere.set(s);
                try { handle(s); }
                catch (Exception e) { /* the phone went away */ }
                finally {
                    closeQuietly(s);
                    synchronized (lock) {
                        unproven.remove(s);
                        plainSockets.remove(s);
                        keyedSockets.remove(s);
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

    // ------------------------------------------------------------------ the web envelope (2.8)
    // Networks that only let web browsing through block unusual connections. So a phone can also reach the relay as
    // secure web traffic on this same port: TLS (the relay's own certificate, made the first time and kept as tls.p12
    // in the data folder), then a WebSocket at /pup-ws (WsSocket). Inside it everything is exactly as before; the
    // relay can't tell the difference past this point. Plain connections keep working for every phone.
    static final int PLAIN = 0, IN_TLS = 1, IN_WEBSOCKET = 2;
    private final Object tlsLock = new Object();
    private javax.net.ssl.SSLContext tls;
    private final AtomicInteger webConnections = new AtomicInteger();

    private javax.net.ssl.SSLContext tlsContext() {
        synchronized (tlsLock) {
            if (tls == null) {
                try { tls = WsSocket.serverContext(dataDir, random); }
                catch (Exception e) { log("Secure web connections unavailable: " + e); }
            }
            return tls;
        }
    }

    /** A TLS connection on the usual port: the handshake, then the request inside it. */
    private void overTls(Socket s, byte[] first) throws IOException {
        javax.net.ssl.SSLContext c = tlsContext();
        if (c == null) return;
        javax.net.ssl.SSLSocket t;
        try {
            // createSocket(Socket, InputStream consumed, boolean): the 4 bytes already read go to TLS first. Called by
            // name because the app's tests compile this file against Android's library, which doesn't have it.
            javax.net.ssl.SSLSocketFactory f = c.getSocketFactory();
            t = (javax.net.ssl.SSLSocket) javax.net.ssl.SSLSocketFactory.class.getMethod("createSocket", Socket.class, InputStream.class, boolean.class)
                    .invoke(f, s, new java.io.ByteArrayInputStream(first, 0, 4), true);
        } catch (ReflectiveOperationException e) {
            throw new IOException("tls", e);
        }
        t.setUseClientMode(false);
        t.setSoTimeout(helloTimeoutMs);
        t.startHandshake();
        inner(t, IN_TLS);
    }

    /** A connection inside the envelope: handled like any other, and forgotten again when it ends. */
    private void inner(Socket w, int layer) throws IOException {
        try { handle(w, layer); }
        finally {
            synchronized (lock) { plainSockets.remove(w); keyedSockets.remove(w); }
            closeQuietly(w);
        }
    }

    private void handle(Socket s) throws IOException { handle(s, PLAIN); }

    /** This thread's connection has shown it's a phone: a full relay doesn't drop it to make room (2.9.7). */
    private void proven() {
        Socket a = acceptedHere.get();
        if (a != null) synchronized (lock) { unproven.remove(a); }
    }

    private void handle(Socket s, int layer) throws IOException {
        s.setSoTimeout(helloTimeoutMs);
        s.setTcpNoDelay(true);
        InputStream in = s.getInputStream();
        byte[] hello = new byte[HELLO_LEN];
        int got = 0;
        while (got < 4) { int n = in.read(hello, got, 4 - got); if (n < 0) return; got += n; }
        String start = new String(hello, 0, 4, StandardCharsets.US_ASCII);
        if (layer == PLAIN && WsSocket.looksLikeTls(hello)) { overTls(s, hello); return; }
        boolean web = start.equals("GET ") || start.equals("HEAD");
        if (layer == IN_TLS && !web) return; // inside TLS: web requests (app updates) and the WebSocket only
        // Open to anyone: the plain page, invite links, app updates (old phones must always be able to update) and the
        // owner's remote control (it has its own code), so a private relay never locks anyone out of fixing things.
        if (web) { webPage(s, in, start.equals("GET "), layer); return; }
        if (start.equals("PUPA")) { handleAdmin(s, in); return; }
        String addr = addrKey(s.getInetAddress());
        boolean keyed = false;
        if (start.equals("PUPK")) {
            if (!proveKey(s, in, addr)) return;
            keyed = true;
            proven();
            got = 0;
            while (got < 4) { int n = in.read(hello, got, 4 - got); if (n < 0) return; got += n; }
            start = new String(hello, 0, 4, StandardCharsets.US_ASCII);
        }
        noteUse(addr, keyed);
        synchronized (lock) { (keyed ? keyedSockets : plainSockets).add(s); }
        if (privateOnly && !keyed) {
            OutputStream o = s.getOutputStream();
            o.write(new byte[]{NO, NO_PRIVATE});
            o.flush();
            return;
        }
        if (start.equals("PUPL")) { handleLine(s, in); return; }
        while (got < HELLO_LEN) { int n = in.read(hello, got, HELLO_LEN - got); if (n < 0) return; got += n; }
        for (int i = 0; i < MAGIC.length; i++) if (hello[i] != MAGIC[i]) return;
        proven();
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

    // ================================================================= always-on lines and the mailbox (2.5)
    //
    // A phone keeps one connection (a "line") open to the relay. On it, the phone says which inboxes are its own (by
    // their claim: inbox = SHA-256("PUPIN1" | claim), so only someone who can make the claim, the phone and its
    // partner, receives from it) and whose inboxes it watches (its partners'), to hear when they come and go. A message
    // posted to an inbox goes straight down the owner's line if it's connected, and is also kept (when asked) until the
    // owner says it has it. Messages are sealed by the phones with their pairing key: the relay can't read or change
    // them, only hold and pass them on.
    //
    // phone → relay: "PUPLINE2" | ping minutes(1), then frames: type(1) | length(4) | body
    //   'S' (claim(32) | post check(32)) each, ≤16: these inboxes are mine (replaces the earlier list), and only someone
    //       holding the post pass whose SHA-256 ("PUPPOSTH" | pass) is the post check may leave letters in them (the
    //       phones make the pass from their pairing key, so strangers can't fill the mailbox); kept messages follow
    //   'W' inboxes(32 each, ≤16)   tell me when these come and go
    //   'M' inbox(32) | post pass(32) | keep(1) | slot(1) | sealed message → 'K' status (1 handed over now, 2 kept, 3 both,
    //       0 no). A wrong pass, or an inbox nobody has claimed yet, gets 'K' 0 and the line is closed.
    //   'A' message id(8)           I have it: forget it
    //   'q' answer to a ping;  'p' a ping from the phone (answered with 'q')
    // relay → phone: 'H' version(1) once, 'D' inbox | id(8) | slot(1) | sealed message, 'P' inbox | present(1),
    //   'K' status, 'p' ping (every "ping minutes", so a sleeping phone's network stays open), 'q',
    //   'I' (2.9.6) where else this relay answers, right after 'H': (length(1) = 4 or 16 | address | port(2)) each, at
    //       most one IPv4 and one IPv6; phones may try the other one and keep whichever lasts longer on their network.
    //       Old apps skip frames they don't know.
    // A kept message replaces the one kept before in the same inbox and slot (each holds a phone's whole shared
    // state, so only the newest matters).

    public static final byte[] LINE_MAGIC = "PUPLINE2".getBytes(StandardCharsets.US_ASCII);

    /** The 'I' frame's body: where else phones can reach this relay (empty: nothing to tell). */
    private volatile byte[] alsoAt = new byte[0];

    /**
     * Where else phones can reach this relay (2.9.6): its public IPv4 and lasting IPv6 address, each with the port
     * that reaches it from outside. Nulls and addresses that aren't on the internet are left out; one per kind.
     */
    public PupRelay alsoAt(List<InetSocketAddress> where) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        boolean four = false, six = false;
        for (InetSocketAddress a : where == null ? java.util.Collections.<InetSocketAddress>emptyList() : where) {
            if (a == null || a.isUnresolved() || a.getPort() <= 0) continue;
            InetAddress ip = a.getAddress();
            boolean v6 = ip instanceof java.net.Inet6Address;
            if (v6 ? six : four) continue;
            if (!announceLocal && (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isSiteLocalAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress())) continue;
            byte[] raw = ip.getAddress();
            b.write(raw.length);
            b.write(raw, 0, raw.length);
            b.write(a.getPort() >>> 8);
            b.write(a.getPort() & 0xff);
            if (v6) six = true; else four = true;
        }
        byte[] now = b.toByteArray();
        if (!java.util.Arrays.equals(now, alsoAt)) {
            alsoAt = now;
            if (now.length > 0) log("Phones are told this relay also answers on " + (four && six ? "IPv4 and IPv6" : six ? "IPv6" : "IPv4") + ".");
        }
        return this;
    }

    /** Tests: tell phones about loopback addresses too. */
    public volatile boolean announceLocal;

    /** "host:port" or "[v6]:port" → an address (null when it isn't one). Literal addresses only: nothing is looked up. */
    public static InetSocketAddress literalAddress(String s) {
        if (s == null) return null;
        s = s.trim();
        int colon = s.lastIndexOf(':');
        if (colon <= 0) return null;
        String host = s.substring(0, colon), port = s.substring(colon + 1);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (!host.matches("[0-9a-fA-F:.]+") || !(host.contains(":") || host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+"))) return null;
        try {
            int p = Integer.parseInt(port);
            if (p < 1 || p > 65535) return null;
            return new InetSocketAddress(InetAddress.getByName(host), p);
        } catch (NumberFormatException | IOException e) {
            return null;
        }
    }
    static final byte[] POST_LABEL = "PUPPOSTH".getBytes(StandardCharsets.US_ASCII);
    static final int POST_HEAD = 32 + 32 + 2;
    public static final int MAX_MESSAGE = 9 << 20;
    public static final int MAX_INTEREST = 16;
    public static final int KEEP = 1, NOW = 1, KEPT = 2;
    static final long MAX_QUEUED = 24L << 20;

    public int maxLines = 300;
    public long maxStoredBytes = 512L << 20;
    public long maxStoredPerAddress = 64L << 20;
    public long keepMs = 30L * 24 * 3600 * 1000;
    public int maxPostsPerMinute = 60;
    public int maxLinesPerAddress = 10;
    public int maxConnectsPerMinute = 60;            // new connections from one address
    public int maxNewInboxesPerHour = 64;            // inboxes one address may register
    public int maxInboxes = 20_000;
    public long inboxKeepMs = 90L * 24 * 3600 * 1000; // an inbox nobody claimed for this long is forgotten
    public long maxInFlightBytes = 96L << 20;         // letters being read at once, all lines together
    public int claimWithinMs = 30_000;                // a line that doesn't say whose it is by then is closed

    private final Map<String, Line> owners = new HashMap<>();          // inbox → the line that claimed it, guarded by lock
    private final Map<String, java.util.Set<Line>> watchers = new HashMap<>(); // inbox → lines watching, guarded by lock
    private final Map<String, Kept> kept = new HashMap<>();            // inbox|slot → message, guarded by lock
    private final java.util.Set<Line> lines = new java.util.HashSet<>(); // guarded by lock
    private long keptBytes;                                            // guarded by lock
    private long lastKeptAt;                                           // guarded by lock
    private File dataDir;                                              // null: kept in memory only
    private final Map<String, Inbox> inboxes = new java.util.LinkedHashMap<>(); // registered inboxes, guarded by lock
    private boolean inboxesChanged;                                    // guarded by lock
    private final Map<String, long[]> addressCounts = new HashMap<>(); // addr → {minute, connects, hour, new inboxes}, guarded by lock
    private final AtomicLong inFlight = new AtomicLong();

    /** An inbox a phone has claimed: who may post to it (by the hash of the pair's post pass) and when it was last seen. */
    private static final class Inbox {
        final byte[] postCheck;
        long seen;
        Inbox(byte[] postCheck, long seen) { this.postCheck = postCheck; this.seen = seen; }
    }

    private static final class Kept {
        final String inbox, from;
        final int slot;
        final byte[] id;
        final long at;
        final int size;
        byte[] blob;   // in memory, or null when it's in a file
        File file;
        Kept(String inbox, int slot, byte[] id, long at, String from, byte[] blob) { this.inbox = inbox; this.slot = slot; this.id = id; this.at = at; this.from = from; this.size = blob.length; this.blob = blob; }
    }

    private final class Line {
        final Socket s;
        final OutputStream out;
        final String addr;
        final long pingMs;
        final java.util.Set<String> mine = new java.util.HashSet<>(), watching = new java.util.HashSet<>(); // guarded by lock
        volatile long lastHeard = System.currentTimeMillis(), lastPing = System.currentTimeMillis();
        long minute; int posts;
        // Its phone connected again on another line and took all its inboxes there (2.9.8): this one is left over,
        // usually because a mobile network forgot it without a word, and only waits for its read timeout.
        boolean replaced; // guarded by lock
        // When a kept letter was handed to it and nothing has been heard since (2.9.9): every phone says it took one
        // (an 'A') within seconds, so silence means the network dropped this connection without a word. No extra ping:
        // letters stand in for pings (2.9.4), and a phone counts pings to learn how far apart they can be.
        volatile long awaitingSince, answerBy;
        /** A kept letter of this size went out on this line: expect to hear something soon (allowing for a slow mobile
         *  connection to bring a big letter in first). */
        synchronized void expectAnswer(int bytes) {
            long now = System.currentTimeMillis();
            if (awaitingSince == 0 || lastHeard >= awaitingSince) { awaitingSince = now; answerBy = 0; } // the last one was answered
            answerBy = Math.max(answerBy, now + answerWithinMs + bytes / 8);
        }
        final int id = lineIds.incrementAndGet(); // for the verbose log
        final long openedAt = System.currentTimeMillis();
        Line(Socket s, String addr, long pingMs) throws IOException { this.s = s; this.out = new java.io.BufferedOutputStream(s.getOutputStream(), 16 << 10); this.addr = addr; this.pingMs = pingMs; }
        // Writes go through a queue and this line's own writer thread, so a phone that stops reading can't hold up
        // the sender (another phone, or the pinger). Too much waiting for a phone that doesn't read closes its line.
        private final java.util.concurrent.LinkedBlockingQueue<byte[][]> queue = new java.util.concurrent.LinkedBlockingQueue<>();
        private final AtomicLong queued = new AtomicLong();
        private Thread writer;
        void send(int type, byte[]... parts) throws IOException {
            if (s.isClosed()) throw new IOException("closed");
            int len = 0;
            for (byte[] p : parts) len += p.length;
            byte[][] frame = new byte[parts.length + 1][];
            frame[0] = new byte[]{(byte) type, (byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
            System.arraycopy(parts, 0, frame, 1, parts.length);
            if (queued.addAndGet(len + 5) > MAX_QUEUED) { vlog("line " + id + ": not reading, closing"); closeQuietly(s); throw new IOException("not reading"); }
            synchronized (this) {
                if (writer == null) {
                    writer = new Thread(this::writeLoop, "relay-line-out");
                    writer.setDaemon(true);
                    writer.start();
                }
            }
            queue.add(frame);
        }
        private void writeLoop() {
            try {
                while (!s.isClosed()) {
                    byte[][] frame = queue.poll(30, java.util.concurrent.TimeUnit.SECONDS);
                    if (frame == null) continue;
                    long n = 0;
                    for (byte[] p : frame) { out.write(p); n += p.length; }
                    if (queue.isEmpty()) out.flush();
                    queued.addAndGet(-n);
                    // Anything sent keeps the connection fresh in every router on the way, as a ping would: the next
                    // ping comes a full interval after it, so a phone getting letters isn't also woken for pings (2.9.4).
                    lastPing = System.currentTimeMillis();
                }
            } catch (IOException | InterruptedException e) {
                if (!s.isClosed()) vlog("line " + id + ": couldn't write (" + e.getClass().getSimpleName() + "), closing");
                closeQuietly(s);
            }
        }
        /** Wait (a little) until everything queued has gone out, before the line is closed. */
        void drain(long ms) {
            long until = System.currentTimeMillis() + ms;
            while (queued.get() > 0 && !s.isClosed() && System.currentTimeMillis() < until) {
                try { Thread.sleep(10); } catch (InterruptedException e) { return; }
            }
        }
        void sendQuietly(int type, byte[]... parts) { try { send(type, parts); } catch (IOException e) { closeQuietly(s); } }
    }

    /** Keep messages in this folder, so they survive a restart (sealed, as they arrived). */
    public PupRelay keepIn(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + dir);
        dataDir = dir;
        long now = System.currentTimeMillis();
        loadInboxes();
        loadNames();
        File[] files = dir.listFiles((d, n) -> n.endsWith(".msg"));
        if (files == null) return this;
        synchronized (lock) {
            for (File f : files) {
                try {
                    byte[] all = java.nio.file.Files.readAllBytes(f.toPath());
                    String name = f.getName();
                    if (all.length < 16 + 1 || !name.matches("^[0-9a-f]{64}-[0-9](-[0-9a-f]{16})?\\.msg$")) { f.delete(); continue; }
                    long at = 0;
                    for (int i = 8; i < 16; i++) at = (at << 8) | (all[i] & 0xff);
                    int fromLen = all[16] & 0xff;
                    if (now - at > keepMs || all.length < 17 + fromLen) { f.delete(); continue; }
                    String from = new String(all, 17, fromLen, StandardCharsets.US_ASCII);
                    byte[] blob = java.util.Arrays.copyOfRange(all, 17 + fromLen, all.length);
                    Kept k = new Kept(name.substring(0, 64), name.charAt(65) - '0', java.util.Arrays.copyOf(all, 8), at, from, blob);
                    k.blob = null;
                    k.file = f;
                    Kept other = kept.get(k.inbox + "|" + k.slot);
                    if (other != null) { // two for one slot (a crash between writing and removing): keep the newer
                        if (other.at >= k.at) { f.delete(); continue; }
                        keptBytes -= other.size;
                        other.file.delete();
                    }
                    kept.put(k.inbox + "|" + k.slot, k);
                    keptBytes += k.size;
                    lastKeptAt = Math.max(lastKeptAt, at);
                } catch (IOException e) { /* unreadable: leave it */ }
            }
        }
        return this;
    }

    public int keptMessages() { synchronized (lock) { return kept.size(); } }
    public int knownInboxes() { synchronized (lock) { return inboxes.size(); } }

    private void evictOldestInbox() { // call under lock
        String oldest = null;
        long at = Long.MAX_VALUE;
        for (Map.Entry<String, Inbox> e : inboxes.entrySet()) if (e.getValue().seen < at && !owners.containsKey(e.getKey())) { at = e.getValue().seen; oldest = e.getKey(); }
        if (oldest == null) oldest = inboxes.keySet().iterator().next();
        inboxes.remove(oldest);
        inboxesChanged = true;
    }

    /** Registered inboxes (inbox, post check, last seen), so letters can be posted for a phone after a restart. */
    private void loadInboxes() {
        File f = new File(dataDir, "inboxes.txt");
        if (!f.isFile()) return;
        long now = System.currentTimeMillis();
        try {
            for (String l : java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.US_ASCII)) {
                String[] p = l.trim().split(" ");
                if (p.length != 3 || !p[0].matches("^[0-9a-f]{64}$") || !p[1].matches("^[0-9a-f]{64}$")) continue;
                long seen;
                try { seen = Long.parseLong(p[2]); } catch (NumberFormatException e) { continue; }
                if (now - seen > inboxKeepMs) continue;
                synchronized (lock) { if (inboxes.size() < maxInboxes) inboxes.put(p[0], new Inbox(unhex(p[1]), seen)); }
            }
        } catch (IOException e) { /* start without them: phones register again when they connect */ }
    }

    private void saveInboxes() {
        if (dataDir == null) return;
        StringBuilder sb = new StringBuilder();
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (!inboxesChanged) return;
            inboxesChanged = false;
            for (Iterator<Map.Entry<String, Inbox>> it = inboxes.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Inbox> e = it.next();
                if (now - e.getValue().seen > inboxKeepMs && !owners.containsKey(e.getKey())) { it.remove(); continue; }
                sb.append(e.getKey()).append(' ').append(hex(e.getValue().postCheck, 0, 32)).append(' ').append(e.getValue().seen).append('\n');
            }
        }
        File f = new File(dataDir, "inboxes.txt"), tmp = new File(dataDir, "inboxes.tmp");
        try {
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) { o.write(sb.toString().getBytes(StandardCharsets.US_ASCII)); o.getFD().sync(); }
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            synchronized (lock) { inboxesChanged = true; }
        }
    }
    public int lines() { synchronized (lock) { return lines.size(); } }

    /**
     * When a phone's line last came in from an internet IPv4 address (0: not since the relay started). Such a phone
     * reached this computer through the router's port forward, so the forward works, made by hand or not. Kept in
     * memory only, for the setup window (2.9.5).
     */
    public volatile long lastLineFromInternetV4;

    /** An IPv4 address on the internet: not this home's, not loopback, link-local, carrier-internal or multicast. */
    public static boolean isInternetV4(InetAddress a) {
        if (!(a instanceof java.net.Inet4Address)) return false;
        byte[] b = a.getAddress();
        int x = b[0] & 255, y = b[1] & 255;
        if (a.isSiteLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()) return false;
        return x != 0 && !(x == 100 && y >= 64 && y < 128) && x < 240;
    }

    private void handleLine(Socket s, InputStream in) throws IOException {
        byte[] rest = new byte[LINE_MAGIC.length - 4 + 1];
        int got = 0;
        while (got < rest.length) { int n = in.read(rest, got, rest.length - got); if (n < 0) return; got += n; }
        for (int i = 4; i < LINE_MAGIC.length; i++) if (rest[i - 4] != LINE_MAGIC[i]) return;
        int minutes = Math.max(1, Math.min(30, rest[rest.length - 1] & 0xff));
        Line line = new Line(s, addrKey(s.getInetAddress()), minutes * pingMinuteMs);
        if (isInternetV4(s.getInetAddress())) lastLineFromInternetV4 = System.currentTimeMillis();
        List<Line> leftOver = new ArrayList<>();
        synchronized (lock) {
            // Lines another line of the same phone has taken over don't count, and go now (2.9.8): on mobile data a
            // phone whose connections were dropped silently over and over filled the limit with them and was then
            // turned away as "full" for minutes at a time.
            int fromHere = 0, stale = 0;
            for (Line l : lines) {
                if (l.replaced) { stale++; if (l.addr.equals(line.addr) || lines.size() >= maxLines) leftOver.add(l); }
                else if (l.addr.equals(line.addr)) fromHere++;
            }
            if (lines.size() - stale >= maxLines || fromHere >= maxLinesPerAddress) {
                vlog("line refused from " + masked(line.addr) + ": full (" + lines.size() + " lines, " + fromHere + " from there)");
                refuse(s, NO_FULL);
                return;
            }
            lines.removeAll(leftOver);
            lines.add(line);
        }
        for (Line l : leftOver) { vlog("line " + l.id + " closed: its phone is on another line now"); closeQuietly(l.s); }
        proven();
        vlog("line " + line.id + " opened from " + masked(line.addr) + ", pings every " + minutes + " min");
        ensurePinger();
        String why = "relay stopping";
        try {
            s.setSoTimeout(claimWithinMs); // until it says whose it is
            line.send('H', new byte[]{2});
            byte[] also = alsoAt;
            if (also.length > 0) line.send('I', also); // 2.9.6
            java.io.DataInputStream d = new java.io.DataInputStream(in);
            boolean claimed = false;
            while (!closed) {
                int type = d.read();
                if (type < 0) { why = "phone closed it"; return; }
                int len = d.readInt();
                why = "bad frame '" + (char) type + "'";
                if (type == 'M') {
                    if (!claimed || len < POST_HEAD + 16 || len > POST_HEAD + MAX_MESSAGE) return;
                    if (!takePost(line, d, len)) { why = "letter refused"; return; }
                    continue;
                }
                if (len < 0 || len > MAX_INTEREST * 64) return; // nothing else is big: never allocate much for a stranger
                byte[] body = new byte[len];
                d.readFully(body);
                line.lastHeard = System.currentTimeMillis();
                switch (type) {
                    case 'S':
                        if (len % 64 != 0 || len / 64 > MAX_INTEREST) return;
                        claim(line, body);
                        if (!claimed) { claimed = true; s.setSoTimeout((int) Math.min(Integer.MAX_VALUE, line.pingMs + 150_000)); }
                        break;
                    case 'W': if (!claimed || len % 32 != 0 || len / 32 > MAX_INTEREST) return; watch(line, body); break;
                    case 'A': if (len != 8) return; forget(line, body); break;
                    case 'p': line.send('q'); break;
                    case 'q': break;
                    default: return;
                }
            }
            why = "relay stopping";
        } catch (IOException | RuntimeException e) {
            why = s.isClosed() ? "closed by the relay" : e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            throw e;
        } finally {
            dropLine(line, why);
        }
    }

    /**
     * A letter: the head first (inbox, pass, keep, slot), checked before the rest is read, so only phones holding the
     * pair's pass can make the relay take (and keep) anything. False closes the line.
     */
    private boolean takePost(Line line, java.io.DataInputStream d, int len) throws IOException {
        byte[] head = new byte[POST_HEAD];
        d.readFully(head);
        line.lastHeard = System.currentTimeMillis();
        String inbox = hex(head, 0, 32);
        byte[] check = postCheck(java.util.Arrays.copyOfRange(head, 32, 64));
        boolean ok;
        synchronized (lock) {
            Inbox in = inboxes.get(inbox);
            ok = in != null && java.security.MessageDigest.isEqual(in.postCheck, check);
        }
        int size = len - POST_HEAD;
        if (!ok || inFlight.addAndGet(size) > maxInFlightBytes) {
            if (ok) inFlight.addAndGet(-size);
            line.send('K', new byte[]{0});
            line.drain(2000); // the phone hears "no" before the line closes
            return false;
        }
        byte[] blob;
        try {
            blob = new byte[size];
            d.readFully(blob);
        } catch (IOException | OutOfMemoryError e) {
            inFlight.addAndGet(-size);
            return false;
        }
        try {
            line.lastHeard = System.currentTimeMillis();
            line.send('K', new byte[]{(byte) post(line, inbox, (head[64] & KEEP) != 0, head[65], blob)});
            return true;
        } finally {
            inFlight.addAndGet(-size);
        }
    }

    static byte[] postCheck(byte[] pass) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(POST_LABEL);
            return md.digest(pass);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** {minute, connects this minute, hour, new inboxes this hour} for an address (call under lock). */
    private long[] counts(String addr, long now) {
        long[] c = addressCounts.get(addr);
        if (c == null) {
            if (addressCounts.size() > 10_000) addressCounts.clear();
            c = new long[4];
            addressCounts.put(addr, c);
        }
        if (c[0] != now / 60_000) { c[0] = now / 60_000; c[1] = 0; }
        if (c[2] != now / 3_600_000) { c[2] = now / 3_600_000; c[3] = 0; }
        return c;
    }

    private void claim(Line line, byte[] body) throws IOException {
        java.util.Set<String> now = new java.util.HashSet<>();
        List<Kept> deliver = new ArrayList<>();
        List<Object[]> tell = new ArrayList<>(); // {watcher line, inbox, present}
        long t0 = System.currentTimeMillis();
        StringBuilder note = verbose ? new StringBuilder() : null;
        synchronized (lock) {
            long[] c = counts(line.addr, t0);
            for (int i = 0; i < body.length; i += 64) {
                String inbox = inboxOf(java.util.Arrays.copyOfRange(body, i, i + 32));
                byte[] check = java.util.Arrays.copyOfRange(body, i + 32, i + 64);
                Inbox known = inboxes.get(inbox);
                if (known == null) {
                    if (++c[3] > maxNewInboxesPerHour) { if (note != null) note.append(' ').append(shortInbox(inbox)).append("(too many new, ignored)"); continue; } // a stranger making up inboxes: not this one
                    while (inboxes.size() >= maxInboxes) evictOldestInbox();
                    inboxes.put(inbox, new Inbox(check, t0));
                    inboxesChanged = true;
                } else {
                    if (!java.security.MessageDigest.isEqual(known.postCheck, check)) { inboxes.put(inbox, new Inbox(check, t0)); inboxesChanged = true; }
                    else { if (t0 - known.seen > 3_600_000) inboxesChanged = true; known.seen = t0; }
                }
                now.add(inbox);
            }
            for (String old : line.mine) if (!now.contains(old) && owners.get(old) == line) { owners.remove(old); presence(old, false, tell); }
            line.mine.clear();
            line.mine.addAll(now);
            if (!now.isEmpty()) line.replaced = false;
            for (String inbox : now) {
                Line before = owners.put(inbox, line);
                if (before != null && before != line) { // the same phone, reconnected
                    before.mine.remove(inbox);
                    if (before.mine.isEmpty()) before.replaced = true;
                }
                if (before == null) presence(inbox, true, tell);
                for (Kept k : kept.values()) if (k.inbox.equals(inbox)) deliver.add(k);
                if (note != null) note.append(' ').append(shortInbox(inbox)).append(before != null && before != line ? "(from line " + before.id + ")" : "");
            }
        }
        if (note != null) vlog("line " + line.id + " claims" + (note.length() == 0 ? " nothing" : note) + (deliver.isEmpty() ? "" : "; " + deliver.size() + " kept letter(s) handed over"));
        for (Object[] t : tell) ((Line) t[0]).sendQuietly('P', unhex((String) t[1]), new byte[]{(byte) ((Boolean) t[2] ? 1 : 0)});
        deliver.sort((a, b) -> Long.compare(a.at, b.at));
        for (Kept k : deliver) {
            byte[] blob = blobOf(k);
            if (blob != null) line.send('D', unhex(k.inbox), k.id, new byte[]{(byte) k.slot}, blob);
        }
    }

    private void watch(Line line, byte[] body) throws IOException {
        List<byte[]> answer = new ArrayList<>();
        synchronized (lock) {
            for (String w : line.watching) { java.util.Set<Line> set = watchers.get(w); if (set != null) { set.remove(line); if (set.isEmpty()) watchers.remove(w); } }
            line.watching.clear();
            for (int i = 0; i < body.length; i += 32) {
                String inbox = hex(body, i, 32);
                line.watching.add(inbox);
                watchers.computeIfAbsent(inbox, k -> new java.util.HashSet<>()).add(line);
                answer.add(concat(unhex(inbox), new byte[]{(byte) (owners.containsKey(inbox) ? 1 : 0)}));
            }
        }
        for (byte[] a : answer) line.send('P', a);
    }

    /** Someone came or went: tell whoever watches that inbox (the sends happen outside the lock). */
    private void presence(String inbox, boolean present, List<Object[]> tell) {
        java.util.Set<Line> set = watchers.get(inbox);
        if (set != null) for (Line w : set) tell.add(new Object[]{w, inbox, present});
    }

    /** A message for an inbox: hand it over now if its phone is connected, and keep it if asked. Returns the status. */
    private int post(Line from, String inbox, boolean keep, int slot, byte[] blob) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (now / 60_000 != from.minute) { from.minute = now / 60_000; from.posts = 0; }
            if (++from.posts > maxPostsPerMinute) return 0;
        }
        if (slot < 0 || slot > 9 || (keep && slot == 0)) return 0;
        byte[] id = new byte[8];
        if (keep) random.nextBytes(id);
        int status = 0;
        Line owner;
        Kept k = null;
        synchronized (lock) {
            if (keep) {
                Kept old = kept.get(inbox + "|" + slot);
                long fromAddr = 0;
                for (Kept x : kept.values()) if (x.from.equals(from.addr) && x != old) fromAddr += x.size;
                long total = keptBytes - (old == null ? 0 : old.size);
                if (total + blob.length <= maxStoredBytes && fromAddr + blob.length <= maxStoredPerAddress) {
                    lastKeptAt = Math.max(now, lastKeptAt + 1); // kept letters are handed over in the order they came
                    k = new Kept(inbox, slot, id, lastKeptAt, from.addr, blob);
                    if (old != null) { keptBytes -= old.size; if (old.file != null) old.file.delete(); }
                    kept.put(inbox + "|" + slot, k);
                    keptBytes += k.size;
                    status |= KEPT;
                }
            }
            owner = owners.get(inbox);
        }
        // Hand it over first; writing it to disk (which can take a moment) comes after.
        if (owner != null) {
            try { owner.send('D', unhex(inbox), id, new byte[]{(byte) slot}, blob); status |= NOW; if (slot != 0) owner.expectAnswer(blob.length); }
            catch (IOException e) { closeQuietly(owner.s); }
        }
        vlog("line " + from.id + " posts to " + shortInbox(inbox) + " slot " + slot + ": " + ((status & NOW) != 0 ? "handed to line " + owner.id : "nobody there")
                + (keep ? ((status & KEPT) != 0 ? ", kept" : ", NOT kept (full)") : ""));
        if (k != null && dataDir != null) {
            File f = null;
            try { f = write(k, blob); } catch (IOException e) { /* stays in memory */ }
            if (f != null) synchronized (lock) {
                if (kept.get(inbox + "|" + slot) == k) { k.file = f; k.blob = null; }
                else f.delete(); // already replaced or taken meanwhile
            }
        }
        return status;
    }

    private void forget(Line line, byte[] id) {
        synchronized (lock) {
            for (Iterator<Map.Entry<String, Kept>> it = kept.entrySet().iterator(); it.hasNext(); ) {
                Kept k = it.next().getValue();
                if (java.util.Arrays.equals(k.id, id) && line.mine.contains(k.inbox)) {
                    it.remove();
                    keptBytes -= k.size;
                    if (k.file != null) k.file.delete();
                    return;
                }
            }
        }
    }

    private void dropLine(Line line, String why) {
        List<Object[]> tell = new ArrayList<>();
        int owned = 0;
        synchronized (lock) {
            lines.remove(line);
            for (String inbox : line.mine) if (owners.get(inbox) == line) { owners.remove(inbox); presence(inbox, false, tell); owned++; }
            for (String w : line.watching) { java.util.Set<Line> set = watchers.get(w); if (set != null) { set.remove(line); if (set.isEmpty()) watchers.remove(w); } }
        }
        for (Object[] t : tell) ((Line) t[0]).sendQuietly('P', unhex((String) t[1]), new byte[]{0});
        closeQuietly(line.s);
        vlog("line " + line.id + " dropped: " + why + " (owned " + owned + " of " + line.mine.size() + " inboxes, last heard "
                + (System.currentTimeMillis() - line.lastHeard) / 1000 + " s ago)");
    }

    private File write(Kept k, byte[] blob) throws IOException {
        String name = k.inbox + "-" + k.slot + "-" + hex(k.id, 0, 8);
        File f = new File(dataDir, name + ".msg");
        File tmp = new File(dataDir, name + ".tmp");
        byte[] from = k.from.getBytes(StandardCharsets.US_ASCII);
        byte[] head = new byte[17];
        System.arraycopy(k.id, 0, head, 0, 8);
        for (int i = 0; i < 8; i++) head[8 + i] = (byte) (k.at >>> (56 - 8 * i));
        head[16] = (byte) Math.min(255, from.length);
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) {
            o.write(head);
            o.write(from, 0, head[16] & 0xff);
            o.write(blob);
            o.getFD().sync();
        }
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return f;
    }

    private byte[] blobOf(Kept k) {
        if (k.blob != null) return k.blob;
        try {
            byte[] all = java.nio.file.Files.readAllBytes(k.file.toPath());
            int skip = 17 + (all[16] & 0xff);
            return java.util.Arrays.copyOfRange(all, skip, all.length);
        } catch (IOException | RuntimeException e) { return null; }
    }

    private Thread pinger;

    /** Pings every line on time (so a sleeping phone's connection stays open), drops silent ones and old messages. */
    private synchronized void ensurePinger() {
        if (pinger != null) return;
        pinger = new Thread(() -> {
            long lastPurge = 0;
            while (!closed) {
                try { Thread.sleep(pingCheckMs); } catch (InterruptedException e) { return; }
                long now = System.currentTimeMillis();
                List<Line> all;
                synchronized (lock) { all = new ArrayList<>(lines); }
                for (Line l : all) {
                    if (now - l.lastHeard > l.pingMs + 120_000) { vlog("line " + l.id + ": silent " + (now - l.lastHeard) / 1000 + " s, closing"); closeQuietly(l.s); continue; }
                    long w = l.awaitingSince;
                    if (w > 0) {
                        if (l.lastHeard >= w) { synchronized (l) { if (l.awaitingSince == w) { l.awaitingSince = 0; l.answerBy = 0; } } }
                        else if (now > l.answerBy) {
                            // Gone: close it, so the partner's phone hears "not on the relay" and its letters are just
                            // kept (they're handed over when this phone connects again) instead of "handed over".
                            vlog("line " + l.id + ": no answer " + (now - w) / 1000 + " s after a letter, closing");
                            closeQuietly(l.s);
                            continue;
                        }
                    }
                    if (now - l.lastPing >= l.pingMs) { l.lastPing = now; l.sendQuietly('p'); }
                }
                saveInboxes();
                if (now - lastPurge > 3_600_000) {
                    lastPurge = now;
                    synchronized (lock) {
                        for (Iterator<Kept> it = kept.values().iterator(); it.hasNext(); ) {
                            Kept k = it.next();
                            if (now - k.at > keepMs) { it.remove(); keptBytes -= k.size; if (k.file != null) k.file.delete(); }
                        }
                    }
                }
            }
        }, "relay-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    /** How soon a phone must say something after a letter was handed to it (2.9.9). */
    public long answerWithinMs = 45_000;

    /** How often the pinger looks (tests make it quicker). */
    public long pingCheckMs = 15_000;
    /** How long a "minute" of a line's ping interval is (tests make it shorter). */
    public long pingMinuteMs = 60_000;

    static String inboxOf(byte[] claim) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update("PUPIN1".getBytes(StandardCharsets.US_ASCII));
            byte[] h = md.digest(claim);
            return hex(h, 0, h.length);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static byte[] unhex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // ================================================================= the relay key and private mode (2.7)
    //
    // Every relay has a key (16 characters, in relay-key.txt next to it, or shown by PupRelay.exe). Phones that know it
    // prove it at the start of each connection; the key itself never crosses the network:
    //   phone → relay: "PUPKEY01"
    //   relay → phone: 'C' | challenge(16)        or 'X' NO_WRONG_KEY (too many wrong tries from there this hour)
    //   phone → relay: HMAC(key, "PUPKEY1" | challenge), first 16 bytes
    //   relay → phone: 'K' (then the usual protocol follows on the same connection)   or 'X' NO_WRONG_KEY
    // A private relay serves only phones that proved the key (others get 'X' NO_PRIVATE); an open one serves everyone,
    // as before 2.7. Phones learn the key from the owner's phone (remote control hands it over, sealed), from their
    // partners (inside the encrypted sync) and from invites, so turning private on needs no typing on most phones.
    // The plain page, invite links, app updates and remote control stay open (see handle()).

    public static final byte[] KEY_MAGIC = "PUPKEY01".getBytes(StandardCharsets.US_ASCII);
    static final byte[] RELAY_KEY_LABEL = "PUPRELAYKEY1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] KEY_PROOF_LABEL = "PUPKEY1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] KEY_WRAP_LABEL = "PUPKEYWRAP1".getBytes(StandardCharsets.US_ASCII);
    // Per address (or IPv6 /64), per hour. 2.9.7: was 20, which a phone with an old key (it tries again every few
    // minutes) could reach and so lock out every phone sharing its internet address. 200 still makes guessing an 80-bit
    // key hopeless (~10^17 years per address).
    public int maxWrongKeysPerAddress = 200;
    private volatile byte[] relayKey;       // null: no key (then nobody can prove one, and private mode can't be on)
    private volatile String relayKeyCode;   // the code it's made from, handed to the owner's phone sealed
    /** Only phones that proved the key may use the relay. */
    public volatile boolean privateOnly;
    private volatile File keyFile;          // where the code and the private setting are kept (null: not kept)
    private final Map<String, Integer> wrongKeysFrom = new HashMap<>(); // guarded by lock, cleared hourly with adminHour
    private final java.util.Set<Socket> plainSockets = new java.util.HashSet<>(), keyedSockets = new java.util.HashSet<>(); // open connections without / with the key, guarded by lock
    private final Map<String, Long> keyedSeen = new HashMap<>(), plainSeen = new HashMap<>(); // addr → last seen, guarded by lock

    /** The key both sides make from a (normalized) relay key code. */
    public static byte[] relayKeyOf(String normalizedCode) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(RELAY_KEY_LABEL);
            return md.digest(normalizedCode.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Sets the relay's key ("ABCD-EFGH-…"; dashes and case don't matter). */
    public PupRelay relayKeyCode(String code) {
        String c = normalizeAdminCode(code);
        if (c == null) throw new IllegalArgumentException("not a relay key");
        relayKeyCode = c;
        relayKey = relayKeyOf(c);
        return this;
    }

    /** The key as people see it ("ABCD-EFGH-JKLM-NPQR"), or "" without one. */
    public String relayKeyCode() {
        String c = relayKeyCode;
        return c == null ? "" : c.substring(0, 4) + "-" + c.substring(4, 8) + "-" + c.substring(8, 12) + "-" + c.substring(12);
    }

    /**
     * Reads the relay key and the private setting from this file, or makes a new key (open) there; keeps changes to the
     * setting there too.
     */
    public PupRelay keyFile(File f) throws IOException {
        String code = null;
        boolean priv = false;
        if (f.isFile()) {
            for (String l : java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.US_ASCII)) {
                String t = l.trim();
                if (code == null && normalizeAdminCode(t) != null) code = t;
                else if (t.toLowerCase(java.util.Locale.ROOT).startsWith("private:")) priv = t.toLowerCase(java.util.Locale.ROOT).contains("yes");
            }
        }
        boolean fresh = code == null;
        if (fresh) code = newAdminCode(new SecureRandom());
        relayKeyCode(code);
        privateOnly = priv;
        keyFile = f;
        if (fresh) saveKeyFile();
        return this;
    }

    private synchronized void saveKeyFile() throws IOException {
        File f = keyFile;
        if (f == null) return;
        String text = relayKeyCode() + "\r\nprivate: " + (privateOnly ? "yes" : "no") + "\r\n\r\n"
                + "The key of this Pup Tracker relay. Phones that know it can use the relay even when it's private (only phones\r\n"
                + "with the key). Phones learn it by themselves from the relay owner's phone and from their partners; to add it\r\n"
                + "by hand, type the relay address as  address#KEY  (for example 203.0.113.7:48400#ABCD-EFGH-JKLM-NPQR).\r\n"
                + "\"private: yes\" lets only phones with the key in. Change it from the app (Run this relay yourself?) or here,\r\n"
                + "then restart the relay. Delete this file and restart the relay for a new key (phones then need the new one).\r\n";
        java.io.File tmp = new File(f.getPath() + ".tmp");
        java.nio.file.Files.write(tmp.toPath(), text.getBytes(StandardCharsets.US_ASCII));
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** Turns private mode on or off (kept in the key file). False when there's no key to be private with. */
    public boolean setPrivate(boolean on) {
        if (on && relayKey == null) return false;
        privateOnly = on;
        if (on) { // phones already connected without the key go too (those with it come straight back, proving it)
            List<Socket> drop;
            synchronized (lock) { drop = new ArrayList<>(plainSockets); }
            for (Socket x : drop) closeQuietly(x);
        }
        try { saveKeyFile(); } catch (IOException e) { log("Couldn't save the private setting: " + e.getMessage()); }
        log(on ? "Private: only phones with the relay key may use it now." : "Open: any Pup Tracker phone may use it now.");
        return true;
    }

    /** The "PUPKEY01" step: true when the phone proved the key (and was told 'K'). */
    private boolean proveKey(Socket s, InputStream in, String addr) throws IOException {
        byte[] rest = new byte[KEY_MAGIC.length - 4];
        new java.io.DataInputStream(in).readFully(rest);
        for (int i = 4; i < KEY_MAGIC.length; i++) if (rest[i - 4] != KEY_MAGIC[i]) return false;
        OutputStream out = s.getOutputStream();
        byte[] key = relayKey;
        boolean locked;
        synchronized (lock) {
            long hour = System.currentTimeMillis() / 3_600_000;
            if (hour != adminHour) { adminHour = hour; adminFails = 0; adminFailsFrom.clear(); wrongKeysFrom.clear(); }
            locked = wrongKeysFrom.getOrDefault(addr, 0) >= maxWrongKeysPerAddress;
        }
        if (key == null || locked) { out.write(new byte[]{NO, NO_WRONG_KEY}); out.flush(); return false; }
        byte[] challenge = new byte[16];
        random.nextBytes(challenge);
        out.write(concat(new byte[]{'C'}, challenge));
        out.flush();
        byte[] proof = new byte[16];
        new java.io.DataInputStream(in).readFully(proof);
        if (!java.security.MessageDigest.isEqual(proof, java.util.Arrays.copyOf(hmac(key, KEY_PROOF_LABEL, challenge), 16))) {
            synchronized (lock) { wrongKeysFrom.merge(addr, 1, Integer::sum); }
            vlog("wrong relay key from " + masked(addr));
            out.write(new byte[]{NO, NO_WRONG_KEY});
            out.flush();
            return false;
        }
        out.write('K');
        out.flush();
        return true;
    }

    /** Who used the relay with and without the key (by network, last day), so the owner knows when private is safe. */
    private void noteUse(String addr, boolean keyed) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            Map<String, Long> m = keyed ? keyedSeen : plainSeen;
            if (m.size() > 5000) m.clear();
            m.put(addr, now);
        }
    }

    /** Open connections right now: {with the key, without it} (for PupRelay.exe's window). */
    public int[] keyedAndPlainNow() { synchronized (lock) { return new int[]{keyedSockets.size(), plainSockets.size()}; } }

    private int seenSince(Map<String, Long> m, long since) { // call under lock
        m.values().removeIf(t -> t < since);
        return m.size();
    }

    // ================================================================= remote control by the relay's owner (2.6.1)
    //
    // Whoever runs the relay can check on it and restart it from their phone. They type the relay's remote-control
    // code (16 characters, kept in admin-code.txt next to the relay) into the app once. The code never crosses the
    // network: the relay sends a fresh random challenge and the phone answers with an HMAC of it, made with a key from
    // the code; the relay signs its answer the same way, so the phone knows it's the real relay. Wrong answers are
    // counted: after a few, the relay stops taking remote control for the rest of the hour.
    //
    // phone → relay: "PUPADMN1"
    // relay → phone: 'H' version(1) | challenge(32)    or 'X' reason (ADMIN_OFF, ADMIN_LOCKED)
    // phone → relay: command(1) | HMAC(key, "PUPADMIN1" | challenge | command)      's' status, 'r' restart
    // relay → phone: 'O' | length(2) | JSON | HMAC(key, "PUPADMOK1" | challenge | command | JSON)
    //                or 'X' reason (ADMIN_WRONG, ADMIN_CANT, ADMIN_UNKNOWN)

    public static final String VERSION = "2.9.11";
    public static final byte[] ADMIN_MAGIC = "PUPADMN1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_KEY_LABEL = "PUPADMINKEY1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_ASK_LABEL = "PUPADMIN1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_OK_LABEL = "PUPADMOK1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_NAMES_LABEL = "PUPADMNAMES1".getBytes(StandardCharsets.US_ASCII);
    static final int MAX_NAMES_BYTES = 8192, MAX_NAMES = 64, MAX_NAME_CHARS = 40;

    // ----------------------------------------------------------------- who's connected (2.9.10)
    //
    // The relay itself never knows who anyone is: phones only show random inbox ids. The owner's phone (the one with the
    // remote-control code) knows which inboxes are its own and its partners', and tells the relay their names, so the
    // relay window can list who's connected. Phones not paired with the owner stay nameless. Kept in names.txt in the
    // data folder (inbox id and name, nothing else), so the list has names again right after a restart.

    private final Map<String, String> names = new HashMap<>(); // inbox (hex) → name, guarded by lock

    /** "inbox<TAB>name" lines from the owner's phone: replaces the names known so far. */
    void takeNames(String text) {
        Map<String, String> got = parseNames(text);
        synchronized (lock) {
            if (got.equals(names)) return;
            names.clear();
            names.putAll(got);
        }
        saveNames();
    }

    public static String cleanName(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < MAX_NAME_CHARS; i++) {
            char c = s.charAt(i);
            if (!Character.isISOControl(c) && c != '<' && c != '>' && c != '&') b.append(c);
        }
        return b.toString().trim();
    }

    private void loadNames() {
        File f = dataDir == null ? null : new File(dataDir, "names.txt");
        if (f == null || !f.isFile() || f.length() > 2 * MAX_NAMES_BYTES) return;
        try {
            Map<String, String> got = parseNames(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            synchronized (lock) { names.clear(); names.putAll(got); }
        } catch (IOException ignored) { }
    }

    public static Map<String, String> parseNames(String text) {
        Map<String, String> got = new HashMap<>();
        for (String row : text.split("\n")) {
            int tab = row.indexOf('\t');
            if (tab != 64 || got.size() >= MAX_NAMES) continue;
            String inbox = row.substring(0, 64), name = cleanName(row.substring(65));
            if (inbox.matches("^[0-9a-f]{64}$") && !name.isEmpty()) got.put(inbox, name);
        }
        return got;
    }

    private void saveNames() {
        if (dataDir == null) return;
        StringBuilder sb = new StringBuilder();
        synchronized (lock) { for (Map.Entry<String, String> e : names.entrySet()) sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n'); }
        try {
            File f = new File(dataDir, "names.txt"), tmp = new File(dataDir, "names.tmp");
            java.nio.file.Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { log("Couldn't save names.txt: " + e.getMessage()); }
    }

    /** One phone connection, for the relay window. */
    public static final class Connection {
        public String name;      // the names its phone goes by here (from the owner's phone), or "" when not known
        public long since;       // when it connected
        public String from;      // its address, cut short
        public int pingMinutes;
        public boolean leftOver; // its phone connected again on another line; this one closes by itself
        public boolean waiting;  // was handed a letter and hasn't answered yet
    }

    /** The phones on the relay now, longest connected first. */
    public List<Connection> connections() {
        List<Connection> out = new ArrayList<>();
        synchronized (lock) {
            for (Line l : lines) {
                Connection c = new Connection();
                java.util.TreeSet<String> who = new java.util.TreeSet<>();
                for (String inbox : l.mine) { String n = names.get(inbox); if (n != null) who.add(n); }
                c.name = String.join(", ", who);
                c.since = l.openedAt;
                c.from = masked(l.addr);
                c.pingMinutes = (int) Math.max(1, l.pingMs / Math.max(1, pingMinuteMs));
                c.leftOver = l.replaced;
                c.waiting = l.awaitingSince > 0 && l.lastHeard < l.awaitingSince;
                out.add(c);
            }
        }
        out.sort((a, b) -> Long.compare(a.since, b.since));
        return out;
    }

    /** Phone lines, not counting ones left over from an earlier connection of the same phone. */
    public int phoneLines() {
        int n = 0;
        synchronized (lock) { for (Line l : lines) if (!l.replaced) n++; }
        return n;
    }

    /** How many names the owner's phone has given. */
    public int namesKnown() { synchronized (lock) { return names.size(); } }
    public static final String ADMIN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    public static final int ADMIN_CODE_LENGTH = 16; // 80 bits
    public static final byte ADMIN_OFF = 1, ADMIN_LOCKED = 2, ADMIN_WRONG = 3, ADMIN_CANT = 4, ADMIN_UNKNOWN = 5;
    // All addresses together (2.9.7: was 20, which let strangers lock the owner out for the hour from 4 addresses). The
    // 80-bit code makes guessing hopeless anyway; this only keeps the memory and the log in bounds.
    public int maxAdminFailsPerHour = 10_000;
    public int maxAdminFailsPerAddress = 5;        // per address (or IPv6 /64), per hour
    private volatile byte[] adminKey;              // null: remote control is off
    /** What "restart" does; null when this relay can't restart itself (then the app says to do it on the computer). */
    public volatile Runnable restartAction;
    private final long startedAt = System.currentTimeMillis();
    private long adminHour;                                        // guarded by lock
    private int adminFails;                                        // guarded by lock
    private final Map<String, Integer> adminFailsFrom = new HashMap<>(); // guarded by lock

    /** Turns on remote control with this code ("ABCD-EFGH-…", dashes and case don't matter). */
    public PupRelay adminCode(String code) {
        String c = normalizeAdminCode(code);
        if (c == null) throw new IllegalArgumentException("not a remote-control code");
        adminKey = adminKey(c);
        return this;
    }

    public static String normalizeAdminCode(String input) {
        if (input == null) return null;
        StringBuilder sb = new StringBuilder();
        for (char ch : input.trim().toUpperCase(java.util.Locale.ROOT).toCharArray()) {
            if (ch == '-' || ch == ' ') continue;
            if (ADMIN_ALPHABET.indexOf(ch) < 0) return null;
            sb.append(ch);
        }
        return sb.length() == ADMIN_CODE_LENGTH ? sb.toString() : null;
    }

    public static String newAdminCode(SecureRandom random) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ADMIN_CODE_LENGTH; i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(ADMIN_ALPHABET.charAt(random.nextInt(ADMIN_ALPHABET.length())));
        }
        return sb.toString();
    }

    /** The key both sides make from a (normalized) code. */
    public static byte[] adminKey(String normalizedCode) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(ADMIN_KEY_LABEL);
            return md.digest(normalizedCode.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static byte[] hmac(byte[] key, byte[]... parts) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** Reads the remote-control code from this file, or makes a new one and writes it there. */
    public static String adminCodeFile(File f) throws IOException {
        if (f.isFile()) {
            for (String l : java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.US_ASCII)) {
                if (normalizeAdminCode(l) != null) return l.trim();
            }
        }
        String code = newAdminCode(new SecureRandom());
        String text = code + "\r\n\r\nThe remote-control code of this Pup Tracker relay. To check on the relay or restart it from your\r\n"
                + "phone: Pup Tracker > Settings > Stay in sync when apart > Set up or test a relay computer > Run this relay.\r\n"
                + "Keep it to yourself. Delete this file and restart the relay to get a new code (the old one stops working).\r\n";
        java.nio.file.Files.write(f.toPath(), text.getBytes(StandardCharsets.US_ASCII));
        return code;
    }

    private void handleAdmin(Socket s, InputStream in) throws IOException {
        byte[] rest = new byte[ADMIN_MAGIC.length - 4];
        new java.io.DataInputStream(in).readFully(rest);
        for (int i = 4; i < ADMIN_MAGIC.length; i++) if (rest[i - 4] != ADMIN_MAGIC[i]) return;
        String addr = addrKey(s.getInetAddress());
        OutputStream out = s.getOutputStream();
        byte[] key = adminKey;
        if (key == null) { out.write(new byte[]{NO, ADMIN_OFF}); out.flush(); return; }
        synchronized (lock) {
            long hour = System.currentTimeMillis() / 3_600_000;
            if (hour != adminHour) { adminHour = hour; adminFails = 0; adminFailsFrom.clear(); wrongKeysFrom.clear(); }
            if (adminFails >= maxAdminFailsPerHour || adminFailsFrom.getOrDefault(addr, 0) >= maxAdminFailsPerAddress) {
                out.write(new byte[]{NO, ADMIN_LOCKED}); out.flush(); return;
            }
        }
        byte[] challenge = new byte[32];
        random.nextBytes(challenge);
        out.write(concat(new byte[]{'H', 1}, challenge));
        out.flush();
        byte[] ask = new byte[33];
        new java.io.DataInputStream(in).readFully(ask);
        byte[] command = {ask[0]};
        if (!java.security.MessageDigest.isEqual(java.util.Arrays.copyOfRange(ask, 1, 33), hmac(key, ADMIN_ASK_LABEL, challenge, command))) {
            synchronized (lock) { adminFails++; adminFailsFrom.merge(addr, 1, Integer::sum); }
            log("remote control: wrong code from " + masked(addr));
            out.write(new byte[]{NO, ADMIN_WRONG}); out.flush();
            return;
        }
        String json;
        Runnable restart = null;
        if (command[0] == 's') json = statusJson(key, challenge);
        else if (command[0] == 'p' || command[0] == 'o') { // 2.7: private on / open
            if (!setPrivate(command[0] == 'p')) { out.write(new byte[]{NO, ADMIN_CANT}); out.flush(); return; }
            json = statusJson(key, challenge);
        } else if (command[0] == 'n') { // 2.9.10: names for the window's list, from the owner's phone
            byte[] head = new byte[2];
            new java.io.DataInputStream(in).readFully(head);
            int len = (head[0] & 0xff) << 8 | (head[1] & 0xff);
            if (len > MAX_NAMES_BYTES) return;
            byte[] payload = new byte[len], mac = new byte[32];
            new java.io.DataInputStream(in).readFully(payload);
            new java.io.DataInputStream(in).readFully(mac);
            if (!java.security.MessageDigest.isEqual(mac, hmac(key, ADMIN_NAMES_LABEL, challenge, payload))) { out.write(new byte[]{NO, ADMIN_WRONG}); out.flush(); return; }
            takeNames(new String(payload, StandardCharsets.UTF_8));
            json = statusJson(key, challenge);
        } else if (command[0] == 'r') {
            restart = restartAction;
            if (restart == null) { out.write(new byte[]{NO, ADMIN_CANT}); out.flush(); return; }
            json = "{\"restarting\":true}";
        } else { out.write(new byte[]{NO, ADMIN_UNKNOWN}); out.flush(); return; }
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        out.write(new byte[]{'O', (byte) (body.length >>> 8), (byte) body.length});
        out.write(body);
        out.write(hmac(key, ADMIN_OK_LABEL, challenge, command, body));
        out.flush();
        if (command[0] == 'n') vlog("remote control: names from " + masked(addr)); // comes by itself now and then: not worth a log line
        else log("remote control: " + (restart != null ? "restart" : command[0] == 'p' ? "private" : command[0] == 'o' ? "open" : "status") + " asked from " + masked(addr));
        if (restart != null) {
            final Runnable r = restart;
            Thread t = new Thread(() -> { try { Thread.sleep(500); } catch (InterruptedException ignored) { } r.run(); }, "relay-restart");
            t.start();
        }
    }

    /** What the owner's phone shows: version, how long it's been running, phones on it, letters waiting. */
    String statusJson(byte[] adminKey, byte[] challenge) {
        int lineCount, kept, inboxCount, keyedPlaces, plainPlaces, keyedNow, plainNow; long keptB;
        long day = System.currentTimeMillis() - 24 * 3_600_000L;
        synchronized (lock) {
            lineCount = lines.size(); kept = this.kept.size(); keptB = keptBytes; inboxCount = inboxes.size();
            keyedPlaces = seenSince(keyedSeen, day); plainPlaces = seenSince(plainSeen, day);
            keyedNow = keyedSockets.size(); plainNow = plainSockets.size();
        }
        // The relay key, sealed for the owner's phone: XOR with an HMAC of this answer's challenge (2.7).
        String sealedKey = "";
        String code = relayKeyCode;
        if (code != null && adminKey != null) {
            byte[] c = code.getBytes(StandardCharsets.US_ASCII), pad = hmac(adminKey, KEY_WRAP_LABEL, challenge);
            for (int i = 0; i < c.length; i++) c[i] ^= pad[i];
            sealedKey = hex(c, 0, c.length);
        }
        String update = "";
        File dir = updatesDir;
        if (dir != null) {
            try {
                String j = new String(java.nio.file.Files.readAllBytes(new File(dir, "latest.json").toPath()), StandardCharsets.UTF_8);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"versionName\"\\s*:\\s*\"([0-9A-Za-z._-]{1,40})\"").matcher(j);
                if (m.find()) update = m.group(1);
            } catch (IOException | RuntimeException ignored) { }
        }
        return "{\"version\":\"" + VERSION + "\",\"upMs\":" + (System.currentTimeMillis() - startedAt) + ",\"lines\":" + lineCount
                + ",\"connections\":" + open.get() + ",\"joins\":" + matches.get() + ",\"kept\":" + kept + ",\"keptBytes\":" + keptB
                + ",\"inboxes\":" + inboxCount + ",\"canRestart\":" + (restartAction != null) + ",\"update\":\"" + update + "\""
                + ",\"private\":" + privateOnly + ",\"keyedPlaces\":" + keyedPlaces + ",\"plainPlaces\":" + plainPlaces + ",\"keyedNow\":" + keyedNow + ",\"plainNow\":" + plainNow + ",\"web\":" + webConnections.get()
                + ",\"key\":\"" + sealedKey + "\"}";
    }

    /**
     * /open (2.5.3): makes an invite tappable in any messenger. Messengers only turn web addresses into links, so the
     * invite goes out as {@code http://relay/open#app-link}: the part after # never leaves the phone (browsers don't
     * send it), and this page just hands it to the app. It only follows a custom-scheme "…://join?…" link made of plain
     * characters (never a web, intent or script address), and says nothing about which app it's for.
     */
    public static final String OPEN_SCRIPT = "var h=location.hash.slice(1),b=document.getElementById(\"b\");"
            + "if(/^[a-z][a-z0-9.+-]{1,30}:\\/\\/join\\?[A-Za-z0-9._~=&%-]{1,4000}$/.test(h)"
            + "&&!/^(intent|javascript|data|file|content|https?|ftp|blob|about|chrome|market|vbscript):/i.test(h))"
            + "{b.href=h;b.hidden=false;b.style.display=\"inline-block\";document.getElementById(\"m\").textContent=\"Tap the button to open the app.\";location.href=h;}";
    static final String OPEN_PAGE = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">"
            + "<meta name=\"robots\" content=\"noindex\"><title>Open</title></head>"
            + "<body style=\"font-family:sans-serif;padding:2em;text-align:center\"><p id=\"m\">Open this link on the phone that has the app.</p>"
            + "<p><a id=\"b\" hidden style=\"font-size:1.3em;padding:.8em 1.6em;background:#7b3f8f;color:#fff;"
            + "border-radius:.6em;text-decoration:none\">Open the app</a></p><script>" + OPEN_SCRIPT + "</script></body></html>";
    static final String OPEN_SCRIPT_HASH;
    static {
        try {
            OPEN_SCRIPT_HASH = "sha256-" + java.util.Base64.getEncoder().encodeToString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(OPEN_SCRIPT.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void webPage(Socket s, InputStream in, boolean body, int layer) throws IOException {
        byte[] buf = new byte[2048];
        int got = 0;
        try { while (got < buf.length) { int n = in.read(buf, got, buf.length - got); if (n < 0) break; got += n; if (new String(buf, 0, got, StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) break; } }
        catch (SocketTimeoutException ignored) { }
        String request = new String(buf, 0, got, StandardCharsets.ISO_8859_1).trim();
        String path = request.isEmpty() ? "/" : request.split("[ \r\n]", 2)[0];
        if (body && layer != IN_WEBSOCKET && WsSocket.PATH.equals(path)) {
            WsSocket ws = WsSocket.accept(s, in, request);
            if (ws != null) {
                webConnections.incrementAndGet();
                vlog("secure web connection from " + masked(addrKey(s.getInetAddress())));
                inner(ws, IN_WEBSOCKET);
                return;
            }
        }
        // Deliberately plain: someone scanning the internet learns nothing about what this is or who uses it.
        if (path.startsWith(UPDATE_PREFIX)) {
            if (path.equals(UPDATE_PREFIX + "latest.json")) appSeen(header(request, "X-Pup-App"));
            updateFile(s, path.substring(UPDATE_PREFIX.length()), body);
            return;
        }
        boolean open = path.equals("/open") || path.startsWith("/open?");
        String html = open ? OPEN_PAGE
                : "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Relay</title></head>"
                + "<body style=\"font-family:sans-serif;padding:2em\"><p>Relay is running.</p></body></html>";
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'none'; style-src 'unsafe-inline'"
                + (open ? "; script-src '" + OPEN_SCRIPT_HASH + "'" : "")
                + "\r\nReferrer-Policy: no-referrer\r\nX-Robots-Tag: noindex\r\nConnection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        if (body) out.write(b);
        out.flush();
    }

    /** Sends one file from the updates folder, or 404 (also for any name that isn't an update file's). */
    private void updateFile(Socket s, String name, boolean body) throws IOException {
        File dir = updatesDir;
        File f = dir == null || !UPDATE_FILE.matcher(name).matches() ? null : new File(dir, name);
        OutputStream out = s.getOutputStream();
        if (f == null || !f.isFile() || f.length() > MAX_UPDATE_BYTES) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }
        boolean apk = name.endsWith(".apk");
        try (InputStream file = new java.io.FileInputStream(f)) {
            long len = f.length();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + (apk ? "application/vnd.android.package-archive" : "application/json")
                    + "\r\nContent-Length: " + len + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff"
                    + "\r\nX-Robots-Tag: noindex\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            if (body) {
                s.setSoTimeout(60_000);
                byte[] buf = new byte[64 * 1024];
                long left = len;
                while (left > 0) { int n = file.read(buf, 0, (int) Math.min(buf.length, left)); if (n < 0) break; out.write(buf, 0, n); left -= n; }
                if (apk) log("update " + name + " sent");
            }
            out.flush();
        }
    }

    /**
     * The relay's log file (2.6.1, --log): appended to, and when it passes 5 MB it becomes name.1 (the one before is
     * deleted), so a relay that runs for months doesn't fill the disk.
     */
    public static final class LogFile extends OutputStream {
        private final File f;
        private final long max;
        private final OutputStream fallback;
        private OutputStream o;
        private long size;
        public LogFile(File f, long max) { this(f, max, null); }
        /** fallback: where to write when the file can't be (say, another program holds it), instead of losing it. */
        public LogFile(File f, long max, OutputStream fallback) { this.f = f; this.max = max; this.fallback = fallback; }
        private void openIfNeeded() throws IOException {
            if (o != null) return;
            size = f.length();
            o = new java.io.FileOutputStream(f, true);
        }
        @Override public synchronized void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            try {
                openIfNeeded();
                o.write(b, off, len);
            } catch (IOException e) {
                if (o != null) { try { o.close(); } catch (IOException ignored) { } o = null; }
                if (fallback == null) throw e;
                fallback.write(b, off, len);
                fallback.flush();
                return;
            }
            size += len;
            if (size > max) {
                o.close();
                o = null;
                File old = new File(f.getPath() + ".1");
                if (old.exists() && !old.delete()) return;
                if (!f.renameTo(old)) size = 0; // couldn't: carry on in the same file
            }
        }
        @Override public synchronized void flush() throws IOException { if (o != null) o.flush(); else if (fallback != null) fallback.flush(); }
    }

    void log(String m) {
        if (!quiet) System.out.println(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "  " + m);
    }

    /**
     * Details of always-on lines (opened, claims, letters, dropped and why), for finding connection problems (2.5.15).
     * Off unless started with --verbose. Inboxes are shown by their first 8 hex digits only.
     */
    public volatile boolean verbose;
    private void vlog(String m) { if (verbose) log(m); }
    private static String shortInbox(String inbox) { return inbox.length() > 8 ? inbox.substring(0, 8) : inbox; }

    /**
     * Who a connection's limits count against (2.6.1): an IPv4 address, or for IPv6 the first half (the /64 network).
     * One home or phone gets a whole /64, so counting single IPv6 addresses let one person slip past every limit.
     */
    public static String addrKey(InetAddress a) {
        if (!(a instanceof java.net.Inet6Address)) return a.getHostAddress();
        byte[] b = a.getAddress();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i += 2) sb.append(Integer.toHexString(((b[i] & 0xff) << 8) | (b[i + 1] & 0xff))).append(':');
        return sb.append(":/64").toString();
    }

    /** An address for the log, cut short (2.6.1): enough to tell networks apart, not to point at someone's home. */
    public static String masked(String key) {
        if (key.indexOf(':') >= 0) { String[] g = key.split(":"); return g.length >= 3 ? g[0] + ":" + g[1] + ":" + g[2] + ":…" : "IPv6"; }
        String[] o = key.split("\\.");
        return o.length == 4 ? o[0] + "." + o[1] + ".x.x" : "?";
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

    // ------------------------------------------------------------------ relay updates (2.13, relay 2.9.0)
    //
    // Releases are on GitHub, in the owner's repository. relay-latest.txt there says which relay is newest and where its
    // jar is; relay-latest.txt.sig is an Ed25519 signature over that file with the owner's update key, whose public half
    // is UPDATE_KEY. Nothing unsigned is ever installed, nor anything older than what runs. PupRelay.exe installs
    // updates by itself (setup.RelayApp, setup.Launcher); a relay run as "java PupRelay.java" only says one is out.
    //
    //   pup-relay-update 1
    //   version=2.9.1
    //   jar=https://github.com/SynthNest/PupTracker/releases/download/v2.13.1/PupRelay-2.9.1.jar
    //   size=123456
    //   sha256=<64 hex>
    //   zip=https://github.com/SynthNest/PupTracker/releases/download/v2.13.1/PupRelay-2.9.1-windows.zip
    //   minLauncher=1        (older PupRelay.exe starters need the new zip instead)
    //   app=55               (the newest app versionCode then)
    //   notes=What's new

    public static final String UPDATE_KEY = "MCowBQYDK2VwAyEAgqMsP/am/BgiBXwAaBnU2vEMZ5B2y5yN4W8RlvZQeS8=";
    public static final String RELEASES = "https://github.com/SynthNest/PupTracker/releases/";
    static final String UPDATE_MAGIC = "pup-relay-update 1";
    public static final long MAX_RELAY_JAR = 20L << 20;
    static final java.util.regex.Pattern RELEASE_FILE = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,80}/[A-Za-z0-9._-]{1,80}$");

    /** Where releases are: GitHub, or (tests only) a plain address on this computer given as -Dpuprelay.updateBase. */
    public static String updateBase() {
        String b = System.getProperty("puprelay.updateBase", "");
        if (testBase(b)) return b.endsWith("/") ? b : b + "/";
        return RELEASES + "latest/download/";
    }

    static boolean testBase(String b) { return b.startsWith("http://127.0.0.1:") || b.startsWith("http://localhost:"); }

    /** Where a release file may come from: GitHub's release downloads of the owner's repository (or the test base). */
    static boolean releaseUrl(String url, String base) {
        if (url == null) return false;
        if (testBase(base)) {
            int slash = base.indexOf('/', "http://".length());
            String origin = slash < 0 ? base : base.substring(0, slash + 1);
            return url.startsWith(origin) && url.length() < 300 && url.matches("^[A-Za-z0-9/:._-]+$");
        }
        String prefix = RELEASES + "download/";
        return url.startsWith(prefix) && RELEASE_FILE.matcher(url.substring(prefix.length())).matches();
    }

    /** -1, 0 or 1: "2.10.0" is newer than "2.9.3". */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length ? Long.parseLong(x[i]) : 0, q = i < y.length ? Long.parseLong(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    /** What relay-latest.txt says, once its signature has checked out. */
    public static final class Update {
        public String version, jar, sha256, zip = "", notes = "";
        public long size, app;
        public int minLauncher = 1;
        public byte[] manifest, signature;

        /** The update a signed manifest describes, or null if the signature or anything in it is wrong. */
        public static Update parse(byte[] manifest, byte[] sigText, String publicKey, String base) {
            if (manifest == null || sigText == null || manifest.length > 16384 || sigText.length > 1024) return null;
            try {
                byte[] sig = java.util.Base64.getDecoder().decode(new String(sigText, StandardCharsets.US_ASCII).trim());
                java.security.PublicKey k = java.security.KeyFactory.getInstance("Ed25519")
                        .generatePublic(new java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(publicKey)));
                Signature v = Signature.getInstance("Ed25519");
                v.initVerify(k);
                v.update(manifest);
                if (!v.verify(sig)) return null;
                String[] lines = new String(manifest, StandardCharsets.UTF_8).split("\r?\n");
                if (lines.length == 0 || !UPDATE_MAGIC.equals(lines[0].trim())) return null;
                Update u = new Update();
                for (int i = 1; i < lines.length; i++) {
                    int eq = lines[i].indexOf('=');
                    if (eq <= 0) continue;
                    String key = lines[i].substring(0, eq).trim(), val = lines[i].substring(eq + 1).trim();
                    switch (key) {
                        case "version": u.version = val; break;
                        case "jar": u.jar = val; break;
                        case "size": u.size = Long.parseLong(val); break;
                        case "sha256": u.sha256 = val.toLowerCase(Locale.ROOT); break;
                        case "zip": u.zip = val; break;
                        case "minLauncher": u.minLauncher = Integer.parseInt(val); break;
                        case "app": u.app = Long.parseLong(val); break;
                        case "notes": u.notes = val.length() > 500 ? val.substring(0, 500) : val; break;
                        default: break;
                    }
                }
                if (u.version == null || !u.version.matches("^[0-9]{1,4}(\\.[0-9]{1,4}){1,3}$")) return null;
                if (!releaseUrl(u.jar, base) || !u.jar.endsWith(".jar")) return null;
                if (!u.zip.isEmpty() && (!releaseUrl(u.zip, base) || !u.zip.endsWith(".zip"))) return null;
                if (u.size <= 0 || u.size > MAX_RELAY_JAR || u.sha256 == null || !u.sha256.matches("^[0-9a-f]{64}$")) return null;
                if (u.minLauncher < 1 || u.app < 0) return null;
                u.manifest = manifest.clone();
                u.signature = sigText.clone();
                return u;
            } catch (GeneralSecurityException | IllegalArgumentException e) { // also NumberFormatException
                return null;
            }
        }

        /** Whether a downloaded jar is exactly the one described. */
        public boolean matches(File jarFile) {
            if (jarFile == null || jarFile.length() != size) return false;
            try (InputStream in = new FileInputStream(jarFile)) {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) sha.update(buf, 0, n);
                return sha256.equals(hexOf(sha.digest()));
            } catch (IOException | GeneralSecurityException e) {
                return false;
            }
        }
    }

    static String hexOf(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    /** GET over HTTPS (GitHub sends release files on from another host of its own), at most max bytes. */
    public static byte[] fetchRelease(String url, long max, OutputStream to) throws IOException {
        String base = updateBase();
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        if (!testBase(base) && !(c instanceof javax.net.ssl.HttpsURLConnection)) throw new IOException("not https");
        c.setInstanceFollowRedirects(true); // https → https only: Java never follows a redirect to plain http
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "PupRelay/" + VERSION);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            long len = c.getContentLengthLong();
            if (len > max) throw new IOException("too big");
            ByteArrayOutputStream mem = to == null ? new ByteArrayOutputStream() : null;
            OutputStream out = to == null ? mem : to;
            long total = 0;
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > max) throw new IOException("too big");
                    out.write(buf, 0, n);
                }
            }
            return mem == null ? null : mem.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** The newest relay release, signature checked. Throws when it can't be fetched or isn't properly signed. */
    public static Update latestRelease() throws IOException {
        String base = updateBase();
        byte[] m = fetchRelease(base + "relay-latest.txt", 16384, null);
        byte[] s = fetchRelease(base + "relay-latest.txt.sig", 1024, null);
        Update u = Update.parse(m, s, UPDATE_KEY, base);
        if (u == null) throw new IOException("the update file isn't signed with the Pup Tracker update key");
        return u;
    }

    /** Download an update's jar to dest (through dest.part), checked against its size and SHA-256. */
    public static void downloadRelease(Update u, File dest) throws IOException {
        File part = new File(dest.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(part)) { fetchRelease(u.jar, u.size, out); }
        if (!u.matches(part)) { if (!part.delete()) part.deleteOnExit(); throw new IOException("the download doesn't match the update file"); }
        if (dest.exists() && !dest.delete()) throw new IOException("can't replace " + dest.getName());
        if (!part.renameTo(dest)) throw new IOException("can't save " + dest.getName());
    }

    // Phones say which app version they have when they ask this relay about app updates (header X-Pup-App, 2.13).
    // One newer than any seen means an app release is out, so the relay may have one too (RelayApp checks then).
    private final AtomicLong newestApp = new AtomicLong();
    /** Called with a phone's app versionCode when it's the newest seen (again or for the first time). */
    public volatile java.util.function.LongConsumer onNewerApp;

    void appSeen(String value) {
        long v;
        try { v = Long.parseLong(value == null ? "" : value.trim()); } catch (NumberFormatException e) { return; }
        if (v <= 0 || v > 1_000_000_000L) return;
        long old = newestApp.get();
        if (v < old) return;
        if (v > old) newestApp.compareAndSet(old, v);
        // Also the same version again (2.9.3): a phone may have an app before its release is on GitHub; RelayApp keeps
        // asking (at most every 5 minutes) while phones have a newer app than the newest release it knows of.
        java.util.function.LongConsumer c = onNewerApp;
        if (c != null) c.accept(v);
    }

    public long newestAppSeen() { return newestApp.get(); }

    /** A header's value in a raw request, or null. */
    static String header(String request, String name) {
        for (String line : request.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) return line.substring(colon + 1).trim();
        }
        return null;
    }

    /**
     * A relay run as java PupRelay.java (not PupRelay.exe) doesn't update itself: it checks GitHub about three times a
     * day and says in its log when a newer relay is out. --no-update-check turns that off.
     */
    void noticeUpdates() {
        Thread t = new Thread(() -> {
            String told = "";
            long wait = 5 * 60_000L;
            while (!closed) {
                try { Thread.sleep(wait); } catch (InterruptedException e) { return; }
                wait = 8 * 3600_000L;
                try {
                    Update u = latestRelease();
                    if (compareVersions(u.version, VERSION) > 0 && !u.version.equals(told)) {
                        told = u.version;
                        log("A newer relay is out: " + u.version + (u.notes.isEmpty() ? "" : " (" + u.notes + ")") + ". This relay runs as "
                                + "java PupRelay.java, so it doesn't update itself: get it from " + RELEASES + " and restart.");
                    }
                } catch (IOException | RuntimeException e) {
                    vlog("update check: " + e.getMessage());
                }
            }
        }, "relay-update-notice");
        t.setDaemon(true);
        t.start();
    }


    static void closeQuietly(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }

    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        File data = new File("mailbox");
        File updates = new File("updates");
        boolean verbose = false, updateCheck = true;
        File logFile = null, adminFile = null, restartWith = null, keyFile = null;
        List<InetSocketAddress> alsoAtArgs = new java.util.ArrayList<>();
        List<Integer> alsoPorts = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else if ("--data".equals(args[i]) && i + 1 < args.length) data = new File(args[++i]);
            else if ("--updates".equals(args[i]) && i + 1 < args.length) updates = new File(args[++i]);
            else if ("--verbose".equals(args[i])) verbose = true;
            else if ("--log".equals(args[i]) && i + 1 < args.length) logFile = new File(args[++i]);
            else if ("--admin".equals(args[i]) && i + 1 < args.length) adminFile = new File(args[++i]);
            else if ("--restart-with".equals(args[i]) && i + 1 < args.length) restartWith = new File(args[++i]);
            else if ("--key".equals(args[i]) && i + 1 < args.length) keyFile = new File(args[++i]);
            else if ("--no-update-check".equals(args[i])) updateCheck = false;
            else if ("--also-port".equals(args[i]) && i + 1 < args.length) alsoPorts.add(Integer.parseInt(args[++i])); // 2.9.11, e.g. 443
            else if ("--also-at".equals(args[i]) && i + 1 < args.length) { // 2.9.6: "203.0.113.5:48400,[2001:db8::5]:48400"
                for (String a : args[++i].split(",")) {
                    InetSocketAddress at = literalAddress(a);
                    if (at == null) { System.err.println("--also-at: \"" + a + "\" isn't an address with a port"); System.exit(2); }
                    alsoAtArgs.add(at);
                }
            }
            else {
                System.err.println("Usage: java PupRelay.java [--port " + DEFAULT_PORT + "] [--data mailbox-folder] [--updates updates-folder] [--verbose]"
                        + " [--log relay.log] [--admin admin-code.txt] [--key relay-key.txt] [--restart-with start-relay.ps1] [--no-update-check]"
                        + " [--also-at public-ipv4:port,[ipv6]:port] [--also-port 443]");
                System.exit(2);
            }
        }
        if (logFile != null) {
            java.io.PrintStream ps = new java.io.PrintStream(new LogFile(logFile, 5L << 20, System.out), true, "UTF-8");
            System.setOut(ps);
            System.setErr(ps);
        }
        // "::" listens on IPv6 and IPv4 together.
        PupRelay r = new PupRelay(new InetSocketAddress(InetAddress.getByName("::"), port));
        r.verbose = verbose;
        r.keepIn(data);
        r.serveUpdatesFrom(updates);
        if (!alsoAtArgs.isEmpty()) { r.announceLocal = true; r.alsoAt(alsoAtArgs); } // as typed: a test relay may name local addresses
        if (keyFile != null) {
            r.keyFile(keyFile);
            r.log((r.privateOnly ? "Private: only phones with the relay key may use it." : "Open to any Pup Tracker phone.")
                    + " The relay key is in " + keyFile.getAbsolutePath());
        }
        if (adminFile != null) {
            r.adminCode(adminCodeFile(adminFile));
            r.log("Remote control is on: the code is in " + adminFile.getAbsolutePath());
        }
        if (restartWith != null && adminFile != null) {
            // Restart = start-relay.ps1 again (it waits for this process to end, then starts the relay as usual, with
            // whatever relay code is there now), then this one stops. Windows only, like start-relay.ps1.
            final File script = restartWith.getAbsoluteFile();
            final int p = port;
            final boolean v = verbose;
            r.restartAction = () -> {
                long pid;
                try { // ProcessHandle by name: this file is also compiled into the Android app's tests, where it's missing
                    Class<?> ph = Class.forName("java.lang.ProcessHandle");
                    pid = (Long) ph.getMethod("pid").invoke(ph.getMethod("current").invoke(null));
                } catch (ReflectiveOperationException | RuntimeException e) { r.log("Couldn't restart: " + e); return; }
                List<String> cmd = new ArrayList<>(java.util.Arrays.asList("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                        "-File", script.getPath(), "-WaitFor", String.valueOf(pid), "-Port", String.valueOf(p),
                        "-Java", new File(System.getProperty("java.home"), "bin" + File.separator + "java.exe").getPath()));
                if (!v) cmd.add("-Quiet");
                try {
                    new ProcessBuilder(cmd).directory(script.getParentFile()).redirectErrorStream(true)
                            .redirectOutput(new File(script.getParentFile(), "relay-restart.log")).start();
                } catch (IOException e) {
                    r.log("Couldn't restart: " + e.getMessage());
                    return;
                }
                r.log("Restarting (asked from the app).");
                r.close();
                System.exit(0);
            };
        }
        r.log("Pup Tracker relay " + VERSION + " listening on port " + r.port() + " (IPv6 and IPv4). Leave this running; Ctrl+C stops it.");
        for (int extra : alsoPorts) {
            if (extra == r.port()) continue;
            if (r.alsoListen(new InetSocketAddress(InetAddress.getByName("::"), extra))) r.log("Also answering on port " + extra + ".");
            else r.log("Couldn't also answer on port " + extra + ": another program may be using it.");
        }
        if (updateCheck) r.noticeUpdates();
        r.acceptLoop(r.server);
    }

    /**
     * The relay connection dressed as ordinary secure web traffic (2.8): TLS, then a WebSocket (RFC 6455), so networks
     * that only let web browsing through (work, school, hotel and some mobile networks) still let Pup Tracker through.
     * Plain Java, no libraries. The same class is in the app (com.puptracker.app.sync.WsSocket); a test keeps the two equal.
     *
     * <p>This is only the envelope. What protects the content is unchanged inside it: letters and syncs are sealed with
     * the partners' own keys end to end, and a private relay still checks its key. So the TLS layer doesn't need a
     * certificate from an authority: the relay makes its own the first time, and phones accept it. Someone who could get
     * between a phone and the relay would see exactly what the plain connection shows today, never more.
     *
     * <p>A {@link WsSocket} looks like an ordinary {@link Socket} to the code using it: its streams carry the bytes, the
     * framing happens underneath.
     */
    public static final class WsSocket extends Socket {
        /** Where the relay answers WebSocket connections. */
        public static final String PATH = "/pup-ws";
        private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        private static final int MAX_HEAD = 4096;
        private static final int CHUNK = 64 << 10;

        private final Socket inner;
        private final boolean client;
        private final Input in;
        private final Output out;
        private volatile boolean closed;

        private WsSocket(Socket inner, InputStream rawIn, boolean client, SecureRandom random) throws IOException {
            this.inner = inner;
            this.client = client;
            this.out = new Output(new BufferedOutputStream(inner.getOutputStream(), CHUNK + 16), client ? random : null);
            this.in = new Input(rawIn, out);
        }

        /** True when the connection was made through TLS (and a WebSocket). */
        public boolean secure() { return inner instanceof SSLSocket; }

        // ----------------------------------------------------------------- opening

        /**
         * Phone side: TLS to the relay, then the WebSocket upgrade. {@code plain} is already connected; it is closed on failure.
         * @param host what the Host header says (the relay's address as the phone knows it)
         */
        public static WsSocket connect(Socket plain, String host, int port, int timeoutMs, SecureRandom random) throws IOException {
            Socket t = null;
            try {
                t = tlsClient(plain, host, port, timeoutMs);
                return upgrade(t, host, timeoutMs, random);
            } catch (IOException e) {
                closeQuietly(t != null ? t : plain);
                throw e;
            }
        }

        /** TLS (only) over a connected socket: for plain HTTP requests in a TLS envelope (app updates). */
        public static SSLSocket tlsClient(Socket plain, String host, int port, int timeoutMs) throws IOException {
            try {
                SSLContext c = SSLContext.getInstance("TLS");
                c.init(null, new TrustManager[]{ANY_RELAY}, null);
                SSLSocket t = (SSLSocket) c.getSocketFactory().createSocket(plain, host, port, true);
                t.setUseClientMode(true);
                t.setSoTimeout(timeoutMs);
                t.startHandshake();
                return t;
            } catch (GeneralSecurityException e) {
                throw new IOException("tls", e);
            }
        }

        /** The WebSocket upgrade over an open (usually TLS) connection. */
        public static WsSocket upgrade(Socket t, String host, int timeoutMs, SecureRandom random) throws IOException {
            byte[] nonce = new byte[16];
            random.nextBytes(nonce);
            String key = base64(nonce);
            String req = "GET " + PATH + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
            t.setSoTimeout(timeoutMs);
            OutputStream o = t.getOutputStream();
            o.write(req.getBytes(StandardCharsets.US_ASCII));
            o.flush();
            InputStream i = t.getInputStream();
            String head = readHead(i);
            if (head == null || !head.startsWith("HTTP/1.1 101")) throw new IOException("relay doesn't speak WebSocket");
            if (!accept(key).equals(header(head, "sec-websocket-accept"))) throw new IOException("bad WebSocket answer");
            return new WsSocket(t, i, true, random);
        }

        /**
         * Relay side: {@code request} is the HTTP request as read (without the "GET "), the socket's input is just past
         * it. Returns the WebSocket, or null when it isn't a WebSocket request for {@link #PATH}.
         */
        public static WsSocket accept(Socket s, InputStream in, String request) throws IOException {
            String path = request.isEmpty() ? "" : request.split("[ \r\n]", 2)[0];
            if (!PATH.equals(path)) return null;
            String key = header(request, "sec-websocket-key");
            String up = header(request, "upgrade");
            if (key == null || key.length() > 64 || up == null || !up.toLowerCase(Locale.ROOT).contains("websocket")) return null;
            String head = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + accept(key) + "\r\n\r\n";
            OutputStream o = s.getOutputStream();
            o.write(head.getBytes(StandardCharsets.US_ASCII));
            o.flush();
            return new WsSocket(s, in, false, null);
        }

        static String accept(String key) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                return base64(md.digest((key.trim() + GUID).getBytes(StandardCharsets.US_ASCII)));
            } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
        }

        /** Reads an HTTP head up to the empty line, one byte at a time (so nothing after it is taken). */
        static String readHead(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int state = 0;
            while (b.size() < MAX_HEAD) {
                int c = in.read();
                if (c < 0) return null;
                b.write(c);
                state = (c == '\r' && (state == 0 || state == 2)) ? state + 1 : (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
                if (state == 4) return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
            }
            return null;
        }

        /** A header's value (name in lower case), or null. */
        static String header(String head, String name) {
            for (String line : head.split("\r\n")) {
                int c = line.indexOf(':');
                if (c > 0 && line.substring(0, c).trim().toLowerCase(Locale.ROOT).equals(name)) return line.substring(c + 1).trim();
            }
            return null;
        }

        private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

        static String base64(byte[] b) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < b.length; i += 3) {
                int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
                sb.append(B64[n >> 18 & 63]).append(B64[n >> 12 & 63]).append(i + 1 < b.length ? B64[n >> 6 & 63] : '=').append(i + 2 < b.length ? B64[n & 63] : '=');
            }
            return sb.toString();
        }

        /** Phones accept the relay's own certificate (see the class note: TLS is the envelope here, not the lock). */
        private static final X509TrustManager ANY_RELAY = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException { throw new CertificateException("not used"); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("no certificate");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };

        // ----------------------------------------------------------------- the relay's own certificate

        private static final char[] STORE_PASS = "pup-relay-tls".toCharArray();

        /**
         * The relay's TLS setup: its own key and certificate, made the first time and kept in {@code dir} (tls.p12) so it
         * stays the same across restarts; in memory only when {@code dir} is null.
         */
        public static SSLContext serverContext(File dir, SecureRandom random) throws GeneralSecurityException, IOException {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            File f = dir == null ? null : new File(dir, "tls.p12");
            boolean loaded = false;
            if (f != null && f.isFile()) {
                try (InputStream i = new FileInputStream(f)) { ks.load(i, STORE_PASS); loaded = ks.containsAlias("relay"); }
                catch (IOException | GeneralSecurityException e) { loaded = false; }
            }
            if (!loaded) {
                ks.load(null, null);
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"), random);
                KeyPair kp = g.generateKeyPair();
                ks.setKeyEntry("relay", kp.getPrivate(), STORE_PASS, new Certificate[]{selfSigned(kp, random)});
                if (f != null) {
                    File tmp = new File(dir, "tls.p12.tmp");
                    try (OutputStream o = new FileOutputStream(tmp)) { ks.store(o, STORE_PASS); }
                    if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) tmp.delete(); }
                }
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, STORE_PASS);
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(kmf.getKeyManagers(), null, random);
            return c;
        }

        /** A minimal self-signed X.509 certificate ("CN=Pup Relay", valid to 2049), written out by hand: no libraries. */
        static X509Certificate selfSigned(KeyPair kp, SecureRandom random) throws GeneralSecurityException {
            byte[] alg = der(0x30, der(0x06, new byte[]{0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02})); // ecdsa-with-SHA256
            byte[] name = der(0x30, der(0x31, der(0x30, cat(der(0x06, new byte[]{0x55, 0x04, 0x03}), der(0x0c, "Pup Relay".getBytes(StandardCharsets.UTF_8))))));
            byte[] validity = der(0x30, cat(der(0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)), der(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII))));
            byte[] serial = new BigInteger(63, random).add(BigInteger.ONE).toByteArray();
            byte[] version = der(0xa0, der(0x02, new byte[]{2}));
            byte[] tbs = der(0x30, cat(version, der(0x02, serial), alg, name, validity, name, kp.getPublic().getEncoded()));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(kp.getPrivate(), random);
            sig.update(tbs);
            byte[] cert = der(0x30, cat(tbs, alg, der(0x03, cat(new byte[]{0}, sig.sign()))));
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(cert));
        }

        private static byte[] der(int tag, byte[] body) {
            int n = body.length;
            byte[] len = n < 0x80 ? new byte[]{(byte) n} : n < 0x100 ? new byte[]{(byte) 0x81, (byte) n} : new byte[]{(byte) 0x82, (byte) (n >> 8), (byte) n};
            return cat(new byte[]{(byte) tag}, len, body);
        }

        private static byte[] cat(byte[]... parts) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (byte[] p : parts) b.write(p, 0, p.length);
            return b.toByteArray();
        }

        /** First bytes of a TLS connection (a handshake record), so the relay can tell one apart on its usual port. */
        public static boolean looksLikeTls(byte[] first) { return first.length >= 3 && first[0] == 0x16 && first[1] == 0x03 && (first[2] & 0xff) <= 0x04; }

        // ----------------------------------------------------------------- framing (RFC 6455)

        /** Writes each write() as one binary frame (split into 64 KB pieces); a phone's frames are masked, as the RFC asks. */
        private static final class Output extends OutputStream {
            private final OutputStream raw;
            private final SecureRandom maskRandom; // null on the relay's side: its frames aren't masked
            private boolean closed;

            Output(OutputStream raw, SecureRandom maskRandom) { this.raw = raw; this.maskRandom = maskRandom; }

            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
                if (closed) throw new SocketException("closed");
                if (len == 0) return;
                for (int done = 0; done < len; done += CHUNK) frame(0x2, b, off + done, Math.min(CHUNK, len - done));
                raw.flush();
            }

            synchronized void frame(int opcode, byte[] b, int off, int len) throws IOException {
                raw.write(0x80 | opcode);
                int maskBit = maskRandom != null ? 0x80 : 0;
                if (len < 126) raw.write(maskBit | len);
                else if (len < 65536) { raw.write(maskBit | 126); raw.write(len >> 8); raw.write(len); }
                else { raw.write(maskBit | 127); for (int i = 7; i >= 0; i--) raw.write(i >= 4 ? 0 : len >>> (8 * i)); }
                if (maskRandom == null) { raw.write(b, off, len); return; }
                byte[] mask = new byte[4];
                maskRandom.nextBytes(mask);
                raw.write(mask);
                byte[] m = new byte[len];
                for (int i = 0; i < len; i++) m[i] = (byte) (b[off + i] ^ mask[i & 3]);
                raw.write(m);
            }

            synchronized void control(int opcode, byte[] payload) {
                if (closed) return;
                try { frame(opcode, payload, 0, payload.length); raw.flush(); } catch (IOException ignored) { }
            }

            @Override public synchronized void flush() throws IOException { if (!closed) raw.flush(); }

            synchronized void closeFrame() { control(0x8, new byte[0]); closed = true; }
        }

        /**
         * Reads the frames back into a plain byte stream. Keeps its place across read timeouts (the relay code reads with
         * short timeouts and tries again), answers pings, and ends at a close frame.
         */
        private static final class Input extends InputStream {
            private final InputStream raw;
            private final Output out;
            private final byte[] hdr = new byte[14];
            private int hdrGot, hdrNeed = 2;
            private long remaining;
            private final byte[] mask = new byte[4];
            private boolean masked;
            private long maskPos;
            private int opcode;
            private byte[] ctrl;
            private int ctrlGot;
            private boolean eof;

            Input(InputStream raw, Output out) { this.raw = raw; this.out = out; }

            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                while (true) {
                    if (eof) return -1;
                    if (ctrl != null) {
                        while (ctrlGot < ctrl.length) { int n = raw.read(ctrl, ctrlGot, ctrl.length - ctrlGot); if (n < 0) { eof = true; return -1; } ctrlGot += n; }
                        if (masked) for (int i = 0; i < ctrl.length; i++) ctrl[i] ^= mask[i & 3];
                        byte[] payload = ctrl;
                        ctrl = null;
                        // The other side is done sending. Like a TCP half-close, this side may still finish what it's
                        // sending; its own close frame goes out when it closes.
                        if (opcode == 0x8) { eof = true; return -1; }
                        if (opcode == 0x9) out.control(0xA, payload); // ping → pong
                        continue;
                    }
                    if (remaining > 0) {
                        int n = raw.read(b, off, (int) Math.min(len, remaining));
                        if (n < 0) { eof = true; return -1; }
                        if (masked) for (int i = 0; i < n; i++) b[off + i] ^= mask[(int) ((maskPos + i) & 3)];
                        maskPos += n;
                        remaining -= n;
                        return n;
                    }
                    if (!header()) { eof = true; return -1; }
                }
            }

            /** Reads (the rest of) a frame header; false at the end of the stream. */
            private boolean header() throws IOException {
                while (hdrGot < hdrNeed) {
                    int n = raw.read(hdr, hdrGot, hdrNeed - hdrGot);
                    if (n < 0) return false;
                    hdrGot += n;
                    if (hdrGot == 2) {
                        int l7 = hdr[1] & 0x7f;
                        hdrNeed = 2 + (l7 == 126 ? 2 : l7 == 127 ? 8 : 0) + ((hdr[1] & 0x80) != 0 ? 4 : 0);
                    }
                }
                opcode = hdr[0] & 0x0f;
                masked = (hdr[1] & 0x80) != 0;
                int l7 = hdr[1] & 0x7f, p = 2;
                long length;
                if (l7 == 126) { length = (hdr[2] & 0xff) << 8 | (hdr[3] & 0xff); p = 4; }
                else if (l7 == 127) { length = 0; for (int i = 0; i < 8; i++) length = length << 8 | (hdr[2 + i] & 0xff); p = 10; }
                else length = l7;
                if (masked) System.arraycopy(hdr, p, mask, 0, 4);
                hdrGot = 0;
                hdrNeed = 2;
                if (length < 0) throw new IOException("bad frame");
                if (opcode >= 0x8) {
                    if (length > 125) throw new IOException("bad control frame");
                    ctrl = new byte[(int) length];
                    ctrlGot = 0;
                } else {
                    remaining = length;
                    maskPos = 0;
                }
                return true;
            }
        }

        // ----------------------------------------------------------------- Socket

        @Override public InputStream getInputStream() { return in; }
        @Override public OutputStream getOutputStream() { return out; }
        @Override public void setSoTimeout(int ms) throws SocketException { inner.setSoTimeout(ms); }
        @Override public int getSoTimeout() throws SocketException { return inner.getSoTimeout(); }
        @Override public void setTcpNoDelay(boolean on) throws SocketException { inner.setTcpNoDelay(on); }
        @Override public void setKeepAlive(boolean on) throws SocketException { inner.setKeepAlive(on); }
        @Override public InetAddress getInetAddress() { return inner.getInetAddress(); }
        @Override public int getPort() { return inner.getPort(); }
        @Override public SocketAddress getRemoteSocketAddress() { return inner.getRemoteSocketAddress(); }
        @Override public InetAddress getLocalAddress() { return inner.getLocalAddress(); }
        @Override public boolean isConnected() { return inner.isConnected(); }
        @Override public boolean isClosed() { return closed || inner.isClosed(); }
        /** Nothing more is read; unlike TCP, nothing is sent for it (the other direction may still be in use). */
        @Override public void shutdownInput() { }
        /** Done sending: a close frame, which the other side reads as the end of the stream. */
        @Override public void shutdownOutput() { closeFrameQuietly(); }
        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException { throw new SocketException("already connected"); }

        private void closeFrameQuietly() { out.closeFrame(); }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            out.closeFrame();
            inner.close();
        }

        @Override public String toString() { return "WsSocket[" + (client ? "to " : "from ") + inner.getRemoteSocketAddress() + "]"; }

        private static void closeQuietly(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }
        // end of WsSocket
    }
}
