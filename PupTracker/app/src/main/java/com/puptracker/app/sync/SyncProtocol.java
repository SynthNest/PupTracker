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
        /** A knock frame arrived instead of a request: true if it is valid and an internet session should follow. */
        default boolean onKnock(byte[] frame) { return false; }
        /** An invite knock arrived instead of a request: true if it is valid and a remote pairing should follow. */
        default boolean onInviteKnock(byte[] frame) { return false; }
        /** The partner sent where it can be reached: store it and return where we can be reached. */
        default String onAddresses(String info) throws Exception { throw new ProtocolException("unknown request"); }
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
        } else if (type == TYPE_KNOCK) {
            if (host.onKnock(req)) return true;
            throw new ProtocolException("bad knock");
        } else if (type == TYPE_INVITE) {
            if (host.onInviteKnock(req)) return true;
            throw new ProtocolException("bad invite");
        } else {
            throw new ProtocolException("unknown request");
        }
        return false;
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
