package com.puptracker.app.sync;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A firewall punch over UDP, and a small reliable byte stream on top of it, so two paired phones can meet even where
 * the TCP punch in {@link RemoteLink} doesn't get through. Plain Java, unit tested on the JVM. Experimental (2.3).
 *
 * <p>Why UDP: carrier and home firewalls let a UDP reply back in after the phone itself sent something to that
 * address, which is how calls and games get through. Both phones send at the same moment (the same clock slots as the
 * TCP punch), so each one's outgoing packets open its own firewall for the other's.
 *
 * <p><b>Meeting</b> ("hello"): {@code 'H' | nonce(16) | echo(16) | HMAC-SHA256(key, "PUPU1" | 'H' | nonce | echo)[0..16]}.
 * Each phone sends its own fresh nonce, echoing the partner's nonce once it has heard it. A phone counts the meeting as
 * done when a valid hello echoes its own nonce: then packets got through both ways, and the partner holds the key.
 * A recorded hello can't be replayed, because it echoes an old nonce. Without the key nobody can make a hello at all;
 * this phone answers only valid ones.
 *
 * <p><b>Stream</b>: packets carry a connection id and a per-packet tag, both from a session key
 * {@code HMAC(key, "PUPU2" | lower nonce | higher nonce)}, so nothing can be slipped into the stream. On top runs the
 * same encrypted {@link SyncProtocol} as over TCP. Data: {@code 'D' | id(8) | seq(4) | flags(1) | data | tag(8)};
 * acknowledgements: {@code 'A' | id(8) | next expected seq(4) | which of the next 64 arrived(8) | tag(8)}.
 * Lost packets are sent again (timeout or three duplicate acknowledgements); the window grows while things go well
 * and halves on a loss. Closing sends a final packet so the other side reads the end of the stream.
 */
public final class UdpLink {
    /** Announced as "udp 47393" in a phone's places to say it speaks UDP; the port actually used is {@link #portFor}. */
    public static final int PORT = 47393;
    static final int PORT_BASE = 45000, PORT_SPAN = 2000;
    private static final byte[] PORT_LABEL = "PUPU3".getBytes(StandardCharsets.US_ASCII);
    public static final int MSS = 1100;           // fits a 1280-byte IPv6 packet with room to spare
    static final byte HELLO = 'H', DATA = 'D', ACK = 'A';
    static final int NONCE = 16, HELLO_TAG = 16, TAG = 8, ID = 8;
    static final int HELLO_LEN = 1 + NONCE + NONCE + HELLO_TAG;
    static final int DATA_HEAD = 1 + ID + 4 + 1;
    static final int ACK_LEN = 1 + ID + 4 + 8 + TAG;
    static final byte FLAG_FIN = 1;
    private static final byte[] HELLO_LABEL = "PUPU1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SESSION_LABEL = "PUPU2".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ZERO = new byte[NONCE];
    private static final long HELLO_EVERY_MS = 200;

    private UdpLink() {}

    /** Tests only: the share of stream packets to drop on purpose, to check that lost packets are sent again. */
    static volatile double testLoss;
    private static final java.util.Random LOSS = new java.util.Random(7);

    // ----------------------------------------------------------------- meeting

    static byte[] hello(byte[] key, byte[] mine, byte[] echo) throws GeneralSecurityException {
        byte[] e = echo == null ? ZERO : echo;
        byte[] tag = Arrays.copyOf(RemoteLink.hmac(key, HELLO_LABEL, new byte[]{HELLO}, mine, e), HELLO_TAG);
        return SyncProtocol.concat(new byte[]{HELLO}, mine, e, tag);
    }

