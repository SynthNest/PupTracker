package com.puptracker.app.sync;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One always-open connection to the relay computer (2.5), the way messaging apps keep in touch with their server.
 * Plain Java, so tests run on a PC.
 *
 * <p>The phone tells the relay which inboxes are its own (it gets their letters, right away while connected, or
 * when it reconnects) and whose it watches (its partners', to know whether they're connected now). The relay pings
 * every few minutes and the phone answers; between pings the connection is silent, which costs next to no battery.
 * Lost connections come back by themselves, waiting longer after each failure.
 *
 * <p>See PupRelay ("always-on lines and the mailbox") for the frames.
 */
public final class RelayLine {
    public interface Handler {
        void onState(RelayLine line, boolean connected, String problem);
        void onPresence(RelayLine line, String inboxHex, boolean present);
        /** Runs on the line's reading thread: hand long work to another thread. */
        void onLetter(RelayLine line, String inboxHex, byte[] id, int slot, byte[] blob);
        /** The relay's ping came, so the line is alive until the next one is due (2.5.15). On the reading thread. */
        default void onPing(RelayLine line) { }
        /** The line turned out to have died without a word (it asks for pings more often now) (2.15.0). */
        default void onDiedInSilence(RelayLine line) { }
        /** The relay said where else it answers (its IPv4 and IPv6 address, 2.18.0). On the reading thread. */
        default void onAlsoAt(RelayLine line, List<InetSocketAddress> where) { }
    }

    /** Where the relay is: looked up again before every connection (a name can point somewhere new). */
    public interface Targets { List<InetSocketAddress> get(); }

    public static final byte[] MAGIC = "PUPLINE2".getBytes(StandardCharsets.US_ASCII);
    public static final int NOW = 1, KEPT = 2;
    /** The most inboxes one line may claim or watch (as the relay allows). */
    public static final int MAX_INTEREST = 16;
    static final int MAX_FRAME = (9 << 20) + 64;
    private static final long[] BACKOFF_MS = {2_000, 5_000, 15_000, 30_000, 60_000, 120_000, 300_000};

    public final String name;
    private final Targets targets;
    private final int pingMinutes;
    /**
     * How often the relay is asked to ping right now. Starts at pingMinutes; each time the line turns out to have died
     * in silence (a mobile network or router forgot the quiet connection), it's halved, down to MIN_PING_MINUTES, so
     * the pings come often enough for that network. A new network starts over (resetPing).
     */
    private volatile int pingNow;
    public static final int MIN_PING_MINUTES = 2;
    /**
     * The steps pings move along (2.5.9). A line that heard the relay's pings growAfter times in a row asks for the next
     * longer step (fewer wake-ups for the phone's radio, which is most of what an open line costs), up to
     * MAX_PING_MINUTES or, after a silent drop, the step below the one that failed on this network. Most home routers
     * and mobile networks keep a quiet connection for 15 to 30 minutes; some forget it after 5.
     */
    static final int[] PING_STEPS = {2, 4, 6, 8, 12, 18, 25};
    public static final int MAX_PING_MINUTES = 25;
    private volatile int pingCeiling = MAX_PING_MINUTES;
    private volatile int pingsHeard; // relay pings heard on this connection since the last step
    private volatile boolean renewing; // the line is being reconnected only to ask for the next step
    /** Relay pings to hear before asking for longer ones (0: never). */
    public int growAfter = 3;
    private final Handler handler;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();
    // guarded by lock
    private Socket socket;
    private OutputStream out;
    private List<byte[]> claims = new ArrayList<>(), watches = new ArrayList<>();
    private final ArrayDeque<int[]> waitingK = new ArrayDeque<>();
    private final Map<String, Boolean> present = new HashMap<>();
    private boolean closed, connected;
    private int failures;
    private String problem = "";
    private Thread thread;
    private volatile long lastHeard;
    private volatile long framesHeard; // counts every frame: an answer within the same millisecond still counts (2.5.8)
    public int connectTimeoutMs = 8000;
    /** How long to try one kind of address while the other kind is left to try (2.18.0). */
    public int otherKindTimeoutMs = 4000;
    /** How long kick() waits for the relay's answer before it takes the line for dead. */
    public long kickWaitMs = 15_000;

