package com.puptracker.app.sync;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.KeyAgreement;

/**
 * Pairing two phones that are far apart. Plain Java, unit tested on the JVM.
 *
 * <p>The person starting it sends an <b>invite</b> by any messenger: a single-use id, a 128-bit secret, an expiry
 * (15 minutes) and where the phone can be reached. Because the messenger can read the invite, the secret alone is not
 * trusted to protect the pairing. It only keeps strangers from even starting one. The protection is:
 * <ol>
 *   <li>A fresh elliptic-curve key exchange (P-256) between the two phones, so the new pairing key never travels.</li>
 *   <li>The joining phone commits to its key before seeing the inviting phone's key, so a go-between can't choose keys
 *       to make the check below come out the same.</li>
 *   <li>Both phones show a 6-digit number derived from the whole exchange. The two people compare it by voice or video
 *       and both confirm. Anyone in the middle would have two different exchanges, so the numbers would differ (a
 *       one-in-a-million chance per attempt, and an invite allows only a few attempts).</li>
 * </ol>
 * Nothing is stored until both people have confirmed.
 *
 * <pre>
 * joiner → host : commit = SHA-256("PUPC-COMMIT" | joinerKey)
 * host  → joiner: hostKey
 * joiner → host : joinerKey                      (host checks the commit)
 * both: z = ECDH; transcript = SHA-256("PUPPAIR1" | id | len|hostKey | len|joinerKey)
 *       prk = HMAC(secret | id, z | transcript); pair key, message key and the number come from prk
 * joiner → host : AES-GCM(message key, joiner's device info)
 * host  → joiner: AES-GCM(message key, host's device info)
 * both show the number; each phone sends its own answer (AES-GCM) as soon as its person taps, while listening
 *       for the other's. Paired only if both said yes; a "no" or a dropped connection stops the other side at once.
 * </pre>
 */
public final class RemotePair {
    public static final String INVITE_PREFIX = "PUPI1.";
    public static final String REPLY_PREFIX = "PUPR1.";
    public static final long INVITE_TTL_MS = 15 * 60 * 1000L;
    public static final int CONFIRM_TIMEOUT_MS = 3 * 60 * 1000;
    /**
     * In a phone's pairing info when it sends "still here" while its person compares the number (2.5.7). Only sent to
     * a phone whose info says it understands them: an older one would take one for an answer.
     */
    public static final String KEEPALIVE_FLAG = "\"pairKeepalive\":1";
    /** How often "still here" goes out while the number is showing: a relay closes a pair that's quiet for 2 minutes. */
    static volatile long keepaliveMs = 20_000;
    private static final byte ANSWER_NO = 0, ANSWER_YES = 1, STILL_HERE = 2;
    public static final int MAX_ATTEMPTS = 3;
    public static final int MAX_WRONG_KNOCKS = 5;

    static final byte[] JOIN_LABEL = ascii("PUPJ1");
    static final byte[] JOIN_OK_LABEL = ascii("PUPJ2");
    private static final byte[] REPLY_LABEL = ascii("PUPR1");
    private static final byte[] COMMIT_LABEL = ascii("PUPC-COMMIT");
    private static final byte[] TRANSCRIPT_LABEL = ascii("PUPPAIR1");
    private static final int ID_BYTES = 8, SECRET_BYTES = 16, MAX_KEY_BYTES = 256, MAX_INFO_BYTES = 8192;

    private RemotePair() {}

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    // ----------------------------------------------------------------- invite & reply

    public static final class Invite {
        public final byte[] id;
        public final byte[] secret;
        public final long expiresAt;
        public final String info; // RemoteLink.Info text: where the inviting phone can be reached

        Invite(byte[] id, byte[] secret, long expiresAt, String info) { this.id = id; this.secret = secret; this.expiresAt = expiresAt; this.info = info; }

        public static Invite create(String info, long now, SecureRandom random) {
            return new Invite(SyncCrypto.randomBytes(random, ID_BYTES), SyncCrypto.randomBytes(random, SECRET_BYTES), now + INVITE_TTL_MS, info);
        }
        public boolean expired(long now) { return now > expiresAt; }
        public boolean sameAs(Invite o) { return o != null && Arrays.equals(id, o.id); }
    }

    public static String encodeInvite(Invite inv) {
        byte[] info = inv.info.getBytes(StandardCharsets.UTF_8);
        byte[] exp = new byte[8];
        for (int i = 0; i < 8; i++) exp[i] = (byte) (inv.expiresAt >>> (56 - 8 * i));
        return INVITE_PREFIX + RemoteLink.b64(SyncProtocol.concat(inv.id, inv.secret, exp, info));
    }