    /** { nonce, echo } of a valid hello, or null. */
    static byte[][] readHello(byte[] key, byte[] buf, int off, int len) {
        if (len != HELLO_LEN || buf[off] != HELLO) return null;
        byte[] nonce = Arrays.copyOfRange(buf, off + 1, off + 1 + NONCE);
        byte[] echo = Arrays.copyOfRange(buf, off + 1 + NONCE, off + 1 + 2 * NONCE);
        byte[] tag = Arrays.copyOfRange(buf, off + 1 + 2 * NONCE, off + HELLO_LEN);
        try {
            byte[] want = Arrays.copyOf(RemoteLink.hmac(key, HELLO_LABEL, new byte[]{HELLO}, nonce, echo), HELLO_TAG);
            return MessageDigest.isEqual(want, tag) ? new byte[][]{nonce, echo} : null;
        } catch (GeneralSecurityException e) { return null; }
    }

    /**
     * The UDP port both phones of one pairing use, worked out from their shared key. Each pairing gets its own, so a
     * phone with several partners can meet them all in the same slot without their packets getting mixed up.
     */
    public static int portFor(byte[] key) {
        try {
            byte[] h = RemoteLink.hmac(key, PORT_LABEL);
            return PORT_BASE + (((h[0] & 0xff) << 8 | (h[1] & 0xff)) % PORT_SPAN);
        } catch (GeneralSecurityException e) { return PORT; }
    }

    /** A socket for meeting the partner, on the given port if it's free (any port otherwise). */
    public static DatagramSocket open(java.net.InetAddress local, int port) throws IOException {
        try { return new DatagramSocket(new InetSocketAddress(local, port)); }
        catch (IOException busy) { return new DatagramSocket(new InetSocketAddress(local, 0)); }
    }

