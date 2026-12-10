package com.puptracker.app.sync;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Internet sync between two phones that are already paired, without any server. Plain Java, unit tested on the JVM.
 *
 * <p>The phones still speak {@link SyncProtocol}; this class adds what an internet connection needs on top:
 * <ul>
 *   <li><b>Knock</b>: the connecting phone first proves it holds the shared key
 *       ('K' | nonce(16) | flags(1) | HMAC-SHA256(key, "PUPK1" | nonce | flags)). A phone reached from a public
 *       address sends nothing at all until a valid knock arrives, so a stranger scanning ports learns nothing.
 *       The answer ("PUPOK" | HMAC(key, "PUPK2" | nonce)) proves the other side holds the key too.</li>
 *   <li><b>Session</b>: after the knock, several requests (sync, proof files, addresses) share one connection.</li>
 *   <li><b>Addresses</b>: each phone tells its partner where it can be reached ({@link Info}), over an existing
 *       sync connection or as an encrypted connection code the couple sends each other themselves.</li>
 *   <li><b>Firewall punch</b>: both phones connect to each other at the same moment (TCP simultaneous open), which
 *       gets through the usual "replies only" firewalls on IPv6. Who sends and who answers is then agreed with knocks.</li>
 * </ul>
 */
public final class RemoteLink {
    public static final int PUNCH_PORT = 47393;
    public static final int KNOCK_LEN = 1 + SyncCrypto.NONCE_BYTES + 1 + 32;
    public static final int OK_LEN = 5 + 32;
    public static final byte FLAG_CLIENT = 1;
    public static final int MAX_EXCHANGES = 64;
    public static final String CODE_PREFIX = "PUPC1.";

    public static final int ROLE_NONE = 0, ROLE_CLIENT = 1, ROLE_HOST = 2;

