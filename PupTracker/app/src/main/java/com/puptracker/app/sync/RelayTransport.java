package com.puptracker.app.sync;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How this phone reaches a relay computer (2.8). Plain Java, so tests run on a PC.
 *
 * <ul>
 *   <li><b>Plain</b>: a direct connection to the relay's port, as every version has done.</li>
 *   <li><b>Web</b>: the same port, but dressed as secure web traffic (TLS, then a WebSocket: {@link WsSocket}). For
 *       networks that let a connection start but drop anything that doesn't look like web browsing.</li>
 *   <li><b>Web on 443</b>: the same, on the web's own port, for networks that block every other port. Works when the
 *       relay's router also passes port 443 on to the relay computer.</li>
 * </ul>
 * Each relay remembers the way that last worked. When a way fails after connecting (the relay never answered), the
 * next try uses the next way; when a connection can't even be made, the 443 way is tried straight away. Nothing about
 * security changes: what's inside is the same in every way (see WsSocket).
 */
public final class RelayTransport {
    public enum Way { PLAIN, WEB, WEB_443 }

    public static final int WEB_PORT = 443;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Way> preferred = new ConcurrentHashMap<>();
    private static final Map<Socket, Way> ways = Collections.synchronizedMap(new WeakHashMap<>());
    /** Debug builds (a test-web-relay file): start with the web way, to try it on emulators. */
    public static volatile boolean forceWeb;
    /** Tests: the port to use for the "web on 443" way (a test relay can't take 443). */
    static volatile int webPort = WEB_PORT;

    private RelayTransport() {}

    private static String id(InetSocketAddress relay) { return relay.getHostString() + ":" + relay.getPort(); }

    /** The way that last worked with this relay (plain until something else had to be used). */
    public static Way preferred(InetSocketAddress relay) {
        Way w = preferred.get(id(relay));
        if (w == null) w = learned(relay);
        return w != null ? w : forceWeb ? Way.WEB : Way.PLAIN;
    }

    /** What the current network taught about each relay's way, kept across restarts (2.15.0). Null: nothing kept. */
    public static volatile NetMemory memory;

    private static Way learned(InetSocketAddress relay) {
        NetMemory m = memory;
        String s = m == null ? null : m.way(id(relay));
        if (s == null) return null;
        try { return Way.valueOf(s); } catch (IllegalArgumentException e) { return null; }
    }

    private static void note(InetSocketAddress relay, Way w) {
        preferred.put(id(relay), w);
        NetMemory m = memory;
        if (m != null) m.noteWay(id(relay), w.name());
    }

    /** How this connection was made, or null when it didn't come from here. */
    public static Way wayOf(Socket s) { return s == null ? null : ways.get(s); }

    /** The relay answered on this connection: use the same way next time. */
    public static void worked(InetSocketAddress relay, Socket s) {
        Way w = wayOf(s);
        if (w != null) note(relay, w);
    }

    /** The connection was made, but the relay never answered properly: next time, try the next way. */
    public static void failed(InetSocketAddress relay, Socket s) {
        Way w = wayOf(s);
        if (w == null) return;
        Way[] all = Way.values();
        note(relay, all[(w.ordinal() + 1) % all.length]);
    }

    /** Tests: start with this way. */
    static void prefer(InetSocketAddress relay, Way w) { preferred.put(id(relay), w); }

    /** Forget what was learned this run (a new network: what it taught before, if anything, is used instead). */
    public static void reset() { preferred.clear(); }

    /**
     * A connection to the relay, the preferred way first. When a way can't connect at all, the 443 way and then the
     * plain way are tried (each once). {@code webSocket} false: TLS only, for plain HTTP requests (app updates).
     */
    public static Socket open(InetSocketAddress relay, int timeoutMs, boolean webSocket) throws IOException {
        List<Way> order = new ArrayList<>();
        order.add(preferred(relay));
        if (relay.getPort() != webPort && !order.contains(Way.WEB_443)) order.add(Way.WEB_443);
        if (!order.contains(Way.PLAIN)) order.add(Way.PLAIN);
        long deadline = System.currentTimeMillis() + Math.max(timeoutMs, 1000) * 2L;
        IOException last = null;
        for (Way w : order) {
            if (w == Way.WEB_443 && relay.getPort() == webPort) continue;
            int left = (int) Math.min(timeoutMs, deadline - System.currentTimeMillis());
            if (left < 500) break;
            try {
                Socket s = openWay(relay, w, left, webSocket);
                ways.put(s, w);
                return s;
            } catch (IOException e) { last = e; }
        }
        throw last != null ? last : new IOException("unreachable");
    }

    static Socket openWay(InetSocketAddress relay, Way w, int timeoutMs, boolean webSocket) throws IOException {
        InetSocketAddress to = w == Way.WEB_443 ? new InetSocketAddress(relay.getAddress(), webPort) : relay;
        if (to.isUnresolved()) throw new IOException("unresolved");
        Socket plain = new Socket();
        try {
            plain.connect(to, timeoutMs);
            plain.setTcpNoDelay(true);
            if (w == Way.PLAIN) return plain;
            String host = relay.getHostString();
            if (!webSocket) return WsSocket.tlsClient(plain, host, to.getPort(), timeoutMs);
            return WsSocket.connect(plain, host, to.getPort(), timeoutMs, RANDOM);
        } catch (IOException e) {
            try { plain.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    /** One exchange with a relay. */
    public interface Attempt<T> { T run(Socket s) throws IOException; }

    /**
     * Run an exchange, moving on to the next way when the relay doesn't answer on one (up to every way once). A relay
     * that says no ({@link RelayKey.Refused}) did answer: that way works, and the refusal is passed on.
     */
    public static <T> T attempt(InetSocketAddress relay, int timeoutMs, boolean webSocket, Attempt<T> a) throws IOException {
        IOException last = null;
        for (int i = 0; i < Way.values().length; i++) {
            Socket s;
            try { s = open(relay, timeoutMs, webSocket); }
            catch (IOException e) { throw last != null ? last : e; }
            try {
                T r = a.run(s);
                worked(relay, s);
                return r;
            } catch (RelayKey.Refused e) {
                worked(relay, s);
                throw e;
            } catch (IOException e) {
                failed(relay, s);
                last = e;
            } finally {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
        throw last;
    }
}
