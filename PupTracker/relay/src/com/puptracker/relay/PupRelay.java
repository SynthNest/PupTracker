package com.puptracker.relay;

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
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    private final Map<String, List<Waiting>> waiting = new HashMap<>();    // by token, guarded by lock
    private final Map<String, Long> recentMatches = new HashMap<>();       // token|phone|phone → when (DUPLICATE_MS), guarded by lock
    private final Map<String, Integer> perAddress = new HashMap<>();       // guarded by lock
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
        Thread t = new Thread(this::acceptLoop, "relay-accept");
        t.setDaemon(true);
        t.start();
        return this;
    }

    public void close() {
        closed = true;
        saveInboxes();
        try { server.close(); } catch (IOException ignored) { }
        synchronized (lock) {
            for (List<Waiting> l : waiting.values()) for (Waiting w : l) closeQuietly(w.s);
            waiting.clear();
            for (Line l : lines) closeQuietly(l.s);
        }
    }

    private void acceptLoop() {
        while (!closed) {
            Socket s;
            try { s = server.accept(); } catch (IOException e) { if (closed) return; continue; }
            String addr = addrKey(s.getInetAddress());
            boolean ok;
            synchronized (lock) {
                int n = perAddress.getOrDefault(addr, 0);
                long[] c = counts(addr, System.currentTimeMillis());
                ok = open.get() < maxConnections && n < maxPerAddress && ++c[1] <= maxConnectsPerMinute;
                if (ok) { perAddress.put(addr, n + 1); open.incrementAndGet(); }
            }
            if (!ok) { refuse(s, NO_FULL); continue; }
            Thread t = new Thread(() -> {
                try { handle(s); }
                catch (Exception e) { /* the phone went away */ }
                finally {
                    closeQuietly(s);
                    synchronized (lock) {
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

    private void handle(Socket s) throws IOException {
        s.setSoTimeout(helloTimeoutMs);
        s.setTcpNoDelay(true);
        InputStream in = s.getInputStream();
        byte[] hello = new byte[HELLO_LEN];
        int got = 0;
        while (got < 4) { int n = in.read(hello, got, 4 - got); if (n < 0) return; got += n; }
        String start = new String(hello, 0, 4, StandardCharsets.US_ASCII);
        // Open to anyone: the plain page, invite links, app updates (old phones must always be able to update) and the
        // owner's remote control (it has its own code), so a private relay never locks anyone out of fixing things.
        if (start.equals("GET ") || start.equals("HEAD")) { webPage(s, in, start.equals("GET ")); return; }
        if (start.equals("PUPA")) { handleAdmin(s, in); return; }
        String addr = addrKey(s.getInetAddress());
        boolean keyed = false;
        if (start.equals("PUPK")) {
            if (!proveKey(s, in, addr)) return;
            keyed = true;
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
    //   'K' status, 'p' ping (every "ping minutes", so a sleeping phone's network stays open), 'q'
    // A kept message replaces the one kept before in the same inbox and slot (each holds a phone's whole shared
    // state, so only the newest matters).

    public static final byte[] LINE_MAGIC = "PUPLINE2".getBytes(StandardCharsets.US_ASCII);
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
        final int id = lineIds.incrementAndGet(); // for the verbose log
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

    private void handleLine(Socket s, InputStream in) throws IOException {
        byte[] rest = new byte[LINE_MAGIC.length - 4 + 1];
        int got = 0;
        while (got < rest.length) { int n = in.read(rest, got, rest.length - got); if (n < 0) return; got += n; }
        for (int i = 4; i < LINE_MAGIC.length; i++) if (rest[i - 4] != LINE_MAGIC[i]) return;
        int minutes = Math.max(1, Math.min(30, rest[rest.length - 1] & 0xff));
        Line line = new Line(s, addrKey(s.getInetAddress()), minutes * pingMinuteMs);
        synchronized (lock) {
            int fromHere = 0;
            for (Line l : lines) if (l.addr.equals(line.addr)) fromHere++;
            if (lines.size() >= maxLines || fromHere >= maxLinesPerAddress) {
                vlog("line refused from " + masked(line.addr) + ": full (" + lines.size() + " lines, " + fromHere + " from there)");
                refuse(s, NO_FULL);
                return;
            }
            lines.add(line);
        }
        vlog("line " + line.id + " opened from " + masked(line.addr) + ", pings every " + minutes + " min");
        ensurePinger();
        String why = "relay stopping";
        try {
            s.setSoTimeout(claimWithinMs); // until it says whose it is
            line.send('H', new byte[]{2});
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
            for (String inbox : now) {
                Line before = owners.put(inbox, line);
                if (before != null && before != line) before.mine.remove(inbox); // the same phone, reconnected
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
            try { owner.send('D', unhex(inbox), id, new byte[]{(byte) slot}, blob); status |= NOW; }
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
    public int maxWrongKeysPerAddress = 20; // per address (or IPv6 /64), per hour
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

    public static final String VERSION = "2.7.0";
    public static final byte[] ADMIN_MAGIC = "PUPADMN1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_KEY_LABEL = "PUPADMINKEY1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_ASK_LABEL = "PUPADMIN1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] ADMIN_OK_LABEL = "PUPADMOK1".getBytes(StandardCharsets.US_ASCII);
    public static final String ADMIN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    public static final int ADMIN_CODE_LENGTH = 16; // 80 bits
    public static final byte ADMIN_OFF = 1, ADMIN_LOCKED = 2, ADMIN_WRONG = 3, ADMIN_CANT = 4, ADMIN_UNKNOWN = 5;
    public int maxAdminFailsPerHour = 20;          // all addresses together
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
        log("remote control: " + (restart != null ? "restart" : command[0] == 'p' ? "private" : command[0] == 'o' ? "open" : "status") + " asked from " + masked(addr));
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
                + ",\"private\":" + privateOnly + ",\"keyedPlaces\":" + keyedPlaces + ",\"plainPlaces\":" + plainPlaces + ",\"keyedNow\":" + keyedNow + ",\"plainNow\":" + plainNow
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

    private void webPage(Socket s, InputStream in, boolean body) throws IOException {
        byte[] buf = new byte[2048];
        int got = 0;
        try { while (got < buf.length) { int n = in.read(buf, got, buf.length - got); if (n < 0) break; got += n; if (new String(buf, 0, got, StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) break; } }
        catch (SocketTimeoutException ignored) { }
        String request = new String(buf, 0, got, StandardCharsets.ISO_8859_1).trim();
        String path = request.isEmpty() ? "/" : request.split("[ \r\n]", 2)[0];
        // Deliberately plain: someone scanning the internet learns nothing about what this is or who uses it.
        if (path.startsWith(UPDATE_PREFIX)) { updateFile(s, path.substring(UPDATE_PREFIX.length()), body); return; }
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

    static void closeQuietly(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }

    public static void main(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        File data = new File("mailbox");
        File updates = new File("updates");
        boolean verbose = false;
        File logFile = null, adminFile = null, restartWith = null, keyFile = null;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else if ("--data".equals(args[i]) && i + 1 < args.length) data = new File(args[++i]);
            else if ("--updates".equals(args[i]) && i + 1 < args.length) updates = new File(args[++i]);
            else if ("--verbose".equals(args[i])) verbose = true;
            else if ("--log".equals(args[i]) && i + 1 < args.length) logFile = new File(args[++i]);
            else if ("--admin".equals(args[i]) && i + 1 < args.length) adminFile = new File(args[++i]);
            else if ("--restart-with".equals(args[i]) && i + 1 < args.length) restartWith = new File(args[++i]);
            else if ("--key".equals(args[i]) && i + 1 < args.length) keyFile = new File(args[++i]);
            else {
                System.err.println("Usage: java PupRelay.java [--port " + DEFAULT_PORT + "] [--data mailbox-folder] [--updates updates-folder] [--verbose]"
                        + " [--log relay.log] [--admin admin-code.txt] [--key relay-key.txt] [--restart-with start-relay.ps1]");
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
        r.acceptLoop();
    }
}