    /**
     * Meet the partner: from each socket, send hellos to each target of the same kind (IPv6 to IPv6) until a hello
     * comes back that echoes ours, or time runs out. Returns the open stream, or null (then the sockets are closed).
     * The sockets belong to the returned {@link Conn}: all stay open, because the partner may have met us on another
     * of them, and the stream follows wherever the partner's signed packets come from.
     */
    public static Conn punch(final List<DatagramSocket> socks, List<InetSocketAddress> targets, final byte[] key, long deadline,
                             final AtomicBoolean stop, SecureRandom random) {
        final byte[] mine = new byte[NONCE];
        random.nextBytes(mine);
        final byte[][] theirs = new byte[1][];
        final LinkedBlockingQueue<Object[]> met = new LinkedBlockingQueue<>();
        final AtomicBoolean done = new AtomicBoolean();
        List<Thread> listeners = new ArrayList<>();
        for (final DatagramSocket s : socks) {
            Thread t = new Thread(() -> listen(s, key, mine, theirs, met, done, stop), "pup-udp-meet");
            t.setDaemon(true);
            listeners.add(t);
            t.start();
        }
        Object[] win = null;
        try {
            while (win == null && !stop.get()) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                byte[] echo;
                synchronized (theirs) { echo = theirs[0]; }
                byte[] h = hello(key, mine, echo);
                for (DatagramSocket s : socks) {
                    for (InetSocketAddress t : targets) {
                        if (s.getLocalAddress().getClass() != t.getAddress().getClass() && !s.getLocalAddress().isAnyLocalAddress()) continue;
                        try { s.send(new DatagramPacket(h, h.length, t)); } catch (IOException ignored) { }
                    }
                }
                win = met.poll(Math.min(left, HELLO_EVERY_MS), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (GeneralSecurityException e) {
            win = null;
        }
        done.set(true);
        for (Thread t : listeners) { try { t.join(1000); } catch (InterruptedException e) { break; } }
        if (win != null) {
            try {
                return new Conn(socks, (DatagramSocket) win[0], (InetSocketAddress) win[1], key, mine, (byte[]) win[2]);
            } catch (GeneralSecurityException ignored) { }
        }
        for (DatagramSocket s : socks) s.close();
        return null;
    }

    private static void listen(DatagramSocket s, byte[] key, byte[] mine, byte[][] theirs, LinkedBlockingQueue<Object[]> met,
                               AtomicBoolean done, AtomicBoolean stop) {
        byte[] buf = new byte[2048];
        try { s.setSoTimeout(100); } catch (IOException e) { return; }
        while (!done.get() && !stop.get()) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { s.receive(p); } catch (SocketTimeoutException e) { continue; } catch (IOException e) { return; }
            byte[][] h = readHello(key, p.getData(), p.getOffset(), p.getLength());
            if (h == null || Arrays.equals(h[0], mine)) continue; // not the partner, or our own packet came back
            synchronized (theirs) { theirs[0] = h[0]; }
            try {
                byte[] reply = hello(key, mine, h[0]);
                s.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
            } catch (IOException | GeneralSecurityException ignored) { }
            if (Arrays.equals(h[1], mine)) {
                met.offer(new Object[]{s, (InetSocketAddress) p.getSocketAddress(), h[0]});
                return;
            }
        }
    }

    // ----------------------------------------------------------------- the stream

    /** A reliable, ordered, two-way byte stream with the partner, over one UDP socket. */
    public static final class Conn implements java.io.Closeable {
        private final List<DatagramSocket> socks;
        private volatile DatagramSocket sock;          // the path in use: this socket, to the partner's address
        private volatile InetSocketAddress peer;
        private final byte[] key, mine, theirs;
        private final byte[] id;
        private final Mac mac;
        private final boolean follows;                 // the phone with the higher nonce follows the other's path

        // Sending (guarded by this)
        private final TreeMap<Integer, Seg> inflight = new TreeMap<>();
        private final java.io.ByteArrayOutputStream pending = new java.io.ByteArrayOutputStream();
        private long pendingSince;
        private int sndNext;
        private boolean finSent;
        private double cwnd = 16;
        private long srtt = -1, rttvar, rto = 600;
        private int lastAckSeen = -1, dupAcks;
        // Receiving (guarded by this)
        private final TreeMap<Integer, byte[]> early = new TreeMap<>();
        private final ArrayDeque<byte[]> readable = new ArrayDeque<>();
        private byte[] head;
        private int headPos;
        private int rcvNext;
        private boolean eof;
        // Both
        private IOException failure;
        private volatile boolean closed;
        private long lastHeard = System.currentTimeMillis(), lastSent = System.currentTimeMillis();
        private int readTimeoutMs = 30_000;

        static final int MAX_EARLY = 512, MAX_CWND = 256, MAX_TRIES = 12;
        static final long DEAD_MS = 30_000, KEEPALIVE_MS = 5_000, FLUSH_AFTER_MS = 15;
        private static final byte[] FIN = new byte[0];

        private static final class Seg {
            final int seq;
            final byte[] packet;
            long sentAt;
            int tries;
            Seg(int seq, byte[] packet) { this.seq = seq; this.packet = packet; }
        }

        Conn(List<DatagramSocket> socks, DatagramSocket sock, InetSocketAddress peer, byte[] key, byte[] mine, byte[] theirs)
                throws GeneralSecurityException {
            this.socks = new ArrayList<>(socks);
            this.sock = sock;
            this.peer = peer;
            this.key = key.clone();
            this.mine = mine;
            this.theirs = theirs;
            boolean mineFirst = RemoteLink.compareUnsigned(mine, theirs) < 0;
            this.follows = !mineFirst;
            byte[] sk = RemoteLink.hmac(key, SESSION_LABEL, mineFirst ? mine : theirs, mineFirst ? theirs : mine);
            this.id = Arrays.copyOf(sk, ID);
            this.mac = Mac.getInstance("HmacSHA256");
            this.mac.init(new SecretKeySpec(sk, "HmacSHA256"));
            for (final DatagramSocket s : this.socks) {
                Thread t = new Thread(() -> receive(s), "pup-udp-in");
                t.setDaemon(true);
                t.start();
            }
            Thread t = new Thread(this::ticking, "pup-udp");
            t.setDaemon(true);
            t.start();
        }

        public String remoteHost() { return peer.getAddress().getHostAddress(); }
        public InetSocketAddress remote() { return peer; }

        /** How long a read waits for data before giving up (like Socket.setSoTimeout). */
        public synchronized void setReadTimeout(int ms) { readTimeoutMs = ms; }

        public InputStream in() { return in; }
        public OutputStream out() { return out; }

        private final InputStream in = new InputStream() {
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                int n = read(b, 0, 1);
                return n < 0 ? -1 : b[0] & 0xff;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException { return Conn.this.read(b, off, len); }
            @Override public void close() throws IOException { Conn.this.close(); }
        };

        private final OutputStream out = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException { Conn.this.write(b, off, len); }
            @Override public void flush() throws IOException { Conn.this.flush(); }
            @Override public void close() throws IOException { Conn.this.close(); }
        };

        // --- reading

        private synchronized int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            long until = System.currentTimeMillis() + readTimeoutMs;
            while (head == null) {
                head = readable.poll();
                headPos = 0;
                if (head != null) break;
                if (eof) return -1;
                check();
                long left = until - System.currentTimeMillis();
                if (left <= 0) throw new SocketTimeoutException("read timed out");
                try { wait(Math.min(left, 500)); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            }
            int n = Math.min(len, head.length - headPos);
            System.arraycopy(head, headPos, b, off, n);
            headPos += n;
            if (headPos >= head.length) head = null;
            return n;
        }

        private void check() throws IOException {
            if (failure != null) throw failure;
            if (closed) throw new IOException("closed");
        }

        // --- writing

        private synchronized void write(byte[] b, int off, int len) throws IOException {
            check();
            if (finSent) throw new IOException("closed for writing");
            if (pending.size() == 0) pendingSince = System.currentTimeMillis();
            pending.write(b, off, len);
            while (pending.size() >= MSS) sendPending(MSS);
        }

        private synchronized void flush() throws IOException {
            check();
            while (pending.size() > 0) sendPending(MSS);
        }

        /** Send up to {@code max} bytes of what's waiting, once the window has room. */
        private void sendPending(int max) throws IOException {
            waitForRoom();
            byte[] all = pending.toByteArray();
            int n = Math.min(max, all.length);
            pending.reset();
            pending.write(all, n, all.length - n);
            pendingSince = System.currentTimeMillis();
            queue(Arrays.copyOf(all, n), false);
        }

        private void waitForRoom() throws IOException {
            long until = System.currentTimeMillis() + DEAD_MS;
            while (inflight.size() >= (int) cwnd) {
                check();
                long left = until - System.currentTimeMillis();
                if (left <= 0) throw new SocketTimeoutException("partner stopped acknowledging");
                try { wait(Math.min(left, 500)); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            }
        }

        private void queue(byte[] data, boolean fin) throws IOException {
            int seq = sndNext++;
            byte[] p = new byte[DATA_HEAD + data.length + TAG];
            p[0] = DATA;
            System.arraycopy(id, 0, p, 1, ID);
            putInt(p, 1 + ID, seq);
            p[1 + ID + 4] = fin ? FLAG_FIN : 0;
            System.arraycopy(data, 0, p, DATA_HEAD, data.length);
            seal(p);
            Seg s = new Seg(seq, p);
            inflight.put(seq, s);
            transmit(s);
        }

        private void transmit(Seg s) {
            s.sentAt = System.currentTimeMillis();
            s.tries++;
            send(s.packet);
        }

        private void send(byte[] p) {
            if (testLoss > 0 && LOSS.nextDouble() < testLoss) { lastSent = System.currentTimeMillis(); return; } // tests only
            try { sock.send(new DatagramPacket(p, p.length, peer)); lastSent = System.currentTimeMillis(); }
            catch (IOException ignored) { } // lost like any other packet: sent again later
        }

        /** Finish sending: what's waiting, then the end-of-stream mark; wait a little for it to arrive, then stop. */
        @Override public void close() {
            synchronized (this) {
                if (closed) return;
                try {
                    if (failure == null && !finSent) {
                        while (pending.size() > 0) sendPending(MSS);
                        queue(FIN, true);
                        finSent = true;
                        // If the partner already ended its side it has stopped listening: nothing will answer.
                        long until = System.currentTimeMillis() + (eof ? 0 : 3000);
                        while (!inflight.isEmpty() && failure == null && System.currentTimeMillis() < until) wait(100);
                    }
                } catch (IOException | InterruptedException ignored) {
                } finally {
                    closed = true;
                    notifyAll();
                }
            }
            for (DatagramSocket s : socks) s.close();
            java.util.Arrays.fill(key, (byte) 0);
        }

        // --- the loop: receive, acknowledge, resend, keep the path open

        private void receive(DatagramSocket s) {
            byte[] buf = new byte[2048];
            try { s.setSoTimeout(100); } catch (IOException e) { return; }
            while (!closed) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                    handle(s, p);
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    if (!closed && s == sock) fail(e);
                    return;
                }
            }
        }