    public RelayLine(String name, Targets targets, int pingMinutes, Handler handler) {
        this.name = name; this.targets = targets; this.pingMinutes = Math.max(1, Math.min(30, pingMinutes)); this.handler = handler;
        this.pingNow = this.pingMinutes;
    }

    public void start() {
        synchronized (lock) {
            if (thread != null || closed) return;
            thread = new Thread(this::run, "pup-relay-line");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void close() {
        Socket s;
        Thread t;
        synchronized (lock) { closed = true; s = socket; t = thread; failWaiting(); lock.notifyAll(); }
        if (s != null) RelayLink.close(s);
        if (t != null) t.interrupt();
        writer.shutdownNow();
    }

    public boolean isConnected() { synchronized (lock) { return connected; } }

    private long connections; // counts connections made, so a retry can wait for a new one (2.20.4)

    /** Which connection the line is on now (-1 while it's down), for {@link #awaitNewConnection}. */
    public long connection() { synchronized (lock) { return connected ? connections : -1; } }

    /**
     * Wait up to ms for a connection other than `old` (one that just failed to answer). The old one still looks
     * connected for a moment after it's dropped, so awaitConnected would return at once and a retry would go nowhere.
     */
    public boolean awaitNewConnection(long old, long ms) {
        long until = System.currentTimeMillis() + ms;
        synchronized (lock) {
            while (!closed && !(connected && connections != old)) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return false;
                try { lock.wait(Math.min(left, 250)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            return connected && connections != old;
        }
    }
    public String problem() { synchronized (lock) { return problem; } }
    public long lastHeard() { return lastHeard; }
    /** The ping interval this line asks the relay for now (see pingNow). */
    public int pingMinutes() { return pingNow; }

    /** Another network: its connections may live longer, so go back to the usual pings (from the next connection). */
    public void resetPing() { pingNow = pingMinutes; pingCeiling = MAX_PING_MINUTES; pingsHeard = 0; useLearned(); }

    /** Where this line keeps what each network taught it (2.15.0). Null: nothing is kept (start at pingMinutes). */
    private volatile NetMemory memory;

    /** Use (and keep learning into) this memory; the pings start where this network left them. Before start(). */
    public void setMemory(NetMemory m) { memory = m; useLearned(); }

    /** Start from what the current network taught this relay's line, if anything (2.15.0). */
    private void useLearned() {
        NetMemory m = memory;
        int[] p = m == null ? null : m.ping(memoryKey(family), System.currentTimeMillis());
        if (p == null) return;
        pingCeiling = p[1];
        pingNow = Math.max(MIN_PING_MINUTES, Math.min(p[0], p[1]));
    }

    /** The pings changed on this network: keep it for next time. */
    private void remember() {
        NetMemory m = memory;
        if (m != null) m.notePing(memoryKey(family), pingNow, pingCeiling, System.currentTimeMillis());
    }

    /**
     * The line died without a word: ask for pings twice as often from the next connection on (8 → 4 → 2 minutes), and
     * never again for as long as the step that failed, on this network.
     */
    void diedInSilence() {
        int was = pingNow;
        int below = MIN_PING_MINUTES;
        for (int st : PING_STEPS) if (st < was) below = st;
        pingCeiling = Math.min(pingCeiling, below);
        pingNow = Math.max(MIN_PING_MINUTES, was / 2);
        pingsHeard = 0;
        remember();
        handler.onDiedInSilence(this);
    }

    /** The longest pings this line may still try on this network. */
    public int pingCeiling() { return pingCeiling; }

    /** A relay ping came: after enough of them, the next longer step (true: reconnect to ask for it). */
    private boolean heardPing() {
        if (growAfter <= 0 || ++pingsHeard < growAfter) return false;
        pingsHeard = 0;
        int next = pingNow;
        for (int st : PING_STEPS) if (st > pingNow) { next = st; break; }
        next = Math.min(next, Math.min(pingCeiling, MAX_PING_MINUTES));
        if (next <= pingNow) return false;
        pingNow = next;
        remember();
        return true;
    }

    // ----------------------------------------------------------------- IPv4 or IPv6 (2.18.0)
    //
    // A relay may be reachable over IPv4 and IPv6 (it says so in an 'I' frame, or its name has both). Mobile networks
    // often treat the two very differently: many are IPv6 inside and squeeze IPv4 through a shared translator that
    // forgets quiet connections sooner. So each kind learns its own pings on each network (NetMemory), and the line
    // uses the one that lets pings be furthest apart: fewer radio wake-ups for the same reliability.

    /** The kind of address the line uses now: 4 or 6 (4 until the first connection). */
    private volatile int family = 4;
    public int family() { return family; }

    static int familyOf(InetSocketAddress a) { return a.getAddress() instanceof java.net.Inet6Address ? 6 : 4; }

    /** Where a kind's lessons are kept: IPv4 under the line's own name, as before 2.18.0, so nothing learned is lost. */
    String memoryKey(int fam) { return fam == 6 ? name + "|6" : name; }

    /** What this network taught about a kind: {interval, ceiling}, or null. */
    public int[] learned(int fam) {
        NetMemory m = memory;
        return m == null ? null : m.ping(memoryKey(fam), System.currentTimeMillis());
    }

    /** The line goes over the other kind now: its pings start where that kind left them on this network. */
    private void useFamily(int fam) {
        if (fam == family) return;
        family = fam;
        NetMemory m = memory;
        if (m == null || !m.knowsNetwork()) return; // nothing known per kind: carry on as before
        pingNow = pingMinutes;
        pingCeiling = MAX_PING_MINUTES;
        pingsHeard = 0;
        useLearned();
    }

    /**
     * Which kind to try first when the relay has both. Without a known network: as listed (the typed address first). A
     * kind that couldn't be reached here lately goes last. Otherwise the one whose pings may be furthest apart, and on a
     * tie the one in use. A network that taught nothing yet tries IPv6 first; one where IPv4 already manages the longest
     * pings doesn't try IPv6 at all (it can't do better).
     */
    int choose(int listedFirst) {
        NetMemory m = memory;
        if (m == null || !m.knowsNetwork()) return listedFirst;
        long now = System.currentTimeMillis();
        boolean un4 = m.unreachable(memoryKey(4), now), un6 = m.unreachable(memoryKey(6), now);
        if (un4 != un6) return un4 ? 6 : 4;
        int[] p4 = m.ping(memoryKey(4), now), p6 = m.ping(memoryKey(6), now);
        if (p4 == null && p6 == null) return 6;
        if (p6 == null) return p4[1] >= MAX_PING_MINUTES ? 4 : 6;
        if (p4 == null) return p6[1] >= MAX_PING_MINUTES ? 6 : 4;
        if (p4[1] != p6[1]) return p4[1] > p6[1] ? 4 : 6;
        if (p4[0] != p6[0]) return p4[0] > p6[0] ? 4 : 6;
        return family;
    }

    /** The addresses in the order to try them: the chosen kind first. */
    List<InetSocketAddress> ordered(List<InetSocketAddress> list) {
        boolean has4 = false, has6 = false;
        int first = 0;
        for (InetSocketAddress a : list) {
            if (a.isUnresolved()) continue;
            int f = familyOf(a);
            if (first == 0) first = f;
            if (f == 6) has6 = true; else has4 = true;
        }
        if (!has4 || !has6) return list;
        int want = choose(first);
        List<InetSocketAddress> out = new ArrayList<>(list.size());
        for (InetSocketAddress a : list) if (!a.isUnresolved() && familyOf(a) == want) out.add(a);
        for (InetSocketAddress a : list) if (!out.contains(a)) out.add(a);
        return out;
    }

    /** Both kinds are there and the other one would be chosen now: worth reconnecting (quietly) to use it. */
    private boolean otherKindIsBetter() {
        List<InetSocketAddress> list;
        try { list = targets.get(); } catch (RuntimeException e) { return false; }
        if (list == null || list.isEmpty()) return false;
        List<InetSocketAddress> o = ordered(list);
        return !o.get(0).isUnresolved() && familyOf(o.get(0)) != family;
    }

    /** A kind failed here (couldn't connect, or the relay never answered on it): try the other one first for a while. */
    private void kindFailed(int fam) {
        NetMemory m = memory;
        if (m != null) m.noteUnreachable(memoryKey(fam), System.currentTimeMillis());
    }

    /** What an 'I' frame says (at most one IPv4 and one IPv6 address, each with a port), or an empty list. */
    static List<InetSocketAddress> parseAlsoAt(byte[] b) {
        List<InetSocketAddress> out = new ArrayList<>(2);
        boolean four = false, six = false;
        int i = 0;
        while (i < b.length) {
            int n = b[i] & 0xff;
            if ((n != 4 && n != 16) || i + 1 + n + 2 > b.length) return new ArrayList<>();
            byte[] raw = java.util.Arrays.copyOfRange(b, i + 1, i + 1 + n);
            int port = ((b[i + 1 + n] & 0xff) << 8) | (b[i + 2 + n] & 0xff);
            i += 1 + n + 2;
            if (port == 0 || (n == 16 ? six : four)) continue;
            try { out.add(new InetSocketAddress(java.net.InetAddress.getByAddress(raw), port)); }
            catch (java.net.UnknownHostException e) { continue; }
            if (n == 16) six = true; else four = true;
        }
        return out;
    }

    /**
     * Ask the relay again for every letter it keeps for this line's inboxes: one that couldn't be taken a moment ago
     * (the app was still starting, say) comes again now instead of at the next reconnection. Kept letters already
     * taken were acknowledged, so only those still waiting come.
     */
    public void redeliver() {
        byte[] s;
        synchronized (lock) {
            if (!connected || claims.isEmpty()) return;
            s = SyncProtocol.concat(claims.toArray(new byte[0][]));
        }
        write('S', s);
    }
    public boolean isPresent(String inboxHex) { synchronized (lock) { return connected && Boolean.TRUE.equals(present.get(inboxHex)); } }

    /**
     * Which inboxes are mine (each entry: claim | post check, see Mailbox.interest) and whose I watch. Sent at once when
     * connected, and after every reconnect ("mine" first: the relay wants to know whose a line is before anything else).
     */
    public void setInterest(List<byte[]> myClaims, List<byte[]> watching) {
        final byte[] s = SyncProtocol.concat(myClaims.toArray(new byte[0][])), w = SyncProtocol.concat(watching.toArray(new byte[0][]));
        synchronized (lock) {
            claims = new ArrayList<>(myClaims);
            watches = new ArrayList<>(watching);
            if (!connected) return;
            present.clear();
        }
        write('S', s);
        write('W', w);
    }

    /**
     * Check the connection now (the network changed, or a while passed): reconnect at once if it's down, otherwise
     * ping the relay and drop the connection if no answer comes soon.
     */
    public void kick() { kick(false); }

    /**
     * quiet: the check is because nothing came for longer than the relay's pings should allow, so no answer now means
     * the network dropped the connection in silence (and pings should come more often).
     */
    public void kick(final boolean quiet) {
        final long before;
        synchronized (lock) {
            if (closed) return;
            if (!connected) { failures = 0; lock.notifyAll(); return; }
            before = framesHeard;
        }
        write('p', new byte[0]);
        Thread t = new Thread(() -> {
            long until = System.currentTimeMillis() + kickWaitMs;
            while (System.currentTimeMillis() < until && framesHeard == before) {
                try { Thread.sleep(250); } catch (InterruptedException e) { return; }
            }
            if (framesHeard == before) {
                if (quiet) diedInSilence();
                dropConnection();
            }
        }, "pup-relay-kick");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Send a sealed letter to an inbox: handed over now if its phone is connected, and kept for it if `keep`.
     * Returns what the relay did (NOW and/or KEPT, 0 when it refused). Throws if the line is down or no answer came.
     * Never call it on the UI thread.
     */
    public int post(byte[] inbox, byte[] pass, boolean keep, int slot, byte[] blob, long timeoutMs) throws IOException {
        final int[] result = {-1};
        final byte[] body = SyncProtocol.concat(inbox, pass, new byte[]{(byte) (keep ? 1 : 0), (byte) slot}, blob);
        synchronized (lock) { if (!connected) throw new IOException("relay line down"); }
        // The wait for the answer starts once the letter is out (2.20.5): a big one over a slow mobile connection can take
        // longer to send than the whole wait, and the line was then dropped as dead in the middle of sending it.
        final long[] sentAt = {0};
        try {
            writer.submit(() -> {
                synchronized (lock) {
                    if (!connected || out == null) { synchronized (result) { result[0] = -2; result.notifyAll(); } return; }
                    waitingK.add(result);
                }
                if (!send('M', body)) synchronized (result) { result[0] = -2; result.notifyAll(); }
                else synchronized (result) { sentAt[0] = System.currentTimeMillis(); result.notifyAll(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) { throw new IOException("closed"); }
        final long start = System.currentTimeMillis();
        final long sending = timeoutMs + body.length / SLOWEST_BYTES_PER_MS; // time to send it at a crawl, then the answer
        synchronized (result) {
            while (result[0] == -1) {
                long until = sentAt[0] > 0 ? sentAt[0] + timeoutMs : start + sending;
                long left = until - System.currentTimeMillis();
                if (left <= 0) break;
                try { result.wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (result[0] == -1) {
                // Nothing came back: the relay (or a router on the way) has most likely forgotten this connection while
                // this phone still thinks it's open (2.5.15). Start over, so the next try goes through a fresh one.
                dropConnection();
            }
            if (result[0] < 0) throw new IOException("no answer from the relay");
            return result[0];
        }
    }

    /** A very slow mobile connection still sends this much (8 KB a second); the wait for a letter allows for it. */
    static final int SLOWEST_BYTES_PER_MS = 8;

    /**
     * Before a letter (2.20.5): a line that has been quiet for quietMs may have been dropped by the network without a
     * word (mobile data does that), so ask the relay for a ping and wait up to waitMs. True when the line is alive; when
     * no answer comes the connection is dropped (the line connects again by itself) and it's false. A letter sent on a
     * dead connection used to wait 20 seconds for nothing first.
     */
    public boolean alive(long quietMs, long waitMs) {
        final long before;
        synchronized (lock) {
            if (!connected || closed) return false;
            if (System.currentTimeMillis() - lastHeard < quietMs) return true;
            before = framesHeard;
        }
        write('p', new byte[0]);
        long until = System.currentTimeMillis() + waitMs;
        while (framesHeard == before && System.currentTimeMillis() < until) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return isConnected(); }
        }
        if (framesHeard != before) return true;
        diedInSilence();
        dropConnection();
        return false;
    }

    /** Wait up to ms until the line is connected (true) or the time is up. Not on the UI thread. */
    public boolean awaitConnected(long ms) {
        long until = System.currentTimeMillis() + ms;
        synchronized (lock) {
            while (!connected && !closed) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return false;
                try { lock.wait(Math.min(left, 250)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            return connected;
        }
    }

    /**
     * The phone moved to another network (2.5.15): connect again right away, so the line goes over the new one. Pinging
     * the old connection isn't enough: one over mobile data can stay open after Wi-Fi came back (costing the mobile
     * radio's battery), and dies without a word when Android finally lets mobile data go. Quiet: nobody is told the line
     * was down for the moment it takes.
     */
    public void reconnect() {
        synchronized (lock) {
            if (closed) return;
            failures = 0;
            if (!connected) { lock.notifyAll(); return; }
            renewing = true;
        }
        pingsHeard = 0;
        dropConnection();
    }

    /** Tell the relay this letter arrived safely, so it stops keeping it. */
    public void ack(byte[] id) { write('A', id); }

    // ----------------------------------------------------------------- inside

    private void write(final int type, final byte[] body) {
        try { writer.execute(() -> send(type, body)); } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    /** Runs on the writer thread only. */
    private boolean send(int type, byte[] body) {
        OutputStream o;
        synchronized (lock) { o = connected ? out : null; }
        if (o == null) return false;
        try {
            int n = body.length;
            o.write(new byte[]{(byte) type, (byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
            o.write(body);
            o.flush();
            return true;
        } catch (IOException e) {
            dropConnection();
            return false;
        }
    }

    private void dropConnection() {
        Socket s;
        synchronized (lock) { s = socket; }
        if (s != null) RelayLink.close(s);
    }

    private void failWaiting() {
        for (int[] r : waitingK) synchronized (r) { r[0] = -2; r.notifyAll(); }
        waitingK.clear();
    }

    private void run() {
        while (true) {
            synchronized (lock) { if (closed) return; }
            String why = "";
            try {
                why = connectAndServe();
            } catch (IOException | RuntimeException e) {
                why = "";
            }
            boolean was;
            long wait;
            boolean renew = renewing;
            renewing = false;
            synchronized (lock) {
                was = connected;
                connected = false;
                if (socket != null) RelayLink.close(socket);
                socket = null; out = null;
                present.clear();
                failWaiting();
                if (closed) return;
                if (renew) {
                    // Only reconnecting to ask for longer pings: straight back, and nobody is told it was down.
                    failures = 0;
                    continue;
                }
                problem = why.isEmpty() ? "unreachable" : why;
                // A relay that said no (private, wrong key, full) won't change its mind in seconds: wait the
                // long step at once. A change of settings makes a new line, and kick() still tries again at once (2.15.0).
                if (refusal(why)) failures = Math.max(failures, BACKOFF_MS.length - 1);
                wait = jittered(BACKOFF_MS[Math.min(failures, BACKOFF_MS.length - 1)], JITTER.nextDouble());
                failures++;
            }
            if (was) handler.onState(this, false, why.isEmpty() ? "unreachable" : why);
            synchronized (lock) {
                long until = System.currentTimeMillis() + wait;
                while (!closed && failures > 0) {
                    long left = until - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { lock.wait(left); } catch (InterruptedException e) { if (closed) return; }
                }
                if (closed) return;
            }
        }
    }

    /** Connect, then read until the connection ends. Returns why it couldn't be used ("" for an ordinary drop). */
    private String connectAndServe() throws IOException {
        List<InetSocketAddress> list = targets.get();
        if (list == null || list.isEmpty()) return "no relay address";
        list = ordered(list);
        int want = list.get(0).isUnresolved() ? 0 : familyOf(list.get(0));
        boolean both = false;
        for (InetSocketAddress a : list) if (!a.isUnresolved() && familyOf(a) != want) both = true;
        Socket s = null;
        InetSocketAddress at = null;
        for (InetSocketAddress a : list) {
            if (a.isUnresolved()) continue;
            // While the other kind is still left to try, don't wait the whole time for this one (2.18.0).
            boolean otherLeft = both && familyOf(a) == want;
            try {
                s = RelayTransport.open(a, otherLeft ? Math.min(connectTimeoutMs, otherKindTimeoutMs) : connectTimeoutMs, true); // 2.8: plainly, or as web traffic
                at = a;
                break;
            } catch (IOException e) { /* next address */ }
            synchronized (lock) { if (closed) return ""; }
        }
        if (s == null) return "unreachable";
        final int fam = familyOf(at);
        if (both && fam != want) kindFailed(want); // the chosen kind couldn't even connect here
        // Until the relay has said hello on this kind, a failure counts against it (when there's another kind to use).
        final boolean judge = both;
        useFamily(fam);
        try { RelayKey.prove(s, at, 15_000); }
        catch (RelayKey.Refused e) { RelayTransport.worked(at, s); RelayLink.close(s); if (judge) kindFailed(fam); return e.reason == RelayKey.PRIVATE ? "private relay" : "wrong relay key"; }
        catch (IOException e) { RelayTransport.failed(at, s); RelayLink.close(s); if (judge) kindFailed(fam); throw e; }
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.setSoTimeout(20_000);
        OutputStream o = s.getOutputStream();
        synchronized (lock) {
            if (closed) { RelayLink.close(s); return ""; }
            socket = s;
        }
        final int ping = pingNow;
        pingsHeard = 0;
        try {
            o.write(SyncProtocol.concat(MAGIC, new byte[]{(byte) ping}));
            o.flush();
        } catch (IOException e) { if (judge) kindFailed(fam); throw e; }
        InputStream raw = s.getInputStream();
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw, 16 << 10));
        int first;
        try { first = in.read(); }
        catch (SocketTimeoutException e) { RelayTransport.failed(at, s); if (judge) kindFailed(fam); return "relay needs updating"; }
        catch (IOException e) { RelayTransport.failed(at, s); if (judge) kindFailed(fam); throw e; }
        if (first < 0) { RelayTransport.failed(at, s); if (judge) kindFailed(fam); return "relay needs updating"; } // a 2.4 relay doesn't know lines: it waits for a meeting and closes
        RelayTransport.worked(at, s);
        if (first == PupRelayCodes.NO) {
            int why = in.read();
            if (judge && (why == RelayKey.PRIVATE || why == RelayKey.WRONG_KEY)) kindFailed(fam); // another relay there (a full one is full on every address)
            return why == RelayKey.PRIVATE ? "private relay" : why == RelayKey.WRONG_KEY ? "wrong relay key" : "relay is full";
        }
        if (first != 'H') { if (judge) kindFailed(fam); return "not a Pup Tracker relay"; }
        int len = in.readInt();
        if (len < 1 || len > 64) { if (judge) kindFailed(fam); return "not a Pup Tracker relay"; }
        in.readFully(new byte[len]);
        NetMemory mem = memory;
        if (mem != null) mem.noteReachable(memoryKey(fam));
        // Silence longer than two pings means the connection is gone (a router forgot it): reconnect.
        // The relay pings at least every `ping` minutes (it looks every 15 s), so 90 s more is plenty (2.20.5: was two
        // whole pings plus a minute, which on mobile data left a dropped connection unnoticed for up to 51 minutes,
        // with letters for this phone waiting at the relay all that time).
        s.setSoTimeout((int) Math.min(Integer.MAX_VALUE, ping * 60_000L + 90_000));
        lastHeard = System.currentTimeMillis();
        final byte[] sClaims, wInboxes;
        synchronized (lock) {
            out = new java.io.BufferedOutputStream(o, 16 << 10);
            connected = true;
            connections++;
            failures = 0;
            problem = "";
            sClaims = SyncProtocol.concat(claims.toArray(new byte[0][]));
            wInboxes = SyncProtocol.concat(watches.toArray(new byte[0][]));
        }
        write('S', sClaims);
        write('W', wInboxes);
        handler.onState(this, true, "");
        while (true) {
            int type;
            try { type = in.read(); }
            catch (SocketTimeoutException e) { diedInSilence(); throw e; } // two pings missed: the connection was gone
            if (type < 0) return "";
            int len2 = in.readInt();
            if (len2 < 0 || len2 > MAX_FRAME) return "not a Pup Tracker relay";
            byte[] body = new byte[len2];
            in.readFully(body);
            lastHeard = System.currentTimeMillis();
            framesHeard++;
            switch (type) {
                case 'p':
                    write('q', new byte[0]);
                    handler.onPing(this);
                    // Pings this far apart get through here: ask for longer ones. The relay only hears the interval in
                    // the hello, so the line reconnects, right after a ping, when nothing else is on the way.
                    if (heardPing()) { renewing = true; return ""; }
                    // The other kind of address would do better on this network (or hasn't been tried here): switch, at
                    // the same quiet moment (2.18.0).
                    if (otherKindIsBetter()) { renewing = true; return ""; }
                    break;
                case 'q': break;
                case 'K': {
                    int[] r;
                    synchronized (lock) { r = waitingK.poll(); }
                    if (r != null) synchronized (r) { r[0] = len2 > 0 ? body[0] & 0xff : 0; r.notifyAll(); }
                    break;
                }
                case 'P': {
                    if (len2 != 33) break;
                    String inbox = hex(body, 0, 32);
                    boolean here = body[32] != 0;
                    synchronized (lock) { present.put(inbox, here); }
                    handler.onPresence(this, inbox, here);
                    break;
                }
                case 'D': {
                    if (len2 < 41) break;
                    handler.onLetter(this, hex(body, 0, 32), java.util.Arrays.copyOfRange(body, 32, 40), body[40] & 0xff,
                            java.util.Arrays.copyOfRange(body, 41, body.length));
                    break;
                }
                case 'I': {
                    List<InetSocketAddress> also = parseAlsoAt(body);
                    if (!also.isEmpty()) handler.onAlsoAt(this, also);
                    break;
                }
                default: break; // newer relays may say more
            }
        }
    }

    /** Why-strings from connectAndServe that mean the relay answered and said no (not that it couldn't be reached). */
    static boolean refusal(String why) {
        return "private relay".equals(why) || "wrong relay key".equals(why) || "relay is full".equals(why);
    }

    private static final java.util.Random JITTER = new java.util.Random();

    /** A wait made up to a fifth shorter or longer (r in [0,1)), so phones don't all come back the same second (2.15.0). */
    static long jittered(long ms, double r) { return Math.round(ms * (0.8 + 0.4 * r)); }

    public static String hex(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = off; i < off + len; i++) sb.append(String.format("%02x", b[i] & 0xff));
        return sb.toString();
    }

    public static byte[] unhex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** The relay's "no" byte (as in RelayLink). */
    private static final class PupRelayCodes { static final int NO = 'X'; }
}