    /** The invite inside a pasted message, or null. */
    public static Invite decodeInvite(String text) {
        byte[] b = codeBytes(text, INVITE_PREFIX);
        if (b == null || b.length < ID_BYTES + SECRET_BYTES + 8 + 6 || b.length > ID_BYTES + SECRET_BYTES + 8 + 2000) return null;
        long exp = 0;
        for (int i = 0; i < 8; i++) exp = (exp << 8) | (b[ID_BYTES + SECRET_BYTES + i] & 0xff);
        String info = new String(b, ID_BYTES + SECRET_BYTES + 8, b.length - ID_BYTES - SECRET_BYTES - 8, StandardCharsets.UTF_8);
        if (!info.startsWith("PUPA1\n")) return null;
        return new Invite(Arrays.copyOf(b, ID_BYTES), Arrays.copyOfRange(b, ID_BYTES, ID_BYTES + SECRET_BYTES), exp, info);
    }

    // ----------------------------------------------------------------- pairing nearby (same Wi-Fi or hotspot)

    /** A "pairing nearby" invite: no addresses inside, because the other phone finds this one on the local network. */
    public static Invite nearbyInvite(long now, SecureRandom random) {
        return new Invite(SyncCrypto.randomBytes(random, ID_BYTES), SyncCrypto.randomBytes(random, SECRET_BYTES), now + INVITE_TTL_MS, "PUPA1\n");
    }

    /**
     * What a phone pairing nearby announces on the local network (mDNS): the invite's id, secret and expiry. Anyone on
     * that network can read it, exactly like a messenger can read a far-away invite, so it only lets someone start a
     * pairing. Both people still confirm the same 6-digit number before anything is stored.
     */
    public static String encodeNearby(Invite inv) {
        byte[] exp = new byte[8];
        for (int i = 0; i < 8; i++) exp[i] = (byte) (inv.expiresAt >>> (56 - 8 * i));
        return RemoteLink.b64(SyncProtocol.concat(inv.id, inv.secret, exp));
    }

    /** The invite announced by a phone nearby, or null. */
    public static Invite decodeNearby(String text) {
        byte[] b = text == null ? null : RemoteLink.unb64(text.trim());
        if (b == null || b.length != ID_BYTES + SECRET_BYTES + 8) return null;
        long exp = 0;
        for (int i = 0; i < 8; i++) exp = (exp << 8) | (b[ID_BYTES + SECRET_BYTES + i] & 0xff);
        return new Invite(Arrays.copyOf(b, ID_BYTES), Arrays.copyOfRange(b, ID_BYTES, ID_BYTES + SECRET_BYTES), exp, "PUPA1\n");
    }

    /** The service name a phone pairing nearby announces: "pupnew-" and the invite id. */
    public static String nearbyServiceName(Invite inv) { return NEARBY_PREFIX + RemoteLink.hex(inv.id); }
    public static final String NEARBY_PREFIX = "pupnew-";

    /** An invite announced nearby carries no addresses (a far-away one always has some). */
    public static boolean isNearby(Invite inv) { return inv != null && inv.info.equals(NEARBY_INFO); }
    private static final String NEARBY_INFO = "PUPA1\n";

    /** The joining phone's addresses, for when the inviting phone can't be reached directly (both then try to meet). */
    public static String encodeReply(Invite inv, String myInfo) throws GeneralSecurityException {
        byte[] info = myInfo.getBytes(StandardCharsets.UTF_8);
        byte[] mac = Arrays.copyOf(RemoteLink.hmac(inv.secret, REPLY_LABEL, inv.id, info), 16);
        return REPLY_PREFIX + RemoteLink.b64(SyncProtocol.concat(inv.id, mac, info));
    }

    /** The addresses in a reply to this invite, or null. */
    public static String decodeReply(Invite inv, String text) {
        byte[] b = codeBytes(text, REPLY_PREFIX);
        if (inv == null || b == null || b.length < ID_BYTES + 16 + 6 || b.length > ID_BYTES + 16 + 2000) return null;
        if (!MessageDigest.isEqual(Arrays.copyOf(b, ID_BYTES), inv.id)) return null;
        byte[] info = Arrays.copyOfRange(b, ID_BYTES + 16, b.length);
        try {
            byte[] want = Arrays.copyOf(RemoteLink.hmac(inv.secret, REPLY_LABEL, inv.id, info), 16);
            if (!MessageDigest.isEqual(want, Arrays.copyOfRange(b, ID_BYTES, ID_BYTES + 16))) return null;
        } catch (GeneralSecurityException e) { return null; }
        String s = new String(info, StandardCharsets.UTF_8);
        return s.startsWith("PUPA1\n") ? s : null;
    }