        private void ticking() {
            while (!closed) {
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
                tick();
            }
        }

        private void handle(DatagramSocket s, DatagramPacket p) {
            byte[] b = p.getData();
            int off = p.getOffset(), len = p.getLength();
            if (len < 1) return;
            if (b[off] == HELLO) {
                // The partner hasn't heard our answer yet: answer again (from wherever it's sending).
                byte[][] h = readHello(key, b, off, len);
                if (h != null && Arrays.equals(h[0], theirs)) {
                    try { byte[] r = hello(key, mine, theirs); s.send(new DatagramPacket(r, r.length, p.getSocketAddress())); } catch (Exception ignored) { }
                }
                return;
            }
            byte[] pkt = Arrays.copyOfRange(b, off, off + len);
            if (!opened(pkt)) return; // only the partner can sign packets
            synchronized (this) {
                lastHeard = System.currentTimeMillis();
                boolean fresh = false;
                if (pkt[0] == DATA && len >= DATA_HEAD + TAG) fresh = onData(pkt);
                else if (pkt[0] == ACK && len == ACK_LEN) fresh = onAck(pkt);
                // The partner may have met us on another path (say IPv4 while we met on IPv6), or its address changed.
                // One phone keeps its path and the other follows the leader's newest packets, so they settle on one.
                // (Only new ones: an old packet sent again from elsewhere can't move the stream.)
                SocketAddress from = p.getSocketAddress();
                if (follows && fresh && (s != sock || !peer.equals(from)) && from instanceof InetSocketAddress) {
                    sock = s;
                    peer = (InetSocketAddress) from;
                }
            }
        }

