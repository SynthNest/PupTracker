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
    public int connectTimeoutMs = 8000;

    public RelayLine(String name, Targets targets, int pingMinutes, Handler handler) {
        this.name = name; this.targets = targets; this.pingMinutes = Math.max(1, Math.min(30, pingMinutes)); this.handler = handler;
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
    public String problem() { synchronized (lock) { return problem; } }
    public long lastHeard() { return lastHeard; }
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
    public void kick() {
        final long before;
        synchronized (lock) {
            if (closed) return;
            if (!connected) { failures = 0; lock.notifyAll(); return; }
            before = lastHeard;
        }
        write('p', new byte[0]);
        Thread t = new Thread(() -> {
            long until = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < until && lastHeard == before) {
                try { Thread.sleep(250); } catch (InterruptedException e) { return; }
            }
            if (lastHeard == before) dropConnection();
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
        try {
            writer.submit(() -> {
                synchronized (lock) {
                    if (!connected || out == null) { synchronized (result) { result[0] = -2; result.notifyAll(); } return; }
                    waitingK.add(result);
                }
                if (!send('M', body)) synchronized (result) { result[0] = -2; result.notifyAll(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) { throw new IOException("closed"); }
        long until = System.currentTimeMillis() + timeoutMs;
        synchronized (result) {
            while (result[0] == -1) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) break;
                try { result.wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (result[0] < 0) throw new IOException("no answer from the relay");
            return result[0];
        }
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
            synchronized (lock) {
                was = connected;
                connected = false;
                if (socket != null) RelayLink.close(socket);
                socket = null; out = null;
                present.clear();
                failWaiting();
                if (closed) return;
                problem = why.isEmpty() ? "unreachable" : why;
                wait = BACKOFF_MS[Math.min(failures, BACKOFF_MS.length - 1)];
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
        Socket s = null;
        for (InetSocketAddress a : list) {
            if (a.isUnresolved()) continue;
            Socket t = new Socket();
            try {
                t.connect(a, connectTimeoutMs);
                s = t;
                break;
            } catch (IOException e) {
                RelayLink.close(t);
            }
            synchronized (lock) { if (closed) return ""; }
        }
        if (s == null) return "unreachable";
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.setSoTimeout(20_000);
        OutputStream o = s.getOutputStream();
        synchronized (lock) {
            if (closed) { RelayLink.close(s); return ""; }
            socket = s;
        }
        o.write(SyncProtocol.concat(MAGIC, new byte[]{(byte) pingMinutes}));
        o.flush();
        InputStream raw = s.getInputStream();
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw, 16 << 10));
        int first;
        try { first = in.read(); }
        catch (SocketTimeoutException e) { return "relay needs updating"; }
        if (first < 0) return "relay needs updating"; // a 2.4 relay doesn't know lines: it waits for a meeting and closes
        if (first == PupRelayCodes.NO) return "relay is full";
        if (first != 'H') return "not a Pup Tracker relay";
        int len = in.readInt();
        if (len < 1 || len > 64) return "not a Pup Tracker relay";
        in.readFully(new byte[len]);
        // Silence longer than two pings means the connection is gone (a router forgot it): reconnect.
        s.setSoTimeout((int) Math.min(Integer.MAX_VALUE, pingMinutes * 60_000L * 2 + 60_000));
        lastHeard = System.currentTimeMillis();
        final byte[] sClaims, wInboxes;
        synchronized (lock) {
            out = new java.io.BufferedOutputStream(o, 16 << 10);
            connected = true;
            failures = 0;
            problem = "";
            sClaims = SyncProtocol.concat(claims.toArray(new byte[0][]));
            wInboxes = SyncProtocol.concat(watches.toArray(new byte[0][]));
        }
        write('S', sClaims);
        write('W', wInboxes);
        handler.onState(this, true, "");
        while (true) {
            int type = in.read();
            if (type < 0) return "";
            int len2 = in.readInt();
            if (len2 < 0 || len2 > MAX_FRAME) return "not a Pup Tracker relay";
            byte[] body = new byte[len2];
            in.readFully(body);
            lastHeard = System.currentTimeMillis();
            switch (type) {
                case 'p': write('q', new byte[0]); break;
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
                default: break; // newer relays may say more
            }
        }
    }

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