    private static byte[] codeBytes(String text, String prefix) {
        if (text == null) return null;
        int at = text.indexOf(prefix);
        if (at < 0) return null;
        int start = at + prefix.length(), end = start;
        while (end < text.length() && "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(text.charAt(end)) >= 0) end++;
        return RemoteLink.unb64(text.substring(start, end));
    }

    // ----------------------------------------------------------------- the exchange

    /** Shows the number and who's on the other end, and returns the person's answer (false on timeout). */
    public interface Confirm {
        /** Show the number and wait for this person's answer. */
        boolean confirm(String number, String peerInfo) throws Exception;
        /** The other phone said no or hung up while the number was showing: stop waiting for an answer here. */
        default void peerStopped() { }
        /** The keys are agreed and the number is about to show: from here on the wait is a person's, not a network's. */
        default void beforeNumber() { }
    }

    public static final class Result {
        public final byte[] key;
        public final String peerInfo;
        Result(byte[] key, String peerInfo) { this.key = key; this.peerInfo = peerInfo; }
    }

    public static final class NotConfirmed extends IOException {
        /** True when the other phone's person said no (rather than this one). */
        public final boolean byPartner;
        public NotConfirmed(String m, boolean byPartner) { super(m); this.byPartner = byPartner; }
    }

    static final class Keys {
        byte[] pair, msg;
        String number;
    }

    static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    static byte[] agree(KeyPair mine, byte[] theirEncoded) throws GeneralSecurityException {
        if (theirEncoded == null || theirEncoded.length < 60 || theirEncoded.length > MAX_KEY_BYTES) throw new GeneralSecurityException("bad key");
        PublicKey theirs = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(theirEncoded));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(mine.getPrivate());
        ka.doPhase(theirs, true);
        return ka.generateSecret();
    }

    static byte[] sha256(byte[]... parts) throws GeneralSecurityException {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (byte[] p : parts) md.update(p);
        return md.digest();
    }

    private static byte[] len(byte[] b) { return new byte[]{(byte) (b.length >> 8), (byte) b.length}; }

    static Keys derive(Invite inv, byte[] z, byte[] hostKey, byte[] joinerKey) throws GeneralSecurityException {
        byte[] transcript = sha256(TRANSCRIPT_LABEL, inv.id, len(hostKey), hostKey, len(joinerKey), joinerKey);
        byte[] prk = RemoteLink.hmac(SyncProtocol.concat(inv.secret, inv.id), z, transcript);
        Keys k = new Keys();
        k.pair = RemoteLink.hmac(prk, ascii("pair key"));
        k.msg = RemoteLink.hmac(prk, ascii("message key"));
        byte[] s = RemoteLink.hmac(prk, ascii("check number"));
        long v = ((s[0] & 0xffL) << 24 | (s[1] & 0xffL) << 16 | (s[2] & 0xffL) << 8 | (s[3] & 0xffL)) % 1_000_000L;
        k.number = String.format(Locale.ROOT, "%03d %03d", v / 1000, v % 1000);
        SyncCrypto.wipe(prk);
        SyncCrypto.wipe(z);
        return k;
    }

    private static final byte[] AAD_JOINER = ascii("PUPP-J"), AAD_HOST = ascii("PUPP-H"), AAD_JOINER_OK = ascii("PUPP-JOK2"), AAD_HOST_OK = ascii("PUPP-HOK2");

    /** Joining phone, on a connection already opened with the invite. Returns the new pairing key and the partner's info. */
    public static Result join(InputStream in, OutputStream out, Invite inv, String myInfo, Confirm confirm, SecureRandom random) throws Exception {
        KeyPair kp = newKeyPair();
        byte[] mine = kp.getPublic().getEncoded();
        SyncProtocol.writeFrame(out, sha256(COMMIT_LABEL, mine));
        byte[] hostKey = RemoteLink.readSmall(in, MAX_KEY_BYTES);
        SyncProtocol.writeFrame(out, mine);
        Keys k = derive(inv, agree(kp, hostKey), hostKey, mine);
        try {
            SyncProtocol.writeFrame(out, SyncCrypto.encrypt(k.msg, myInfo.getBytes(StandardCharsets.UTF_8), AAD_JOINER, random));
            String peer = new String(SyncCrypto.decrypt(k.msg, RemoteLink.readSmall(in, MAX_INFO_BYTES), AAD_HOST), StandardCharsets.UTF_8);
            decide(in, out, k, peer, confirm, AAD_JOINER_OK, AAD_HOST_OK, random, myInfo.contains(KEEPALIVE_FLAG) && peer.contains(KEEPALIVE_FLAG));
            return new Result(k.pair, peer);
        } finally {
            SyncCrypto.wipe(k.msg);
        }
    }

