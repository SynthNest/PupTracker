package com.puptracker.app.sync;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Remote control of a relay computer by the person who runs it (2.6.1): check on it, restart it. Plain Java, so tests
 * run against the real relay code on a PC.
 *
 * <p>The relay's remote-control code (16 characters, in admin-code.txt next to the relay) is typed into the app once;
 * the app keeps only a key made from it. Nothing secret crosses the network: the relay sends a random challenge, the
 * phone answers with an HMAC of it, and the relay signs its answer the same way, so a stranger in between can neither
 * send commands nor fake the relay's answer. See "remote control" in PupRelay.java.
 */
public final class RelayAdmin {
    private RelayAdmin() { }

    public static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    public static final int CODE_LENGTH = 16;
    public static final byte STATUS = 's', RESTART = 'r';
    /** Why a relay said no. */
    public static final int OFF = 1, LOCKED = 2, WRONG = 3, CANT = 4, UNKNOWN = 5;

    private static final byte[] MAGIC = ascii("PUPADMN1"), KEY_LABEL = ascii("PUPADMINKEY1"),
            ASK_LABEL = ascii("PUPADMIN1"), OK_LABEL = ascii("PUPADMOK1");

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    /** The relay said no, for this reason (OFF, LOCKED, WRONG, CANT, UNKNOWN). */
    public static final class Refused extends IOException {
        public final int reason;
        Refused(int reason) { super("refused " + reason); this.reason = reason; }
    }

    /** "abcd-efgh-…" → "ABCDEFGH…", or null if it isn't a well-formed code. */
    public static String normalizeCode(String input) {
        if (input == null) return null;
        StringBuilder sb = new StringBuilder();
        for (char c : input.trim().toUpperCase(Locale.ROOT).toCharArray()) {
            if (c == '-' || c == ' ') continue;
            if (ALPHABET.indexOf(c) < 0) return null;
            sb.append(c);
        }
        return sb.length() == CODE_LENGTH ? sb.toString() : null;
    }

    /** The key made from a normalized code (the relay makes the same one). */
    public static byte[] key(String normalizedCode) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(KEY_LABEL);
            return md.digest(normalizedCode.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /**
     * Sends one command (STATUS or RESTART) and returns the relay's answer (JSON). Throws {@link Refused} when the relay
     * says no, and an IOException when it can't be reached, isn't a relay, or its answer isn't signed with the code.
     */
    public static String ask(InetSocketAddress relay, byte[] key, byte command, int timeoutMs) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(relay, timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(s.getInputStream());
            out.write(MAGIC);
            out.flush();
            int first = in.read();
            if (first == 'X') throw new Refused(in.read());
            if (first != 'H') throw new IOException("not a relay that knows remote control");
            in.readUnsignedByte(); // version
            byte[] challenge = new byte[32];
            in.readFully(challenge);
            byte[] cmd = {command};
            out.write(cmd);
            out.write(RemoteLink.hmac(key, SyncProtocol.concat(ASK_LABEL, challenge, cmd)));
            out.flush();
            int answer = in.read();
            if (answer == 'X') throw new Refused(in.read());
            if (answer != 'O') throw new IOException("no answer");
            int len = in.readUnsignedShort();
            byte[] body = new byte[len];
            in.readFully(body);
            byte[] mac = new byte[32];
            in.readFully(mac);
            if (!MessageDigest.isEqual(mac, RemoteLink.hmac(key, SyncProtocol.concat(OK_LABEL, challenge, cmd, body)))) {
                throw new IOException("the answer wasn't signed by the relay");
            }
            return new String(body, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }
}
