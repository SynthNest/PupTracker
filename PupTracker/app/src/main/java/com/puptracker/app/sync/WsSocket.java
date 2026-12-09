package com.puptracker.app.sync;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Locale;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The relay connection dressed as ordinary secure web traffic (2.8): TLS, then a WebSocket (RFC 6455), so networks
 * that only let web browsing through (work, school, hotel and some mobile networks) still let Pup Tracker through.
 * Plain Java, no libraries. The same class is in the relay (PupRelay.WsSocket); a test keeps the two equal.
 *
 * <p>This is only the envelope. What protects the content is unchanged inside it: letters and syncs are sealed with
 * the partners' own keys end to end, and a private relay still checks its key. So the TLS layer doesn't need a
 * certificate from an authority: the relay makes its own the first time, and phones accept it. Someone who could get
 * between a phone and the relay would see exactly what the plain connection shows today, never more.
 *
 * <p>A {@link WsSocket} looks like an ordinary {@link Socket} to the code using it: its streams carry the bytes, the
 * framing happens underneath.
 */
public final class WsSocket extends Socket {
    /** Where the relay answers WebSocket connections. */
    public static final String PATH = "/pup-ws";
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HEAD = 4096;
    private static final int CHUNK = 64 << 10;

    private final Socket inner;
    private final boolean client;
    private final Input in;
    private final Output out;
    private volatile boolean closed;

    private WsSocket(Socket inner, InputStream rawIn, boolean client, SecureRandom random) throws IOException {
        this.inner = inner;
        this.client = client;
        this.out = new Output(new BufferedOutputStream(inner.getOutputStream(), CHUNK + 16), client ? random : null);
        this.in = new Input(rawIn, out);
    }

    /** True when the connection was made through TLS (and a WebSocket). */
    public boolean secure() { return inner instanceof SSLSocket; }

    // ----------------------------------------------------------------- opening

    /**
     * Phone side: TLS to the relay, then the WebSocket upgrade. {@code plain} is already connected; it is closed on failure.
     * @param host what the Host header says (the relay's address as the phone knows it)
     */
    public static WsSocket connect(Socket plain, String host, int port, int timeoutMs, SecureRandom random) throws IOException {
        Socket t = null;
        try {
            t = tlsClient(plain, host, port, timeoutMs);
            return upgrade(t, host, timeoutMs, random);
        } catch (IOException e) {
            closeQuietly(t != null ? t : plain);
            throw e;
        }
    }

    /** TLS (only) over a connected socket: for plain HTTP requests in a TLS envelope (app updates). */
    public static SSLSocket tlsClient(Socket plain, String host, int port, int timeoutMs) throws IOException {
        try {
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(null, new TrustManager[]{ANY_RELAY}, null);
            SSLSocket t = (SSLSocket) c.getSocketFactory().createSocket(plain, host, port, true);
            t.setUseClientMode(true);
            t.setSoTimeout(timeoutMs);
            t.startHandshake();
            return t;
        } catch (GeneralSecurityException e) {
            throw new IOException("tls", e);
        }
    }