        /** True if it carried something new. */
        private boolean onData(byte[] p) {
            int seq = getInt(p, 1 + ID);
            boolean fin = (p[1 + ID + 4] & FLAG_FIN) != 0;
            byte[] data = fin ? FIN : Arrays.copyOfRange(p, DATA_HEAD, p.length - TAG);
            boolean fresh = false;
            if (seq >= rcvNext && seq < rcvNext + MAX_EARLY && !early.containsKey(seq)) {
                fresh = true;
                if (seq == rcvNext) {
                    deliver(data);
                    rcvNext++;
                    byte[] next;
                    while ((next = early.remove(rcvNext)) != null) { deliver(next); rcvNext++; }
                } else {
                    early.put(seq, data);
                }
            }
            sendAck();
            return fresh;
        }

        private void deliver(byte[] data) {
            if (data == FIN) eof = true;
            else if (data.length > 0) readable.add(data);
            notifyAll();
        }

        private void sendAck() {
            byte[] p = new byte[ACK_LEN];
            p[0] = ACK;
            System.arraycopy(id, 0, p, 1, ID);
            putInt(p, 1 + ID, rcvNext);
            long bits = 0;
            for (Integer s : early.keySet()) {
                int i = s - rcvNext - 1;
                if (i >= 0 && i < 64) bits |= 1L << i;
            }
            for (int i = 0; i < 8; i++) p[1 + ID + 4 + i] = (byte) (bits >>> (56 - 8 * i));
            seal(p);
            send(p);
        }

