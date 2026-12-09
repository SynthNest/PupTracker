package com.puptracker.app.sync;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Wire protocol between two paired phones on the same network. Plain Java, unit tested on the JVM.
 *
 * <pre>
 * host  → client : HELLO   = "PUP1" | nonce(16)
 * client → host  : REQUEST = type('P' pair | 'S' sync | 'M' media) | AES-GCM(key, body, aad = "PUP1" | type | nonce)
 * host  → client : REPLY   = type | AES-GCM(key, body, aad = "PUP1R" | type | nonce)
 * </pre>
 *
 * For pairing the key is derived from the one-time code and the host's fresh nonce; the reply carries
 * a new random 256-bit shared key. For sync the shared key is used. A media request asks for one proof
 * file by id; the reply is its bytes, or empty when this phone doesn't have it. Every frame is length-prefixed
 * and size-limited. Any failure simply closes the connection without revealing why.
 *
 * <p><b>Fresh keys (2.8).</b> Between phones that both have 2.8, a connection starts with a fresh-key request:
 * <pre>
 * client → host : 'E' | AES-GCM(key, clientEphemeral, aad = "PUP1" | 'E' | nonce)
 * host  → client: 'E' | AES-GCM(key, hostEphemeral,   aad = "PUP1R" | 'E' | nonce)
 * both: session = HMAC(key, "PUPFRESH1" | nonce | len|clientEphemeral | len|hostEphemeral | ECDH(ephemerals))
 * </pre>
 * Everything else on that connection uses the session key instead of the pairing key. This is the Noise protocol's
 * NNpsk0 idea (a fresh key exchange on every connection, mixed with the shared key): the ephemeral keys are thrown
 * away afterwards, so recorded traffic stays unreadable even if a phone's pairing key is stolen later (forward
 * secrecy), and both phones add their own randomness, so nothing old can be played back to either of them. Older
 * phones never get this request (see LanSync.useFresh), and every phone still answers the older requests.
 */
public final class SyncProtocol {
    public static final byte[] MAGIC = "PUP1".getBytes(StandardCharsets.US_ASCII);
    public static final byte TYPE_PAIR = 'P';
    public static final byte TYPE_SYNC = 'S';
    public static final byte TYPE_MEDIA = 'M';
    /** Where each phone can be reached from the internet (see {@link RemoteLink.Info}). */
    public static final byte TYPE_ADDR = 'A';
    /** Opens an internet session (see {@link RemoteLink}); sent instead of a request. */
    public static final byte TYPE_KNOCK = 'K';
    /** Opens a remote pairing with an invite's secret (see {@link RemotePair}); sent instead of a request. */
    public static final byte TYPE_INVITE = 'J';
    /** Starts a fresh session key for the rest of the connection (2.8, see above). */
    public static final byte TYPE_FRESH = 'E';
    /** Location sharing (2.11): a small JSON question ("where are you?") answered at once. Older phones refuse it. */
    public static final byte TYPE_LOCATION = 'L';
    public static final int MAX_LOCATION_JSON = 4096;
    private static final byte[] FRESH_LABEL = "PUPFRESH1".getBytes(StandardCharsets.US_ASCII);
    public static final int MAX_FRAME = 16 * 1024 * 1024;

    private SyncProtocol() {}

    /** Callbacks the hosting phone supplies. */
    public interface Host {
        /** The active one-time pairing code, or null when not pairing. */
        String pairingCode();
        /** Shared key with the paired partner, or null when not paired. */
        byte[] sharedKey();
        /** Every paired partner's key (null entries are skipped); a request is opened with whichever fits. */
        default byte[][] sharedKeys() { byte[] k = sharedKey(); return k == null ? new byte[0][] : new byte[][]{k}; }
        /** The key at this index in sharedKeys() opened the request: this connection is with that partner. */
        default void usePeer(int index) { }
        /** A wrong code was tried (used to limit guesses). */
        void onPairingFailure();
        /** Pairing succeeded: persist the key and peer; return this phone's public info JSON. */
        String onPaired(byte[] key, String clientInfoJson) throws Exception;
        /** The partner sent its data: merge and return our merged payload JSON. */
        String onSync(String payloadJson) throws Exception;
        /** The partner asks for a proof photo or recording: its bytes, or null when we don't have it. */
        byte[] onMedia(String id);
        /** The partner asks where this phone is (2.11): the answer JSON, or null to refuse. */
        default String onLocation(String json) { return null; }
        /** A knock frame arrived instead of a request: true if it is valid and an internet session should follow. */
        default boolean onKnock(byte[] frame) { return false; }
        /** An invite knock arrived instead of a request: true if it is valid and a remote pairing should follow. */
        default boolean onInviteKnock(byte[] frame) { return false; }
        /** The partner sent where it can be reached: store it and return where we can be reached. */
        default String onAddresses(String info) throws Exception { throw new ProtocolException("unknown request"); }
        /** The partner opened a fresh session key (2.8), so its phone understands them. */
        default void onFresh() { }
    }

