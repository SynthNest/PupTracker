package com.puptracker.app.sync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Letters between two paired phones through the relay computer's mailbox (2.5). Plain Java, so tests run on a PC.
 *
 * <p>Each phone has an inbox at the relay for each partner. Its address is a hash of a "claim" that only the two
 * phones can work out (an HMAC of the phone's id with their pairing key), so the relay never learns who is who, and
 * a stranger can neither read an inbox nor tell whose it is. Letters are sealed with a key made from the pairing key
 * (AES-GCM), bound to the inbox and slot they were sent to: the relay can hold and pass them on, never read or change
 * them, and a letter can't be moved to another inbox or slot. Inside: what kind of letter it is, when it was written,
 * who wrote it and for whom (checked on arrival, so an old letter or one for someone else is never taken).
 */
public final class Mailbox {
    private Mailbox() { }

    /** Slots: a newer letter at the relay replaces the older one in the same slot. 0 is never kept. */
    public static final int SLOT_NOW = 0, SLOT_SYNC = 1, SLOT_REPLY = 2;

    /** Kinds of letter. */
    public static final byte SYNC = 'S', REPLY = 'R', TEST = 'T', TEST_BACK = 'U', MEET = 'M';
    /** Where the sending phone can be reached and the keys of its relays (2.7; RemoteLink.format). Older phones ignore it. */
    public static final byte PLACES = 'P';
    /** Location sharing (2.11): a question or an answer, only ever in slot 0 (never kept). Older phones ignore it. */
    public static final byte LOCATION = 'L';
    /**
     * A proof photo or recording, sent with the hand-in (2.24.7) so it waits at the relay for the partner who checks it
     * (kept 30 days), even when the phone that took it is off by then. Kept in slots 3..9 in turn: an eighth file before
     * the first was collected replaces it (that one is then fetched from the phone as before). Older phones throw it
     * away unread (they keep only syncs and replies) and fetch the file as before.
     */
    public static final byte FILE = 'F';
    public static final int SLOT_FILE_FIRST = 3, FILE_SLOTS = 7;
    private static final String FILE_HEAD = "PUPFILE1\n";

    private static final byte[] POST_LABEL = ascii("PUPPOST1"), POST_CHECK_LABEL = ascii("PUPPOSTH");
    private static final byte[] CLAIM_LABEL = ascii("PUPCLAIM1"), INBOX_LABEL = ascii("PUPIN1"), KEY_LABEL = ascii("PUPMAILKEY1"), AAD_LABEL = ascii("PUPMB1");
    private static final int VERSION = 1;
    /** The most a letter may unpack to (a phone's whole shared state is far smaller). */
    static final int MAX_PLAIN = 12 << 20;

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    /** What a phone tells the relay to get the letters for its inbox. Only the two phones of a pair can make it. */
    public static byte[] claim(byte[] pairKey, String deviceId) throws GeneralSecurityException {
        return RemoteLink.hmac(pairKey, SyncProtocol.concat(CLAIM_LABEL, deviceId.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * What a phone shows the relay to leave a letter in this phone's inbox. Only the pair can make it, so strangers
     * can't fill the relay's mailbox. The owner registers only its hash ({@link #postCheck}).
     */
    public static byte[] postPass(byte[] pairKey, String recipientId) throws GeneralSecurityException {
        return RemoteLink.hmac(pairKey, SyncProtocol.concat(POST_LABEL, recipientId.getBytes(StandardCharsets.UTF_8)));
    }

    public static byte[] postCheck(byte[] pass) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(POST_CHECK_LABEL);
            return md.digest(pass);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** One entry of a line's "these inboxes are mine": the claim and who may post to it. */
    public static byte[] interest(byte[] pairKey, String myId) throws GeneralSecurityException {
        return SyncProtocol.concat(claim(pairKey, myId), postCheck(postPass(pairKey, myId)));
    }

    /** The inbox a claim opens (the relay works this out the same way). */
    public static byte[] inbox(byte[] claim) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(INBOX_LABEL);
            return md.digest(claim);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    public static final class Letter {
        public final byte kind;
        /** The writer's count of letters to this partner (never goes back, so an old letter can't be taken again). */
        public final long seq;
        public final long at;
        public final String from, to, payload;
        public Letter(byte kind, long seq, long at, String from, String to, String payload) {
            this.kind = kind; this.seq = seq; this.at = at; this.from = from; this.to = to; this.payload = payload == null ? "" : payload;
        }
    }

    private static byte[] mailKey(byte[] pairKey) throws GeneralSecurityException {
        byte[] k = RemoteLink.hmac(pairKey, KEY_LABEL);
        return k.length == 32 ? k : java.util.Arrays.copyOf(k, 32);
    }

    private static byte[] aad(byte[] inbox, int slot) { return SyncProtocol.concat(AAD_LABEL, inbox, new byte[]{(byte) slot}); }

    public static byte[] seal(byte[] pairKey, byte[] inbox, int slot, Letter l, SecureRandom random) throws GeneralSecurityException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(VERSION);
        b.write(l.kind);
        for (int i = 56; i >= 0; i -= 8) b.write((int) (l.seq >>> i));
        for (int i = 56; i >= 0; i -= 8) b.write((int) (l.at >>> i));
        writeShort(b, l.from);
        writeShort(b, l.to);
        byte[] body = deflate(l.payload.getBytes(StandardCharsets.UTF_8));
        b.write(body, 0, body.length);
        byte[] key = mailKey(pairKey);
        try { return SyncCrypto.encrypt(key, b.toByteArray(), aad(inbox, slot), random); }
        finally { SyncCrypto.wipe(key); }
    }

    /** Opens a letter. Throws if it wasn't sealed with this pair's key for this inbox and slot, or is damaged. */
    public static Letter open(byte[] pairKey, byte[] inbox, int slot, byte[] blob) throws GeneralSecurityException {
        byte[] key = mailKey(pairKey);
        byte[] plain;
        try { plain = SyncCrypto.decrypt(key, blob, aad(inbox, slot)); }
        finally { SyncCrypto.wipe(key); }
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(plain);
            if (in.read() != VERSION) throw new GeneralSecurityException("unknown letter");
            int kind = in.read();
            long seq = readLong(in), at = readLong(in);
            String from = readShort(in), to = readShort(in);
            byte[] rest = new byte[in.available()];
            if (in.read(rest, 0, rest.length) != rest.length && rest.length > 0) throw new IOException("short");
            return new Letter((byte) kind, seq, at, from, to, new String(inflate(rest), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new GeneralSecurityException("damaged letter");
        }
    }

    /** The text of a FILE letter: the id and the bytes (base64; letters carry text). */
    public static String fileLetter(String id, byte[] data) {
        if (!ProofFiles.looksRight(id, data)) throw new IllegalArgumentException("not a proof file");
        return FILE_HEAD + id + "\n" + base64(data);
    }

    /** Reads a FILE letter: { id, bytes }, or null when it isn't one or the bytes aren't what the id says. */
    public static Object[] readFileLetter(String text) {
        if (text == null || !text.startsWith(FILE_HEAD)) return null;
        int nl = text.indexOf('\n', FILE_HEAD.length());
        if (nl < 0) return null;
        String id = text.substring(FILE_HEAD.length(), nl);
        byte[] data = unbase64(text, nl + 1);
        return data != null && ProofFiles.looksRight(id, data) ? new Object[]{id, data} : null;
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String base64(byte[] b) {
        StringBuilder sb = new StringBuilder((b.length + 2) / 3 * 4);
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
            sb.append(B64[n >> 18 & 63]).append(B64[n >> 12 & 63]).append(i + 1 < b.length ? B64[n >> 6 & 63] : '=').append(i + 2 < b.length ? B64[n & 63] : '=');
        }
        return sb.toString();
    }

    /** Strict base64 from position `from` to the end: null on anything else. */
    static byte[] unbase64(String s, int from) {
        int len = s.length() - from;
        if (len <= 0 || len % 4 != 0 || len / 4 * 3 > ProofFiles.MAX_AUDIO_BYTES + 3) return null;
        int pad = s.charAt(s.length() - 1) == '=' ? (s.charAt(s.length() - 2) == '=' ? 2 : 1) : 0;
        byte[] out = new byte[len / 4 * 3 - pad];
        int o = 0;
        for (int i = from; i < s.length(); i += 4) {
            int n = 0;
            for (int j = 0; j < 4; j++) {
                char c = s.charAt(i + j);
                int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26 : c >= '0' && c <= '9' ? c - '0' + 52 : c == '+' ? 62 : c == '/' ? 63 : -1;
                if (c == '=' && i + 4 == s.length() && j >= 4 - pad) v = 0;
                if (v < 0) return null;
                n = n << 6 | v;
            }
            out[o++] = (byte) (n >> 16);
            if (o < out.length) out[o++] = (byte) (n >> 8);
            if (o < out.length) out[o++] = (byte) n;
        }
        return out;
    }

    private static long readLong(ByteArrayInputStream in) throws IOException {
        long v = 0;
        for (int i = 0; i < 8; i++) { int c = in.read(); if (c < 0) throw new IOException("short"); v = (v << 8) | c; }
        return v;
    }

    private static void writeShort(ByteArrayOutputStream b, String s) {
        byte[] x = s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
        if (x.length > 255) throw new IllegalArgumentException("too long");
        b.write(x.length);
        b.write(x, 0, x.length);
    }

    private static String readShort(ByteArrayInputStream in) throws IOException {
        int n = in.read();
        if (n < 0 || in.available() < n) throw new IOException("short");
        byte[] x = new byte[n];
        if (n > 0 && in.read(x, 0, n) != n) throw new IOException("short");
        return new String(x, StandardCharsets.UTF_8);
    }

    static byte[] deflate(byte[] data) {
        if (data.length == 0) return data;
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            d.setInput(data);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, data.length / 4));
            byte[] buf = new byte[16 << 10];
            while (!d.finished()) { int n = d.deflate(buf); out.write(buf, 0, n); }
            return out.toByteArray();
        } finally { d.end(); }
    }

    static byte[] inflate(byte[] data) throws IOException {
        if (data.length == 0) return data;
        Inflater f = new Inflater();
        try {
            f.setInput(data);
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 4);
            byte[] buf = new byte[16 << 10];
            while (!f.finished()) {
                int n = f.inflate(buf);
                if (n == 0 && (f.needsInput() || f.needsDictionary())) throw new IOException("short");
                out.write(buf, 0, n);
                if (out.size() > MAX_PLAIN) throw new IOException("too big");
            }
            return out.toByteArray();
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("damaged");
        } finally { f.end(); }
    }
}