    /** Inviting phone, on a connection whose invite knock checked out. */
    public static Result host(InputStream in, OutputStream out, Invite inv, String myInfo, Confirm confirm, SecureRandom random) throws Exception {
        byte[] commit = RemoteLink.readExact(in, 32);
        KeyPair kp = newKeyPair();
        byte[] mine = kp.getPublic().getEncoded();
        SyncProtocol.writeFrame(out, mine);
        byte[] joinerKey = RemoteLink.readSmall(in, MAX_KEY_BYTES);
        if (!MessageDigest.isEqual(commit, sha256(COMMIT_LABEL, joinerKey))) throw new SyncProtocol.ProtocolException("key doesn't match its commitment");
        Keys k = derive(inv, agree(kp, joinerKey), mine, joinerKey);
        try {
            String peer = new String(SyncCrypto.decrypt(k.msg, RemoteLink.readSmall(in, MAX_INFO_BYTES), AAD_JOINER), StandardCharsets.UTF_8);
            SyncProtocol.writeFrame(out, SyncCrypto.encrypt(k.msg, myInfo.getBytes(StandardCharsets.UTF_8), AAD_HOST, random));
            decide(in, out, k, peer, confirm, AAD_HOST_OK, AAD_JOINER_OK, random, myInfo.contains(KEEPALIVE_FLAG) && peer.contains(KEEPALIVE_FLAG));
            return new Result(k.pair, peer);
        } finally {
            SyncCrypto.wipe(k.msg);
        }
    }

    /**
     * Both phones show the number. Each sends its own person's answer as soon as it has one and, meanwhile, listens
     * for the other's, so a "no" (or a dropped connection) on one phone closes the question on the other right away.
     * Returns only when both said yes. The answers are encrypted with the new message key, so a yes also proves the
     * other phone ended up with the same keys.
     */
    private static void decide(InputStream in, OutputStream out, Keys k, String peer, Confirm confirm, byte[] myAad, byte[] theirAad, SecureRandom random, boolean keepalive) throws Exception {
        confirm.beforeNumber();
        final byte[] msgKey = k.msg.clone();
        final AtomicReference<Object> theirs = new AtomicReference<>(); // Boolean, or the Exception that ended reading
        final CountDownLatch got = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            boolean yes = false;
            try {
                while (true) {
                    byte[] b = SyncCrypto.decrypt(msgKey, RemoteLink.readSmall(in, 64), theirAad);
                    if (keepalive && b.length == 1 && b[0] == STILL_HERE) continue; // their person is still looking
                    yes = b.length == 1 && b[0] == ANSWER_YES;
                    theirs.set(yes);
                    break;
                }
            } catch (Exception e) {
                theirs.set(e);
            } finally {
                SyncCrypto.wipe(msgKey);
                got.countDown();
            }
            if (!yes) confirm.peerStopped();
        }, "pup-pair-answer");
        reader.setDaemon(true);
        reader.start();

        // While this person looks and compares, keep the connection busy, or a relay or a mobile network closes it.
        final Object sending = new Object();
        final boolean[] answered = {false};
        Thread pinger = null;
        if (keepalive) {
            final byte[] pingKey = k.msg.clone();
            pinger = new Thread(() -> {
                try {
                    while (true) {
                        Thread.sleep(keepaliveMs);
                        synchronized (sending) {
                            if (answered[0]) return;
                            SyncProtocol.writeFrame(out, SyncCrypto.encrypt(pingKey, new byte[]{STILL_HERE}, myAad, random));
                        }
                    }
                } catch (Exception e) {
                    // stopped, or the connection is gone: the answer (or its failure) tells the rest
                } finally {
                    SyncCrypto.wipe(pingKey);
                }
            }, "pup-pair-still-here");
            pinger.setDaemon(true);
            pinger.start();
        }

        boolean yes;
        try {
            yes = confirm.confirm(k.number, peer);
        } finally {
            synchronized (sending) { answered[0] = true; }
            if (pinger != null) pinger.interrupt();
        }
        byte[] mine = SyncCrypto.encrypt(k.msg, new byte[]{yes ? ANSWER_YES : ANSWER_NO}, myAad, random);
        // The other phone may already have hung up after its own "no", so a failed send is judged by its answer.
        IOException sendFailed = null;
        synchronized (sending) {
            try { SyncProtocol.writeFrame(out, mine); } catch (IOException e) { sendFailed = e; }
        }
        if (!yes) {
            Object t = theirs.get();
            throw new NotConfirmed("not confirmed", Boolean.FALSE.equals(t) || t instanceof Exception);
        }
        if (!got.await(CONFIRM_TIMEOUT_MS + 30_000L, TimeUnit.MILLISECONDS)) throw new IOException("no answer from the other phone");
        Object t = theirs.get();
        if (Boolean.FALSE.equals(t)) throw new NotConfirmed("not confirmed on the other phone", true);
        if (sendFailed != null) throw sendFailed;
        if (t instanceof Exception) throw (Exception) t;
    }
}