    /** The WebSocket upgrade over an open (usually TLS) connection. */
    public static WsSocket upgrade(Socket t, String host, int timeoutMs, SecureRandom random) throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = base64(nonce);
        String req = "GET " + PATH + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        t.setSoTimeout(timeoutMs);
        OutputStream o = t.getOutputStream();
        o.write(req.getBytes(StandardCharsets.US_ASCII));
        o.flush();
        InputStream i = t.getInputStream();
        String head = readHead(i);
        if (head == null || !head.startsWith("HTTP/1.1 101")) throw new IOException("relay doesn't speak WebSocket");
        if (!accept(key).equals(header(head, "sec-websocket-accept"))) throw new IOException("bad WebSocket answer");
        return new WsSocket(t, i, true, random);
    }

    /**
     * Relay side: {@code request} is the HTTP request as read (without the "GET "), the socket's input is just past
     * it. Returns the WebSocket, or null when it isn't a WebSocket request for {@link #PATH}.
     */
    public static WsSocket accept(Socket s, InputStream in, String request) throws IOException {
        String path = request.isEmpty() ? "" : request.split("[ \r\n]", 2)[0];
        if (!PATH.equals(path)) return null;
        String key = header(request, "sec-websocket-key");
        String up = header(request, "upgrade");
        if (key == null || key.length() > 64 || up == null || !up.toLowerCase(Locale.ROOT).contains("websocket")) return null;
        String head = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                + accept(key) + "\r\n\r\n";
        OutputStream o = s.getOutputStream();
        o.write(head.getBytes(StandardCharsets.US_ASCII));
        o.flush();
        return new WsSocket(s, in, false, null);
    }

    static String accept(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            return base64(md.digest((key.trim() + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** Reads an HTTP head up to the empty line, one byte at a time (so nothing after it is taken). */
    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (b.size() < MAX_HEAD) {
            int c = in.read();
            if (c < 0) return null;
            b.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) ? state + 1 : (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }
        return null;
    }

    /** A header's value (name in lower case), or null. */
    static String header(String head, String name) {
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().toLowerCase(Locale.ROOT).equals(name)) return line.substring(c + 1).trim();
        }
        return null;
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String base64(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
            sb.append(B64[n >> 18 & 63]).append(B64[n >> 12 & 63]).append(i + 1 < b.length ? B64[n >> 6 & 63] : '=').append(i + 2 < b.length ? B64[n & 63] : '=');
        }
        return sb.toString();
    }

    /** Phones accept the relay's own certificate (see the class note: TLS is the envelope here, not the lock). */
    private static final X509TrustManager ANY_RELAY = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException { throw new CertificateException("not used"); }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("no certificate");
        }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    // ----------------------------------------------------------------- the relay's own certificate

    private static final char[] STORE_PASS = "pup-relay-tls".toCharArray();

    /**
     * The relay's TLS setup: its own key and certificate, made the first time and kept in {@code dir} (tls.p12) so it
     * stays the same across restarts; in memory only when {@code dir} is null.
     */
    public static SSLContext serverContext(File dir, SecureRandom random) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        File f = dir == null ? null : new File(dir, "tls.p12");
        boolean loaded = false;
        if (f != null && f.isFile()) {
            try (InputStream i = new FileInputStream(f)) { ks.load(i, STORE_PASS); loaded = ks.containsAlias("relay"); }
            catch (IOException | GeneralSecurityException e) { loaded = false; }
        }
        if (!loaded) {
            ks.load(null, null);
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"), random);
            KeyPair kp = g.generateKeyPair();
            ks.setKeyEntry("relay", kp.getPrivate(), STORE_PASS, new Certificate[]{selfSigned(kp, random)});
            if (f != null) {
                File tmp = new File(dir, "tls.p12.tmp");
                try (OutputStream o = new FileOutputStream(tmp)) { ks.store(o, STORE_PASS); }
                if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) tmp.delete(); }
            }
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, STORE_PASS);
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(kmf.getKeyManagers(), null, random);
        return c;
    }

    /** A minimal self-signed X.509 certificate ("CN=Pup Relay", valid to 2049), written out by hand: no libraries. */
    static X509Certificate selfSigned(KeyPair kp, SecureRandom random) throws GeneralSecurityException {
        byte[] alg = der(0x30, der(0x06, new byte[]{0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02})); // ecdsa-with-SHA256
        byte[] name = der(0x30, der(0x31, der(0x30, cat(der(0x06, new byte[]{0x55, 0x04, 0x03}), der(0x0c, "Pup Relay".getBytes(StandardCharsets.UTF_8))))));
        byte[] validity = der(0x30, cat(der(0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)), der(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII))));
        byte[] serial = new BigInteger(63, random).add(BigInteger.ONE).toByteArray();
        byte[] version = der(0xa0, der(0x02, new byte[]{2}));
        byte[] tbs = der(0x30, cat(version, der(0x02, serial), alg, name, validity, name, kp.getPublic().getEncoded()));
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(kp.getPrivate(), random);
        sig.update(tbs);
        byte[] cert = der(0x30, cat(tbs, alg, der(0x03, cat(new byte[]{0}, sig.sign()))));
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(cert));
    }

    private static byte[] der(int tag, byte[] body) {
        int n = body.length;
        byte[] len = n < 0x80 ? new byte[]{(byte) n} : n < 0x100 ? new byte[]{(byte) 0x81, (byte) n} : new byte[]{(byte) 0x82, (byte) (n >> 8), (byte) n};
        return cat(new byte[]{(byte) tag}, len, body);
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.write(p, 0, p.length);
        return b.toByteArray();
    }

    /** First bytes of a TLS connection (a handshake record), so the relay can tell one apart on its usual port. */
    public static boolean looksLikeTls(byte[] first) { return first.length >= 3 && first[0] == 0x16 && first[1] == 0x03 && (first[2] & 0xff) <= 0x04; }

    // ----------------------------------------------------------------- framing (RFC 6455)

    /** Writes each write() as one binary frame (split into 64 KB pieces); a phone's frames are masked, as the RFC asks. */
    private static final class Output extends OutputStream {
        private final OutputStream raw;
        private final SecureRandom maskRandom; // null on the relay's side: its frames aren't masked
        private boolean closed;

        Output(OutputStream raw, SecureRandom maskRandom) { this.raw = raw; this.maskRandom = maskRandom; }

        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            if (closed) throw new SocketException("closed");
            if (len == 0) return;
            for (int done = 0; done < len; done += CHUNK) frame(0x2, b, off + done, Math.min(CHUNK, len - done));
            raw.flush();
        }

        synchronized void frame(int opcode, byte[] b, int off, int len) throws IOException {
            raw.write(0x80 | opcode);
            int maskBit = maskRandom != null ? 0x80 : 0;
            if (len < 126) raw.write(maskBit | len);
            else if (len < 65536) { raw.write(maskBit | 126); raw.write(len >> 8); raw.write(len); }
            else { raw.write(maskBit | 127); for (int i = 7; i >= 0; i--) raw.write(i >= 4 ? 0 : len >>> (8 * i)); }
            if (maskRandom == null) { raw.write(b, off, len); return; }
            byte[] mask = new byte[4];
            maskRandom.nextBytes(mask);
            raw.write(mask);
            byte[] m = new byte[len];
            for (int i = 0; i < len; i++) m[i] = (byte) (b[off + i] ^ mask[i & 3]);
            raw.write(m);
        }

        synchronized void control(int opcode, byte[] payload) {
            if (closed) return;
            try { frame(opcode, payload, 0, payload.length); raw.flush(); } catch (IOException ignored) { }
        }

        @Override public synchronized void flush() throws IOException { if (!closed) raw.flush(); }

        synchronized void closeFrame() { control(0x8, new byte[0]); closed = true; }
    }

    /**
     * Reads the frames back into a plain byte stream. Keeps its place across read timeouts (the relay code reads with
     * short timeouts and tries again), answers pings, and ends at a close frame.
     */
    private static final class Input extends InputStream {
        private final InputStream raw;
        private final Output out;
        private final byte[] hdr = new byte[14];
        private int hdrGot, hdrNeed = 2;
        private long remaining;
        private final byte[] mask = new byte[4];
        private boolean masked;
        private long maskPos;
        private int opcode;
        private byte[] ctrl;
        private int ctrlGot;
        private boolean eof;

        Input(InputStream raw, Output out) { this.raw = raw; this.out = out; }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public synchronized int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (true) {
                if (eof) return -1;
                if (ctrl != null) {
                    while (ctrlGot < ctrl.length) { int n = raw.read(ctrl, ctrlGot, ctrl.length - ctrlGot); if (n < 0) { eof = true; return -1; } ctrlGot += n; }
                    if (masked) for (int i = 0; i < ctrl.length; i++) ctrl[i] ^= mask[i & 3];
                    byte[] payload = ctrl;
                    ctrl = null;
                    // The other side is done sending. Like a TCP half-close, this side may still finish what it's
                    // sending; its own close frame goes out when it closes.
                    if (opcode == 0x8) { eof = true; return -1; }
                    if (opcode == 0x9) out.control(0xA, payload); // ping → pong
                    continue;
                }
                if (remaining > 0) {
                    int n = raw.read(b, off, (int) Math.min(len, remaining));
                    if (n < 0) { eof = true; return -1; }
                    if (masked) for (int i = 0; i < n; i++) b[off + i] ^= mask[(int) ((maskPos + i) & 3)];
                    maskPos += n;
                    remaining -= n;
                    return n;
                }
                if (!header()) { eof = true; return -1; }
            }
        }

        /** Reads (the rest of) a frame header; false at the end of the stream. */
        private boolean header() throws IOException {
            while (hdrGot < hdrNeed) {
                int n = raw.read(hdr, hdrGot, hdrNeed - hdrGot);
                if (n < 0) return false;
                hdrGot += n;
                if (hdrGot == 2) {
                    int l7 = hdr[1] & 0x7f;
                    hdrNeed = 2 + (l7 == 126 ? 2 : l7 == 127 ? 8 : 0) + ((hdr[1] & 0x80) != 0 ? 4 : 0);
                }
            }
            opcode = hdr[0] & 0x0f;
            masked = (hdr[1] & 0x80) != 0;
            int l7 = hdr[1] & 0x7f, p = 2;
            long length;
            if (l7 == 126) { length = (hdr[2] & 0xff) << 8 | (hdr[3] & 0xff); p = 4; }
            else if (l7 == 127) { length = 0; for (int i = 0; i < 8; i++) length = length << 8 | (hdr[2 + i] & 0xff); p = 10; }
            else length = l7;
            if (masked) System.arraycopy(hdr, p, mask, 0, 4);
            hdrGot = 0;
            hdrNeed = 2;
            if (length < 0) throw new IOException("bad frame");
            if (opcode >= 0x8) {
                if (length > 125) throw new IOException("bad control frame");
                ctrl = new byte[(int) length];
                ctrlGot = 0;
            } else {
                remaining = length;
                maskPos = 0;
            }
            return true;
        }
    }

    // ----------------------------------------------------------------- Socket

    @Override public InputStream getInputStream() { return in; }
    @Override public OutputStream getOutputStream() { return out; }
    @Override public void setSoTimeout(int ms) throws SocketException { inner.setSoTimeout(ms); }
    @Override public int getSoTimeout() throws SocketException { return inner.getSoTimeout(); }
    @Override public void setTcpNoDelay(boolean on) throws SocketException { inner.setTcpNoDelay(on); }
    @Override public void setKeepAlive(boolean on) throws SocketException { inner.setKeepAlive(on); }
    @Override public InetAddress getInetAddress() { return inner.getInetAddress(); }
    @Override public int getPort() { return inner.getPort(); }
    @Override public SocketAddress getRemoteSocketAddress() { return inner.getRemoteSocketAddress(); }
    @Override public InetAddress getLocalAddress() { return inner.getLocalAddress(); }
    @Override public boolean isConnected() { return inner.isConnected(); }
    @Override public boolean isClosed() { return closed || inner.isClosed(); }
    /** Nothing more is read; unlike TCP, nothing is sent for it (the other direction may still be in use). */
    @Override public void shutdownInput() { }
    /** Done sending: a close frame, which the other side reads as the end of the stream. */
    @Override public void shutdownOutput() { closeFrameQuietly(); }
    @Override public void connect(SocketAddress endpoint, int timeout) throws IOException { throw new SocketException("already connected"); }

    private void closeFrameQuietly() { out.closeFrame(); }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        out.closeFrame();
        inner.close();
    }

    @Override public String toString() { return "WsSocket[" + (client ? "to " : "from ") + inner.getRemoteSocketAddress() + "]"; }

    private static void closeQuietly(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }
    // end of WsSocket
}