    /** The rest of a connection after a fresh-key request: only the session key, and no second fresh key, pairing or knock. */
    private static final class SessionKeyHost implements Host {
        private final Host h;
        private final byte[] session;
        SessionKeyHost(Host h, byte[] session) { this.h = h; this.session = session; }
        @Override public String pairingCode() { return null; }
        @Override public byte[] sharedKey() { return session; }
        @Override public byte[][] sharedKeys() { return new byte[][]{session}; }
        @Override public void onPairingFailure() { }
        @Override public String onPaired(byte[] key, String clientInfoJson) throws Exception { throw new ProtocolException("not pairing"); }
        @Override public String onSync(String payloadJson) throws Exception { return h.onSync(payloadJson); }
        @Override public byte[] onMedia(String id) { return h.onMedia(id); }
        @Override public String onLocation(String json) { return h.onLocation(json); }
        @Override public String onAddresses(String info) throws Exception { return h.onAddresses(info); }
    }

    /** What one served request left behind: a valid knock, or the host to use for the rest of the connection. */
    public static final class Served {
        public final boolean knocked;
        public final Host next;
        Served(boolean knocked, Host next) { this.knocked = knocked; this.next = next; }
    }

    public static final class PairResult {
        public final byte[] key;
        public final String hostInfoJson;
        PairResult(byte[] key, String hostInfoJson) { this.key = key; this.hostInfoJson = hostInfoJson; }
    }

    public static final class ProtocolException extends IOException {
        public ProtocolException(String m) { super(m); }
    }

    // ----------------------------------------------------------------- framing

    public static void writeFrame(OutputStream out, byte[] data) throws IOException {
        if (data.length > MAX_FRAME) throw new ProtocolException("frame too large");
        DataOutputStream d = new DataOutputStream(out);
        d.writeInt(data.length);
        d.write(data);
        d.flush();
    }