    private static final byte[] KNOCK_LABEL = ascii("PUPK1");
    private static final byte[] OK_LABEL = ascii("PUPK2");
    private static final byte[] OK_MAGIC = ascii("PUPOK");
    private static final byte[] CODE_AAD = ascii("PUPC1");
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:]{2,39}$");
    private static final Pattern HOSTNAME = Pattern.compile("^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*$");

    private RemoteLink() {}

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    // ----------------------------------------------------------------- knock

    public static final class Knock {
        public final byte[] nonce;
        public final byte flags;
        Knock(byte[] nonce, byte flags) { this.nonce = nonce; this.flags = flags; }
        public boolean wantsClient() { return (flags & FLAG_CLIENT) != 0; }
    }

    static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    /** Knocks this phone sent lately, so it can tell when it has reached itself instead of the partner. */
    private static final ReplayCache OWN = new ReplayCache(256);

    /** True if this phone made this knock: the connection looped back to ourselves. */
    public static boolean isOwn(byte[] nonce) { return OWN.contains(nonce); }

    public static byte[] knock(byte[] key, byte flags, SecureRandom random) throws GeneralSecurityException {
        return knockWith(SyncProtocol.TYPE_KNOCK, KNOCK_LABEL, key, flags, random);
    }

    /** A knock for another purpose (a remote-pairing invite uses its own type, label and secret). */
    static byte[] knockWith(byte type, byte[] label, byte[] key, byte flags, SecureRandom random) throws GeneralSecurityException {
        byte[] nonce = SyncCrypto.randomBytes(random, SyncCrypto.NONCE_BYTES);
        OWN.add(nonce);
        byte[] f = new byte[]{flags};
        return SyncProtocol.concat(new byte[]{type}, nonce, f, hmac(key, label, nonce, f));
    }

    /** The knock in a frame, or null when it is malformed or made without the shared key. */
    public static Knock verifyKnock(byte[] key, byte[] frame) { return verifyWith(SyncProtocol.TYPE_KNOCK, KNOCK_LABEL, key, frame); }

    /** An invite knock made with this invite's secret, or null. */
    public static Knock verifyInviteKnock(byte[] secret, byte[] frame) { return verifyWith(SyncProtocol.TYPE_INVITE, RemotePair.JOIN_LABEL, secret, frame); }

    static Knock verifyWith(byte type, byte[] label, byte[] key, byte[] frame) {
        if (key == null || frame == null || frame.length != KNOCK_LEN || frame[0] != type) return null;
        byte[] nonce = Arrays.copyOfRange(frame, 1, 1 + SyncCrypto.NONCE_BYTES);
        byte[] f = new byte[]{frame[1 + SyncCrypto.NONCE_BYTES]};
        try {
            byte[] want = hmac(key, label, nonce, f);
            return MessageDigest.isEqual(want, Arrays.copyOfRange(frame, KNOCK_LEN - 32, KNOCK_LEN)) ? new Knock(nonce, f[0]) : null;
        } catch (GeneralSecurityException e) { return null; }
    }

    static byte[] knockOk(byte[] key, byte[] nonce) throws GeneralSecurityException { return okWith(OK_LABEL, key, nonce); }

    static byte[] okWith(byte[] label, byte[] key, byte[] nonce) throws GeneralSecurityException { return SyncProtocol.concat(OK_MAGIC, hmac(key, label, nonce)); }

    /** The answer to an invite knock: proves the inviting phone holds the invite's secret. */
    public static byte[] inviteOk(byte[] secret, byte[] nonce) throws GeneralSecurityException { return okWith(RemotePair.JOIN_OK_LABEL, secret, nonce); }

    static boolean verifyKnockOk(byte[] key, byte[] nonce, byte[] frame) { return verifyOk(OK_LABEL, key, nonce, frame); }

    static boolean verifyOk(byte[] label, byte[] key, byte[] nonce, byte[] frame) {
        if (frame == null || frame.length != OK_LEN) return false;
        try { return MessageDigest.isEqual(okWith(label, key, nonce), frame); } catch (GeneralSecurityException e) { return false; }
    }

    /** Remembers recent knock nonces so a recorded knock can't be played back. */
    public static final class ReplayCache {
        private final Map<String, Boolean> seen;
        public ReplayCache(final int max) {
            seen = new LinkedHashMap<String, Boolean>(16, 0.75f, false) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > max; }
            };
        }
        /** True the first time a nonce is seen. */
        public synchronized boolean add(byte[] nonce) { return seen.put(hex(nonce), Boolean.TRUE) == null; }
        public synchronized boolean contains(byte[] nonce) { return seen.containsKey(hex(nonce)); }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    /** Read one frame that must be exactly {@code len} bytes long, without trusting a bigger length. */
    public static byte[] readExact(InputStream in, int len) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int n;
        try { n = d.readInt(); } catch (EOFException e) { throw new SyncProtocol.ProtocolException("connection closed"); }
        if (n != len) throw new SyncProtocol.ProtocolException("unexpected frame");
        byte[] b = new byte[n];
        d.readFully(b);
        return b;
    }

    /** Read one small frame (at most {@code max} bytes). */
    static byte[] readSmall(InputStream in, int max) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int n;
        try { n = d.readInt(); } catch (EOFException e) { throw new SyncProtocol.ProtocolException("connection closed"); }
        if (n < 0 || n > max) throw new SyncProtocol.ProtocolException("unexpected frame");
        byte[] b = new byte[n];
        d.readFully(b);
        return b;
    }

    // ----------------------------------------------------------------- sessions

    /**
     * Connecting phone: knock, then wait for proof that the other side has the key. A phone reached on its local
     * network greets every connection first (the plain protocol's hello); that greeting is skipped here.
     */
    public static void openSession(InputStream in, OutputStream out, byte[] key, SecureRandom random) throws IOException, GeneralSecurityException {
        openWith(SyncProtocol.TYPE_KNOCK, KNOCK_LABEL, OK_LABEL, key, in, out, random);
    }

    /** Joining phone: knock with the invite's secret and check the inviting phone holds it too. */
    public static void openInvite(InputStream in, OutputStream out, byte[] secret, SecureRandom random) throws IOException, GeneralSecurityException {
        openWith(SyncProtocol.TYPE_INVITE, RemotePair.JOIN_LABEL, RemotePair.JOIN_OK_LABEL, secret, in, out, random);
    }

    private static void openWith(byte type, byte[] label, byte[] okLabel, byte[] key, InputStream in, OutputStream out, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] k = knockWith(type, label, key, FLAG_CLIENT, random);
        SyncProtocol.writeFrame(out, k);
        byte[] nonce = Arrays.copyOfRange(k, 1, 1 + SyncCrypto.NONCE_BYTES);
        byte[] f = readSmall(in, 64);
        if (f.length == SyncProtocol.MAGIC.length + SyncCrypto.NONCE_BYTES && Arrays.equals(Arrays.copyOf(f, SyncProtocol.MAGIC.length), SyncProtocol.MAGIC)) {
            f = readSmall(in, 64);
        }
        if (!verifyOk(okLabel, key, nonce, f)) throw new SyncProtocol.ProtocolException("partner didn't prove the key");
    }

    /** Answering phone, after a valid knock: confirm, then answer requests until the other side is done. */
    public static int serveSession(InputStream in, OutputStream out, byte[] key, byte[] knockNonce, SyncProtocol.Host host, SecureRandom random, int pbkdf2Iterations) throws Exception {
        SyncProtocol.writeFrame(out, knockOk(key, knockNonce));
        return serveLoop(in, out, host, random, pbkdf2Iterations);
    }

    /** Answer requests on one connection until it closes. Returns how many were answered. */
    public static int serveLoop(InputStream in, OutputStream out, SyncProtocol.Host host, SecureRandom random, int pbkdf2Iterations) {
        SyncProtocol.Host current = new SessionHost(host);
        int n = 0, fresh = 0;
        while (n < MAX_EXCHANGES && fresh <= 1) {
            try {
                SyncProtocol.Served s = SyncProtocol.serveOne(in, out, current, random, pbkdf2Iterations);
                if (s.next != null) { current = s.next; fresh++; } // 2.8: the rest of the session uses the fresh key
                else n++;
            }
            catch (Exception e) { break; } // the other phone is done (or gave up): either way, this session is over
        }
        return n;
    }

    /** Inside a session: no pairing, no second knock. */
    private static final class SessionHost implements SyncProtocol.Host {
        private final SyncProtocol.Host h;
        SessionHost(SyncProtocol.Host h) { this.h = h; }
        @Override public String pairingCode() { return null; }
        @Override public byte[] sharedKey() { return h.sharedKey(); }
        @Override public byte[][] sharedKeys() { return h.sharedKeys(); }
        @Override public void usePeer(int index) { h.usePeer(index); }
        @Override public void onPairingFailure() { }
        @Override public String onPaired(byte[] key, String clientInfoJson) throws Exception { throw new SyncProtocol.ProtocolException("not pairing"); }
        @Override public String onSync(String payloadJson) throws Exception { return h.onSync(payloadJson); }
        @Override public byte[] onMedia(String id) { return h.onMedia(id); }
        @Override public boolean onKnock(byte[] frame) { return false; }
        @Override public String onAddresses(String info) throws Exception { return h.onAddresses(info); }
        @Override public void onFresh() { h.onFresh(); }
    }

    /**
     * After a firewall punch both phones are equal: each knocks (saying whether it has something to send), checks the
     * other's knock, and they agree who asks and who answers. If both have something to send, the larger nonce asks;
     * the answering phone's data still goes across in its reply.
     */
    public static int negotiate(InputStream in, OutputStream out, byte[] key, boolean wantClient, ReplayCache replay, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] mine = knock(key, wantClient ? FLAG_CLIENT : 0, random);
        SyncProtocol.writeFrame(out, mine);
        Knock theirs = verifyKnock(key, readExact(in, KNOCK_LEN));
        if (theirs == null || (replay != null && !replay.add(theirs.nonce))) throw new SyncProtocol.ProtocolException("bad knock");
        byte[] myNonce = Arrays.copyOfRange(mine, 1, 1 + SyncCrypto.NONCE_BYTES);
        if (Arrays.equals(myNonce, theirs.nonce)) throw new SyncProtocol.ProtocolException("connected to ourselves");
        if (!wantClient && !theirs.wantsClient()) return ROLE_NONE;
        if (wantClient != theirs.wantsClient()) return wantClient ? ROLE_CLIENT : ROLE_HOST;
        return compareUnsigned(myNonce, theirs.nonce) > 0 ? ROLE_CLIENT : ROLE_HOST;
    }

    static int compareUnsigned(byte[] a, byte[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int x = a[i] & 0xff, y = b[i] & 0xff;
            if (x != y) return x - y;
        }
        return a.length - b.length;
    }

    // ----------------------------------------------------------------- firewall punch

    /**
     * TCP simultaneous open: from a fixed local address and port, keep connecting to the partner's punch port until it
     * works or time runs out. When both phones do this at the same moment, each one's outgoing attempt opens its own
     * firewall for the other's, and the two attempts meet as one connection. Returns null if it didn't happen.
     */
    public static Socket punch(InetAddress local, int localPort, InetAddress remote, int remotePort, long deadlineMs, AtomicBoolean stop) {
        while (!stop.get()) {
            long left = deadlineMs - System.currentTimeMillis();
            if (left < 300) return null;
            Socket s = new Socket();
            try {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(local, localPort));
                s.connect(new InetSocketAddress(remote, remotePort), (int) Math.min(left, 4000));
                if (stop.get()) { closeQuietly(s); return null; }
                return s;
            } catch (IOException e) {
                closeQuietly(s);
                try { Thread.sleep(250); } catch (InterruptedException ie) { return null; }
            }
        }
        return null;
    }

    static void closeQuietly(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    /** What a connection that opened must pass before it's used (say, the invite knock answered). */
    public interface Check { boolean ok(Socket s); }

    /**
     * Connect to every address at once and use the first connection that opens and passes {@code check} (2.5.7).
     * One after another, a network that silently drops the attempts (many mobile networks do) cost the whole timeout
     * per address, so a phone with four addresses took 20 s and missed the meeting slot that follows. Every other
     * connection is closed. Returns null when none works within about {@code timeoutMs}.
     */
    public static Socket connectFirst(List<InetSocketAddress> targets, int timeoutMs, Check check) {
        if (targets.isEmpty()) return null;
        final java.util.concurrent.LinkedBlockingQueue<Object> opened = new java.util.concurrent.LinkedBlockingQueue<>();
        final AtomicBoolean done = new AtomicBoolean();
        final Object none = new Object();
        for (final InetSocketAddress t : targets) {
            Thread th = new Thread(() -> {
                Socket s = new Socket();
                try { s.connect(t, timeoutMs); } catch (IOException e) { closeQuietly(s); s = null; }
                synchronized (opened) {
                    if (s != null && done.get()) { closeQuietly(s); s = null; }
                    opened.add(s != null ? s : none);
                }
            }, "pup-sync-connect");
            th.setDaemon(true);
            th.start();
        }
        Socket winner = null;
        try {
            long until = System.currentTimeMillis() + timeoutMs + 1000;
            for (int left = targets.size(); left > 0 && winner == null; left--) {
                long wait = until - System.currentTimeMillis();
                if (wait <= 0) break;
                Object o = opened.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (o == null) break;
                if (o == none) continue;
                Socket s = (Socket) o;
                if (check.ok(s)) winner = s; else closeQuietly(s);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (opened) {
                done.set(true);
                Object o;
                while ((o = opened.poll()) != null) if (o instanceof Socket && o != winner) closeQuietly((Socket) o);
            }
        }
        return winner;
    }

    // ----------------------------------------------------------------- addresses

    /** Where a phone can be reached from the internet. */
    public static final class Info {
        public int port;
        public int punchPort = PUNCH_PORT;
        public int udpPort;                 // 0: the phone can't meet over UDP (before 2.3)
        public final List<String> addrs = new ArrayList<>();
        public final List<String> relays = new ArrayList<>(); // relay computers this phone uses (2.4), "host:port"
        /** Keys of those relays this phone knows (2.7): "host:port" → 16-character code. Older phones ignore them. */
        public final java.util.Map<String, String> relayKeys = new java.util.TreeMap<>();
        /**
         * Which of those relays the partner may tell its other partners about (2.12): the sender's own relays, when its
         * person allows that. A relay without this may only be used between these two phones. Older phones ignore it.
         */
        public final List<String> shareable = new ArrayList<>();
        public String endpoint = "";
        public long at;
        /** The phone opens fresh session keys (2.8, SyncProtocol.TYPE_FRESH). Older phones ignore the line. */
        public boolean fresh = true;

        /** Same places, ignoring when it was written. */
        public boolean samePlaces(Info o) {
            return o != null && port == o.port && punchPort == o.punchPort && udpPort == o.udpPort && addrs.equals(o.addrs) && relays.equals(o.relays) && relayKeys.equals(o.relayKeys) && shareable.equals(o.shareable) && endpoint.equals(o.endpoint);
        }
        /** Nothing to reach this phone by: no address, no public address, no relay. */
        public boolean isEmpty() { return addrs.isEmpty() && endpoint.isEmpty() && relays.isEmpty(); }
    }

    public static String format(Info i) {
        StringBuilder sb = new StringBuilder("PUPA1\n");
        sb.append("port ").append(i.port).append('\n');
        sb.append("punch ").append(i.punchPort).append('\n');
        if (i.udpPort > 0) sb.append("udp ").append(i.udpPort).append('\n');
        for (String a : i.addrs) sb.append("addr ").append(a).append('\n');
        if (!i.endpoint.isEmpty()) sb.append("endpoint ").append(i.endpoint).append('\n');
        for (String r : i.relays) sb.append("relay ").append(r).append('\n');
        for (java.util.Map.Entry<String, String> e : i.relayKeys.entrySet()) {
            if (i.relays.contains(e.getKey())) sb.append("relaykey ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        }
        for (String r : i.shareable) if (i.relays.contains(r)) sb.append("relayshare ").append(r).append('\n');
        if (i.fresh) sb.append("fresh 1\n");
        sb.append("at ").append(i.at).append('\n');
        return sb.toString();
    }

    /**
     * Parse what the partner sent. Only IP literals and a well-formed host name are kept, so nothing in it can make
     * this phone look up or contact anything else. Private addresses are dropped unless {@code allowPrivate}.
     */
    public static Info parse(String text, boolean allowPrivate) {
        if (text == null || text.length() > 2000 || !text.startsWith("PUPA1\n")) return null;
        Info i = new Info();
        i.port = 0;
        i.fresh = false;
        for (String line : text.split("\n")) {
            int sp = line.indexOf(' ');
            if (sp < 0) continue;
            String k = line.substring(0, sp), v = line.substring(sp + 1).trim();
            try {
                switch (k) {
                    case "port": i.port = Integer.parseInt(v); break;
                    case "punch": i.punchPort = Integer.parseInt(v); break;
                    case "udp": { int u = Integer.parseInt(v); i.udpPort = u >= 1024 && u <= 65535 ? u : 0; break; }
                    case "addr": {
                        InetAddress a = literal(v);
                        if (a != null && (isGlobal(a) || (allowPrivate && !a.isLoopbackAddress())) && i.addrs.size() < 8 && !i.addrs.contains(a.getHostAddress())) i.addrs.add(a.getHostAddress());
                        break;
                    }
                    case "endpoint": if (parseEndpoint(v, 1) != null) i.endpoint = v; break;
                    case "relay": { String r = relayAddress(v); if (r != null && i.relays.size() < MAX_RELAYS && !i.relays.contains(r)) i.relays.add(r); break; }
                    case "relaykey": { // 2.7: "relaykey host:port CODE"
                        int sp2 = v.lastIndexOf(' ');
                        String r = sp2 > 0 ? relayAddress(v.substring(0, sp2)) : null, c = sp2 > 0 ? RelayKey.normalize(v.substring(sp2 + 1)) : null;
                        if (r != null && c != null && i.relayKeys.size() < MAX_RELAYS) i.relayKeys.put(r, c);
                        break;
                    }
                    case "relayshare": { String r = relayAddress(v); if (r != null && i.shareable.size() < MAX_RELAYS && !i.shareable.contains(r)) i.shareable.add(r); break; }
                    case "fresh": i.fresh = "1".equals(v); break;
                    case "at": i.at = Long.parseLong(v); break;
                    default: break;
                }
            } catch (NumberFormatException ignored) { }
        }
        if (i.port < 1024 || i.port > 65535 || i.punchPort < 1024 || i.punchPort > 65535) return null;
        i.shareable.retainAll(i.relays);
        return i;
    }

    public static final int MAX_RELAYS = 3;

    /** A relay's address written one way ("host:port" or "[v6]:port", default port filled in), or null when malformed. */
    public static String relayAddress(String v) {
        String[] hp = parseEndpoint(v, RelayLink.DEFAULT_PORT);
        if (hp == null) return null;
        return (hp[0].indexOf(':') >= 0 ? "[" + hp[0] + "]" : hp[0].toLowerCase(Locale.ROOT)) + ":" + hp[1];
    }

    /** An IP literal (never a DNS lookup), or null. */
    public static InetAddress literal(String s) {
        if (s == null) return null;
        s = s.trim();
        if (!IPV4.matcher(s).matches() && !(IPV6.matcher(s).matches() && s.indexOf(':') >= 0)) return null;
        try { return InetAddress.getByName(s); } catch (IOException e) { return null; }
    }

    /**
     * "host", "host:port", "[v6]:port" or a bare IPv6 address → {host, port}; null when malformed.
     * The host is a host name or an IP literal.
     */
    public static String[] parseEndpoint(String v, int defaultPort) {
        if (v == null) return null;
        v = v.trim();
        if (v.isEmpty() || v.length() > 260) return null;
        String host, port = null;
        if (v.startsWith("[")) {
            int end = v.indexOf(']');
            if (end < 0) return null;
            host = v.substring(1, end);
            String rest = v.substring(end + 1);
            if (!rest.isEmpty()) { if (!rest.startsWith(":")) return null; port = rest.substring(1); }
            if (literal(host) == null || !(literal(host) instanceof Inet6Address)) return null;
        } else if (v.indexOf(':') != v.lastIndexOf(':')) {
            host = v; // bare IPv6
            if (literal(host) == null) return null;
        } else {
            int c = v.indexOf(':');
            host = c < 0 ? v : v.substring(0, c);
            if (c >= 0) port = v.substring(c + 1);
            if (!IPV4.matcher(host).matches() && !HOSTNAME.matcher(host).matches()) return null;
            if (host.matches("^[0-9.]+$") && !IPV4.matcher(host).matches()) return null;
        }
        int p = defaultPort;
        if (port != null) {
            if (!port.matches("^\\d{1,5}$")) return null;
            p = Integer.parseInt(port);
        }
        if (p < 1 || p > 65535) return null;
        return new String[]{host, String.valueOf(p)};
    }

    /** A public internet address (not local, private, carrier-internal, loopback or special-purpose). */
    public static boolean isGlobal(InetAddress a) {
        if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress() || a.isAnyLocalAddress()) return false;
        byte[] b = a.getAddress();
        if (a instanceof Inet6Address) return (b[0] & 0xe0) == 0x20; // 2000::/3, the global unicast range
        if (!(a instanceof Inet4Address)) return false;
        int x = b[0] & 0xff, y = b[1] & 0xff, z = b[2] & 0xff;
        if (x == 0 || x >= 224) return false;
        if (x == 100 && (y & 0xc0) == 64) return false;          // 100.64/10 carrier-grade NAT
        if (x == 192 && y == 0 && (z == 0 || z == 2)) return false; // 192.0.0/24 (incl. 464XLAT), 192.0.2/24
        if (x == 198 && (y == 18 || y == 19 || y == 51)) return false;
        if (x == 203 && y == 0 && z == 113) return false;
        return true;
    }

    // ----------------------------------------------------------------- connection code

    /** This phone's addresses, encrypted with the pair's key, as text the couple can send each other. */
    public static String encodeCode(byte[] key, String infoText, SecureRandom random) throws GeneralSecurityException {
        return CODE_PREFIX + b64(SyncCrypto.encrypt(key, infoText.getBytes(StandardCharsets.UTF_8), CODE_AAD, random));
    }

    /** The addresses inside a pasted message (the code can be anywhere in it), or null. */
    public static String decodeCode(byte[] key, String text) {
        if (text == null) return null;
        int at = text.indexOf(CODE_PREFIX);
        if (at < 0) return null;
        int end = at + CODE_PREFIX.length();
        while (end < text.length() && isB64(text.charAt(end))) end++;
        byte[] blob = unb64(text.substring(at + CODE_PREFIX.length(), end));
        if (blob == null) return null;
        try { return new String(SyncCrypto.decrypt(key, blob, CODE_AAD), StandardCharsets.UTF_8); }
        catch (GeneralSecurityException e) { return null; }
    }

    private static final String B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private static boolean isB64(char c) { return B64.indexOf(c) >= 0; }

    static String b64(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (; i + 2 < b.length; i += 3) {
            int v = ((b[i] & 0xff) << 16) | ((b[i + 1] & 0xff) << 8) | (b[i + 2] & 0xff);
            sb.append(B64.charAt(v >> 18)).append(B64.charAt((v >> 12) & 63)).append(B64.charAt((v >> 6) & 63)).append(B64.charAt(v & 63));
        }
        if (b.length - i == 1) {
            int v = (b[i] & 0xff) << 16;
            sb.append(B64.charAt(v >> 18)).append(B64.charAt((v >> 12) & 63));
        } else if (b.length - i == 2) {
            int v = ((b[i] & 0xff) << 16) | ((b[i + 1] & 0xff) << 8);
            sb.append(B64.charAt(v >> 18)).append(B64.charAt((v >> 12) & 63)).append(B64.charAt((v >> 6) & 63));
        }
        return sb.toString();
    }

    static byte[] unb64(String s) {
        if (s.length() % 4 == 1 || s.length() > 4000) return null;
        byte[] out = new byte[s.length() * 3 / 4];
        int o = 0, buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            int v = B64.indexOf(s.charAt(i));
            if (v < 0) return null;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) { bits -= 8; out[o++] = (byte) (buf >> bits); buf &= (1 << bits) - 1; }
        }
        return Arrays.copyOf(out, o);
    }
}