        /** True if it acknowledged something new. */
        private boolean onAck(byte[] p) {
            int cum = getInt(p, 1 + ID);
            long bits = 0;
            for (int i = 0; i < 8; i++) bits = (bits << 8) | (p[1 + ID + 4 + i] & 0xff);
            long now = System.currentTimeMillis();
            int newly = 0;
            Iterator<Map.Entry<Integer, Seg>> it = inflight.entrySet().iterator();
            while (it.hasNext()) {
                Seg s = it.next().getValue();
                int i = s.seq - cum - 1;
                boolean acked = s.seq < cum || (i >= 0 && i < 64 && (bits & (1L << i)) != 0);
                if (!acked) continue;
                if (s.tries == 1) sampleRtt(now - s.sentAt); // only clean samples (Karn)
                it.remove();
                newly++;
            }
            if (newly > 0) {
                cwnd = Math.min(MAX_CWND, cwnd + (double) newly / Math.max(1, cwnd));
                dupAcks = 0;
            } else if (cum == lastAckSeen && bits != 0 && ++dupAcks == 3) {
                Seg s = inflight.get(cum); // three times "still missing this one": it was lost
                if (s != null) { transmit(s); cwnd = Math.max(4, cwnd / 2); }
            }
            lastAckSeen = cum;
            notifyAll();
            return newly > 0;
        }

        private void sampleRtt(long r) {
            if (srtt < 0) { srtt = r; rttvar = r / 2; }
            else { rttvar = (3 * rttvar + Math.abs(srtt - r)) / 4; srtt = (7 * srtt + r) / 8; }
            rto = Math.max(200, Math.min(4000, srtt + 4 * rttvar));
        }

        private synchronized void tick() {
            long now = System.currentTimeMillis();
            boolean lost = false;
            for (Seg s : inflight.values()) {
                if (now - s.sentAt < rto) continue;
                if (s.tries >= MAX_TRIES) { fail(new SocketTimeoutException("partner stopped answering")); return; }
                transmit(s);
                lost = true;
            }
            if (lost) { cwnd = Math.max(4, cwnd / 2); rto = Math.min(4000, rto * 2); }
            // A few bytes written without a flush: don't hold them back for long.
            if (pending.size() > 0 && now - pendingSince >= FLUSH_AFTER_MS && inflight.size() < (int) cwnd) {
                try { sendPending(MSS); } catch (IOException ignored) { }
            }
            if (now - lastSent >= KEEPALIVE_MS) sendAck(); // keeps the firewall open while one side is busy
            if (now - lastHeard >= DEAD_MS) fail(new SocketTimeoutException("partner went quiet"));
        }

        private synchronized void fail(IOException e) {
            if (failure == null) failure = e;
            notifyAll();
        }

        // --- per-packet tag

        private void seal(byte[] p) {
            byte[] t;
            synchronized (mac) { mac.update(p, 0, p.length - TAG); t = mac.doFinal(); }
            System.arraycopy(t, 0, p, p.length - TAG, TAG);
        }

        private boolean opened(byte[] p) {
            if (p.length < 1 + ID + TAG) return false;
            for (int i = 0; i < ID; i++) if (p[1 + i] != id[i]) return false;
            byte[] t;
            synchronized (mac) { mac.update(p, 0, p.length - TAG); t = mac.doFinal(); }
            return MessageDigest.isEqual(Arrays.copyOf(t, TAG), Arrays.copyOfRange(p, p.length - TAG, p.length));
        }
    }

    static void putInt(byte[] b, int at, int v) { b[at] = (byte) (v >>> 24); b[at + 1] = (byte) (v >>> 16); b[at + 2] = (byte) (v >>> 8); b[at + 3] = (byte) v; }
    static int getInt(byte[] b, int at) { return ((b[at] & 0xff) << 24) | ((b[at + 1] & 0xff) << 16) | ((b[at + 2] & 0xff) << 8) | (b[at + 3] & 0xff); }
}