    public static byte[] readFrame(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int len;
        try { len = d.readInt(); } catch (EOFException e) { throw new ProtocolException("connection closed"); }
        if (len < 0 || len > MAX_FRAME) throw new ProtocolException("bad frame length");
        byte[] b = new byte[len];
        d.readFully(b);
        return b;
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    static byte[] requestAad(byte type, byte[] nonce) { return concat(MAGIC, new byte[]{type}, nonce); }
    static byte[] replyAad(byte type, byte[] nonce) { return concat(MAGIC, new byte[]{'R', type}, nonce); }

    private static byte[] typed(byte type, byte[] blob) { return concat(new byte[]{type}, blob); }

    // ----------------------------------------------------------------- host side

    /**
     * Serve one request. Returns normally on success, throws on any failure. Returns true when the request was a valid
     * knock: the caller then continues the connection as an internet session.
     */
    public static boolean serve(InputStream in, OutputStream out, Host host, SecureRandom random, int pbkdf2Iterations) throws Exception {
        Served s = serveOne(in, out, host, random, pbkdf2Iterations);
        // After a fresh key, the request it was opened for follows on the same connection.
        return s.next != null ? serveOne(in, out, s.next, random, pbkdf2Iterations).knocked : s.knocked;
    }

    /** Serve one request. A fresh-key request returns the host for the rest of the connection in {@link Served#next}. */
    public static Served serveOne(InputStream in, OutputStream out, Host host, SecureRandom random, int pbkdf2Iterations) throws Exception {
        byte[] nonce = SyncCrypto.randomBytes(random, SyncCrypto.NONCE_BYTES);
        writeFrame(out, concat(MAGIC, nonce));
        byte[] req = readFrame(in);
        if (req.length < 1) throw new ProtocolException("empty request");
        byte type = req[0];
        byte[] blob = Arrays.copyOfRange(req, 1, req.length);

        if (type == TYPE_PAIR) {
            String code = host.pairingCode();
            if (code == null) throw new ProtocolException("not pairing");
            byte[] pairKey = SyncCrypto.deriveKey(code, nonce, pbkdf2Iterations);
            byte[] info;
            try {
                info = SyncCrypto.decrypt(pairKey, blob, requestAad(type, nonce));
            } catch (GeneralSecurityException e) {
                host.onPairingFailure();
                throw new ProtocolException("wrong code");
            }
            byte[] shared = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
            String hostInfo = host.onPaired(shared.clone(), new String(info, StandardCharsets.UTF_8));
            byte[] body = concat(shared, hostInfo.getBytes(StandardCharsets.UTF_8));
            writeFrame(out, typed(type, SyncCrypto.encrypt(pairKey, body, replyAad(type, nonce), random)));
            SyncCrypto.wipe(shared);
            SyncCrypto.wipe(pairKey);
        } else if (type == TYPE_SYNC) {
            byte[][] opened = open(host, blob, requestAad(type, nonce));
            byte[] key = opened[0], payload = opened[1];
            String reply = host.onSync(new String(payload, StandardCharsets.UTF_8));
            writeFrame(out, typed(type, SyncCrypto.encrypt(key, reply.getBytes(StandardCharsets.UTF_8), replyAad(type, nonce), random)));
        } else if (type == TYPE_MEDIA) {
            byte[][] opened = open(host, blob, requestAad(type, nonce));
            byte[] key = opened[0];
            String id = new String(opened[1], StandardCharsets.UTF_8);
            if (!ProofFiles.validId(id)) throw new ProtocolException("bad media id");
            byte[] data = host.onMedia(id);
            if (data == null || data.length > MAX_FRAME - 64) data = new byte[0];
            writeFrame(out, typed(type, SyncCrypto.encrypt(key, data, replyAad(type, nonce), random)));
        } else if (type == TYPE_ADDR) {
            byte[][] opened = open(host, blob, requestAad(type, nonce));
            byte[] key = opened[0];
            String info = new String(opened[1], StandardCharsets.UTF_8);
            String mine = host.onAddresses(info);
            writeFrame(out, typed(type, SyncCrypto.encrypt(key, (mine == null ? "" : mine).getBytes(StandardCharsets.UTF_8), replyAad(type, nonce), random)));
        } else if (type == TYPE_FRESH && !(host instanceof SessionKeyHost)) {
            byte[][] opened = open(host, blob, requestAad(type, nonce));
            byte[] key = opened[0], theirs = opened[1];
            java.security.KeyPair mine = RemotePair.newKeyPair();
            byte[] myPub = mine.getPublic().getEncoded();
            byte[] session = freshSession(key, nonce, theirs, myPub, RemotePair.agree(mine, theirs));
            writeFrame(out, typed(type, SyncCrypto.encrypt(key, myPub, replyAad(type, nonce), random)));
            host.onFresh();
            return new Served(false, new SessionKeyHost(host, session));
        } else if (type == TYPE_LOCATION) {
            byte[][] opened = open(host, blob, requestAad(type, nonce));
            if (opened[1].length > MAX_LOCATION_JSON) throw new ProtocolException("too big");
            String answer = host.onLocation(new String(opened[1], StandardCharsets.UTF_8));
            if (answer == null) throw new ProtocolException("no location");
            writeFrame(out, typed(type, SyncCrypto.encrypt(opened[0], answer.getBytes(StandardCharsets.UTF_8), replyAad(type, nonce), random)));
        } else if (type == TYPE_KNOCK) {
            if (host.onKnock(req)) return new Served(true, null);
            throw new ProtocolException("bad knock");
        } else if (type == TYPE_INVITE) {
            if (host.onInviteKnock(req)) return new Served(true, null);
            throw new ProtocolException("bad invite");
        } else {
            throw new ProtocolException("unknown request");
        }
        return new Served(false, null);
    }

    private static byte[] len2(byte[] b) { return new byte[]{(byte) (b.length >> 8), (byte) b.length}; }

    static byte[] freshSession(byte[] key, byte[] nonce, byte[] clientPub, byte[] hostPub, byte[] z) throws GeneralSecurityException {
        try { return RemoteLink.hmac(key, FRESH_LABEL, nonce, len2(clientPub), clientPub, len2(hostPub), hostPub, z); }
        finally { SyncCrypto.wipe(z); }
    }

    /** Decrypt a request with whichever partner's key fits; tell the host which. Returns { key, plaintext }. */
    private static byte[][] open(Host host, byte[] blob, byte[] aad) throws ProtocolException {
        byte[][] keys = host.sharedKeys();
        if (keys == null || keys.length == 0) throw new ProtocolException("not paired");
        byte[][] found = null;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i] == null) continue;
            if (found == null) {
                try {
                    byte[] plain = SyncCrypto.decrypt(keys[i], blob, aad);
                    found = new byte[][]{keys[i], plain};
                    host.usePeer(i);
                    continue;
                } catch (GeneralSecurityException e) { /* not this partner */ }
            }
        }
        if (found == null) throw new ProtocolException("not from a partner");
        return found;
    }

    // ----------------------------------------------------------------- client side

    private static byte[] readHello(InputStream in) throws IOException {
        byte[] hello = readFrame(in);
        if (hello.length != MAGIC.length + SyncCrypto.NONCE_BYTES || !Arrays.equals(Arrays.copyOf(hello, MAGIC.length), MAGIC)) {
            throw new ProtocolException("not a Pup Tracker device");
        }
        return Arrays.copyOfRange(hello, MAGIC.length, hello.length);
    }

    private static byte[] readReply(InputStream in, byte type, byte[] key, byte[] nonce) throws IOException, GeneralSecurityException {
        byte[] rep = readFrame(in);
        if (rep.length < 1 || rep[0] != type) throw new ProtocolException("unexpected reply");
        return SyncCrypto.decrypt(key, Arrays.copyOfRange(rep, 1, rep.length), replyAad(type, nonce));
    }

    public static PairResult pair(InputStream in, OutputStream out, String code, String myInfoJson, SecureRandom random, int pbkdf2Iterations) throws IOException, GeneralSecurityException {
        byte[] nonce = readHello(in);
        byte[] pairKey = SyncCrypto.deriveKey(code, nonce, pbkdf2Iterations);
        try {
            byte[] blob = SyncCrypto.encrypt(pairKey, myInfoJson.getBytes(StandardCharsets.UTF_8), requestAad(TYPE_PAIR, nonce), random);
            writeFrame(out, typed(TYPE_PAIR, blob));
            byte[] body = readReply(in, TYPE_PAIR, pairKey, nonce);
            if (body.length < SyncCrypto.KEY_BYTES) throw new ProtocolException("short reply");
            byte[] key = Arrays.copyOf(body, SyncCrypto.KEY_BYTES);
            String info = new String(body, SyncCrypto.KEY_BYTES, body.length - SyncCrypto.KEY_BYTES, StandardCharsets.UTF_8);
            return new PairResult(key, info);
        } finally {
            SyncCrypto.wipe(pairKey);
        }
    }

    /**
     * Open a fresh session key on this connection (2.8; only with a partner whose phone understands it). Use the
     * returned key for every later request on the connection.
     */
    public static byte[] freshKey(InputStream in, OutputStream out, byte[] key, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] nonce = readHello(in);
        java.security.KeyPair mine = RemotePair.newKeyPair();
        byte[] myPub = mine.getPublic().getEncoded();
        writeFrame(out, typed(TYPE_FRESH, SyncCrypto.encrypt(key, myPub, requestAad(TYPE_FRESH, nonce), random)));
        byte[] theirs = readReply(in, TYPE_FRESH, key, nonce);
        return freshSession(key, nonce, myPub, theirs, RemotePair.agree(mine, theirs));
    }

    public static String sync(InputStream in, OutputStream out, byte[] key, String payloadJson, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] nonce = readHello(in);
        byte[] blob = SyncCrypto.encrypt(key, payloadJson.getBytes(StandardCharsets.UTF_8), requestAad(TYPE_SYNC, nonce), random);
        writeFrame(out, typed(TYPE_SYNC, blob));
        return new String(readReply(in, TYPE_SYNC, key, nonce), StandardCharsets.UTF_8);
    }

    /** Tell the partner where this phone can be reached; returns where the partner can be (may be empty). */
    public static String exchangeAddresses(InputStream in, OutputStream out, byte[] key, String myInfo, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] nonce = readHello(in);
        byte[] blob = SyncCrypto.encrypt(key, myInfo.getBytes(StandardCharsets.UTF_8), requestAad(TYPE_ADDR, nonce), random);
        writeFrame(out, typed(TYPE_ADDR, blob));
        return new String(readReply(in, TYPE_ADDR, key, nonce), StandardCharsets.UTF_8);
    }

    /** Ask the partner's phone where it is (2.11). Returns its answer JSON. */
    public static String location(InputStream in, OutputStream out, byte[] key, String json, SecureRandom random) throws IOException, GeneralSecurityException {
        byte[] nonce = readHello(in);
        byte[] blob = SyncCrypto.encrypt(key, json.getBytes(StandardCharsets.UTF_8), requestAad(TYPE_LOCATION, nonce), random);
        writeFrame(out, typed(TYPE_LOCATION, blob));
        return new String(readReply(in, TYPE_LOCATION, key, nonce), StandardCharsets.UTF_8);
    }

    /** Ask the partner for one proof file. Returns its bytes, or null when the partner doesn't have it. */
    public static byte[] fetchMedia(InputStream in, OutputStream out, byte[] key, String id, SecureRandom random) throws IOException, GeneralSecurityException {
        if (!ProofFiles.validId(id)) throw new ProtocolException("bad media id");
        byte[] nonce = readHello(in);
        byte[] blob = SyncCrypto.encrypt(key, id.getBytes(StandardCharsets.UTF_8), requestAad(TYPE_MEDIA, nonce), random);
        writeFrame(out, typed(TYPE_MEDIA, blob));
        byte[] data = readReply(in, TYPE_MEDIA, key, nonce);
        return data.length == 0 ? null : data;
    }
}
