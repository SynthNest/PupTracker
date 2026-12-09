package com.puptracker.app.sync;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The relay key (2.7): a private relay serves only phones that know it. Plain Java, so tests run against the real relay.
 *
 * <p>A phone that knows a relay's key proves it at the start of every connection (challenge and answer: the key never
 * crosses the network), then speaks the usual protocol on the same connection. See "the relay key" in PupRelay.java.
 * Keys are remembered here per connect address, so the code that opens connections ({@link RelayLink}, {@link RelayLine})
 * needs only the address it already has.
 */
public final class RelayKey {
    private RelayKey() { }

    public static final int CODE_LENGTH = 16;
    public static final String ALPHABET = RelayAdmin.ALPHABET;
    /** Why a relay said no (the byte after 'X'). */
    public static final int PRIVATE = 9, WRONG_KEY = 10;

    private static final byte[] MAGIC = ascii("PUPKEY01"), KEY_LABEL = ascii("PUPRELAYKEY1"), PROOF_LABEL = ascii("PUPKEY1");
    private static final Map<String, byte[]> BY_TARGET = new ConcurrentHashMap<>();

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    /** The relay said no: it's private and this phone has no key for it, or the key is wrong. */
    public static final class Refused extends IOException {
        public final int reason;
        public Refused(int reason) { super(reason == PRIVATE ? "private relay" : "wrong relay key"); this.reason = reason; }
    }

    /** "abcd-efgh-…" → "ABCDEFGH…", or null when it isn't one. */
    public static String normalize(String input) { return RelayAdmin.normalizeCode(input); }

    /** "ABCDEFGHJKLMNPQR" → "ABCD-EFGH-JKLM-NPQR". */
    public static String format(String normalized) {
        return normalized.substring(0, 4) + "-" + normalized.substring(4, 8) + "-" + normalized.substring(8, 12) + "-" + normalized.substring(12);
    }

    /** The key made from a normalized code (the relay makes the same). */
    public static byte[] key(String normalized) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(KEY_LABEL);
            return md.digest(normalized.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static String id(InetSocketAddress t) { return t.getAddress() == null ? t.getHostString() + ":" + t.getPort() : t.getAddress().getHostAddress() + ":" + t.getPort(); }

    /** Use this key (null: none) for connections to this address. */
    public static void remember(InetSocketAddress target, byte[] key) {
        if (target == null) return;
        if (key == null) BY_TARGET.remove(id(target)); else BY_TARGET.put(id(target), key);
    }

    public static byte[] keyFor(InetSocketAddress target) { return target == null ? null : BY_TARGET.get(id(target)); }

    /**
     * Right after connecting: if this phone has a key for the relay, prove it. Does nothing without one. Throws
     * {@link Refused} when the relay won't take it, IOException when the relay doesn't answer as one that knows keys.
     */
    public static void prove(Socket s, InetSocketAddress target, int timeoutMs) throws IOException {
        byte[] key = keyFor(target);
        if (key == null) return;
        int before = s.getSoTimeout();
        s.setSoTimeout(timeoutMs);
        OutputStream out = s.getOutputStream();
        DataInputStream in = new DataInputStream(s.getInputStream());
        out.write(MAGIC);
        out.flush();
        int first = in.read();
        if (first == 'X') throw new Refused(in.read() == PRIVATE ? PRIVATE : WRONG_KEY);
        if (first != 'C') throw new IOException("the relay doesn't know relay keys");
        byte[] challenge = new byte[16];
        in.readFully(challenge);
        try {
            out.write(Arrays.copyOf(RemoteLink.hmac(key, SyncProtocol.concat(PROOF_LABEL, challenge)), 16));
        } catch (GeneralSecurityException e) { throw new IOException(e); }
        out.flush();
        int answer = in.read();
        if (answer == 'X') throw new Refused(in.read() == PRIVATE ? PRIVATE : WRONG_KEY);
        if (answer != 'K') throw new IOException("no answer to the relay key");
        s.setSoTimeout(before);
    }

    /** "host:port#ABCD-EFGH-JKLM-NPQR" → {"host:port", "ABCDEFGHJKLMNPQR"}; the key part is null when absent or malformed. */
    public static String[] split(String text) {
        if (text == null) return new String[]{null, null};
        int h = text.indexOf('#');
        if (h < 0) return new String[]{text.trim(), null};
        return new String[]{text.substring(0, h).trim(), normalize(text.substring(h + 1).trim().toUpperCase(Locale.ROOT))};
    }
}
