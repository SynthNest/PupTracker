package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.puptracker.relay.PupRelay;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLSocket;

/** Reaching the relay as secure web traffic (2.8): TLS + WebSocket on the relay's usual port, or on 443. */
public class WebRelayTest {
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
    private PupRelay relay;
    private InetSocketAddress at;
    private final List<AutoCloseable> open = new ArrayList<>();

    @Before public void startRelay() throws IOException {
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
        RelayTransport.reset();
        RelayTransport.webPort = RelayTransport.WEB_PORT;
    }

    @After public void stopRelay() {
        for (AutoCloseable c : open) try { c.close(); } catch (Exception ignored) { }
        relay.close();
        RelayTransport.reset();
        RelayTransport.webPort = RelayTransport.WEB_PORT;
    }

    /** The class is written once and kept in both places: the relay runs as one file, the app can't use relay code. */
    @Test public void theAppAndTheRelayHaveTheSameWsSocket() throws Exception {
        String app = new String(Files.readAllBytes(new File("src/main/java/com/puptracker/app/sync/WsSocket.java").toPath()), StandardCharsets.UTF_8);
        String rel = new String(Files.readAllBytes(new File("../relay/src/com/puptracker/relay/PupRelay.java").toPath()), StandardCharsets.UTF_8);
        assertEquals(body(app, "public final class WsSocket"), body(rel, "public static final class WsSocket"));
    }

    private static String body(String text, String start) {
        int a = text.indexOf(start), b = text.indexOf("// end of WsSocket");
        assertTrue(a > 0 && b > a);
        StringBuilder sb = new StringBuilder();
        for (String line : text.substring(text.indexOf('\n', a) + 1, b).split("\n")) sb.append(line.trim()).append('\n');
        return sb.toString();
    }

    @Test public void theRelayCheckWorksAsWebTraffic() throws Exception {
        RelayTransport.prefer(at, RelayTransport.Way.WEB);
        RelayLink.check(at, 5000);
        assertEquals(1, relay.webConnections());
        assertEquals(RelayTransport.Way.WEB, RelayTransport.preferred(at));
    }

    /** One phone plain, the other as web traffic: they still meet, and a fresh-keyed sync and a big file go through. */
    @Test public void aPlainPhoneAndAWebPhoneMeetAndSync() throws Exception {
        byte[] token = RelayLink.token(key);
        // Same relay, two "phones": the web one knows it by another name, so it can be told to use the web way.
        InetSocketAddress webAt = otherName(relay.port());
        RelayTransport.prefer(webAt, RelayTransport.Way.WEB);
        final long deadline = System.currentTimeMillis() + 10_000;
        final Socket[] s = new Socket[2];
        Thread t = new Thread(() -> s[1] = RelayLink.meetAny(Collections.singletonList(webAt), token, phone(), deadline, new AtomicBoolean(), null));
        t.start();
        Thread.sleep(1200); // the web phone waits at the relay first, reading with short timeouts meanwhile
        s[0] = RelayLink.meetAny(Collections.singletonList(at), token, phone(), deadline, new AtomicBoolean(), null);
        t.join(15_000);
        assertNotNull(s[0]);
        assertNotNull(s[1]);
        assertTrue("the waiting phone came as web traffic", s[1] instanceof WsSocket);
        open.add(s[0]);
        open.add(s[1]);
        s[0].setSoTimeout(20_000);
        s[1].setSoTimeout(20_000);
        final AtomicInteger syncs = new AtomicInteger();
        final SyncProtocol.Host host = new SyncProtocol.Host() {
            @Override public String pairingCode() { return null; }
            @Override public byte[] sharedKey() { return key.clone(); }
            @Override public void onPairingFailure() { }
            @Override public String onPaired(byte[] k, String info) { throw new AssertionError("no pairing here"); }
            @Override public String onSync(String payload) { syncs.incrementAndGet(); return "merged:" + payload.length(); }
            @Override public byte[] onMedia(String id) { return "ph-abcdefgh1234".equals(id) ? new byte[300_000] : null; }
        };
        final AtomicReference<Throwable> err = new AtomicReference<>();
        Thread tb = new Thread(() -> {
            try {
                assertEquals(RemoteLink.ROLE_HOST, RemoteLink.negotiate(s[1].getInputStream(), s[1].getOutputStream(), key, false, new RemoteLink.ReplayCache(10), random));
                RemoteLink.serveLoop(s[1].getInputStream(), s[1].getOutputStream(), host, random, 1000);
            } catch (Throwable x) { err.set(x); }
            finally { RelayLink.close(s[1]); }
        });
        tb.start();
        assertEquals(RemoteLink.ROLE_CLIENT, RemoteLink.negotiate(s[0].getInputStream(), s[0].getOutputStream(), key, true, new RemoteLink.ReplayCache(10), random));
        byte[] k = SyncProtocol.freshKey(s[0].getInputStream(), s[0].getOutputStream(), key, random);
        StringBuilder big = new StringBuilder();
        while (big.length() < 250_000) big.append("{\"task\":\"Kneel and wait\",\"pts\":5},");
        assertEquals("merged:" + big.length(), SyncProtocol.sync(s[0].getInputStream(), s[0].getOutputStream(), k, big.toString(), random));
        assertArrayEquals(new byte[300_000], SyncProtocol.fetchMedia(s[0].getInputStream(), s[0].getOutputStream(), k, "ph-abcdefgh1234", random));
        RelayLink.close(s[0]);
        tb.join(30_000);
        if (err.get() != null) throw new AssertionError(err.get());
        assertEquals(1, syncs.get());
        assertEquals(1, relay.matches());
        assertTrue(relay.webConnections() >= 1);
    }

    private byte[] phone() { return SyncCrypto.randomBytes(random, RelayLink.PHONE_LEN); }

    private static InetSocketAddress otherName(int port) throws IOException {
        return new InetSocketAddress(InetAddress.getByAddress("relay-by-web", new byte[]{127, 0, 0, 1}), port);
    }

    private static final class Heard implements RelayLine.Handler {
        final LinkedBlockingQueue<Boolean> states = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Object[]> letters = new LinkedBlockingQueue<>();
        @Override public void onState(RelayLine line, boolean connected, String problem) { states.add(connected); }
        @Override public void onPresence(RelayLine line, String inbox, boolean present) { }
        @Override public void onLetter(RelayLine line, String inbox, byte[] id, int slot, byte[] blob) { letters.add(new Object[]{inbox, slot, blob}); }
    }

    /** The always-on line works as web traffic too: a letter from a plain phone arrives on a web phone. */
    @Test public void aLetterReachesAPhoneWhoseLineIsWebTraffic() throws Exception {
        String a = "d-aaaa", b = "d-bbbb";
        // The web phone knows the relay by another name, so the two lines here use different ways.
        InetSocketAddress webAt = otherName(relay.port());
        RelayTransport.prefer(webAt, RelayTransport.Way.WEB);
        Heard hb = new Heard(), ha = new Heard();
        RelayLine lb = new RelayLine("b", () -> Collections.singletonList(webAt), 8, hb);
        lb.setInterest(Collections.singletonList(Mailbox.interest(key, b)), Collections.singletonList(Mailbox.inbox(Mailbox.claim(key, a))));
        open.add(lb::close);
        lb.start();
        assertEquals(Boolean.TRUE, hb.states.poll(8, TimeUnit.SECONDS));
        RelayLine la = new RelayLine("a", () -> Collections.singletonList(at), 8, ha);
        la.setInterest(Collections.singletonList(Mailbox.interest(key, a)), Collections.singletonList(Mailbox.inbox(Mailbox.claim(key, b))));
        open.add(la::close);
        la.start();
        assertEquals(Boolean.TRUE, ha.states.poll(8, TimeUnit.SECONDS));
        byte[] blob = new byte[200_000];
        random.nextBytes(blob);
        la.post(Mailbox.inbox(Mailbox.claim(key, b)), Mailbox.postPass(key, b), true, Mailbox.SLOT_SYNC, blob, 8000);
        Object[] got = hb.letters.poll(8, TimeUnit.SECONDS);
        assertNotNull(got);
        assertArrayEquals(blob, (byte[]) got[2]);
        assertTrue(relay.webConnections() >= 1);
    }

    /** A network that lets the connection start but never passes the relay's answer: the next try goes as web traffic. */
    @Test public void aSilentNetworkMovesToTheWebWay() throws Exception {
        try (ServerSocket blackHole = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                List<Socket> held = new ArrayList<>();
                try { while (true) held.add(blackHole.accept()); } catch (IOException ignored) { }
                for (Socket s : held) RelayLink.close(s);
            });
            t.setDaemon(true);
            t.start();
            InetSocketAddress hole = new InetSocketAddress(InetAddress.getLoopbackAddress(), blackHole.getLocalPort());
            RelayTransport.webPort = relay.port(); // "443" is the real relay here
            RelayLink.check(hole, 1500);           // plain: silence; web on the same port: silence; web on "443": the relay
            assertEquals(RelayTransport.Way.WEB_443, RelayTransport.preferred(hole));
            assertEquals(1, relay.webConnections());
        }
    }

    /**
     * 2.9.11: the relay itself also answers on "443" (some home routers forward outside 443 only to port 443), so
     * a phone whose network blocks the relay's port gets in there, as web traffic, to the very same relay.
     */
    @Test public void theRelayAlsoAnsweringOn443LetsBlockedPhonesIn() throws Exception {
        assertTrue(relay.alsoListen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)));
        int extra = relay.extraPorts().get(0);
        assertTrue(extra != relay.port());
        try (ServerSocket blackHole = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                List<Socket> held = new ArrayList<>();
                try { while (true) held.add(blackHole.accept()); } catch (IOException ignored) { }
                for (Socket s : held) RelayLink.close(s);
            });
            t.setDaemon(true);
            t.start();
            InetSocketAddress hole = new InetSocketAddress(InetAddress.getLoopbackAddress(), blackHole.getLocalPort());
            RelayTransport.webPort = extra;
            RelayLink.check(hole, 1500);
            assertEquals(RelayTransport.Way.WEB_443, RelayTransport.preferred(hole));
            assertEquals(1, relay.webConnections());
        }
        // The plain page answers there too, and closing the relay closes that port as well.
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), extra)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write("GET / HTTP/1.0\r\nHost: relay\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            String answer = new String(readAll(s.getInputStream()), StandardCharsets.UTF_8);
            assertTrue(answer, answer.startsWith("HTTP/1.1 200"));
        }
        relay.close();
        boolean refused = false;
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), extra), 2000); }
        catch (IOException e) { refused = true; }
        assertTrue("port " + extra + " closed with the relay", refused);
    }

    /** Another program already has the port: the relay goes on without it. */
    @Test public void aTakenExtraPortIsSkipped() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertFalse(relay.alsoListen(new InetSocketAddress(InetAddress.getLoopbackAddress(), taken.getLocalPort())));
            assertTrue(relay.extraPorts().isEmpty());
        }
        RelayLink.check(at, 3000);
        assertEquals(RelayTransport.Way.PLAIN, RelayTransport.preferred(at));
    }

    /** When the relay's port can't be reached at all, the 443 way is tried straight away. */
    @Test public void aBlockedPortGoesStraightTo443() throws Exception {
        int closed;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { closed = ss.getLocalPort(); }
        InetSocketAddress blocked = new InetSocketAddress(InetAddress.getLoopbackAddress(), closed);
        RelayTransport.webPort = relay.port();
        long t0 = System.currentTimeMillis();
        RelayLink.check(blocked, 3000);
        assertTrue(System.currentTimeMillis() - t0 < 3000);
        assertEquals(RelayTransport.Way.WEB_443, RelayTransport.preferred(blocked));
    }

    /** App updates come over TLS too, and the relay keeps its certificate across restarts. */
    @Test public void updatesComeOverTlsAndTheCertificateStays() throws Exception {
        File dir = Files.createTempDirectory("pup-web").toFile();
        File updates = new File(dir, "updates");
        assertTrue(updates.mkdirs());
        Files.write(new File(updates, "latest.json").toPath(), "{\"versionCode\":99}".getBytes(StandardCharsets.UTF_8));
        relay.close();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().keepIn(new File(dir, "data")).serveUpdatesFrom(updates).start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
        byte[] first;
        try (Socket s = RelayTransport.openWay(at, RelayTransport.Way.WEB, 5000, false)) {
            assertTrue(s instanceof SSLSocket);
            first = ((SSLSocket) s).getSession().getPeerCertificates()[0].getEncoded();
            s.getOutputStream().write("GET /pup-update/latest.json HTTP/1.0\r\nHost: relay\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            String answer = new String(readAll(s.getInputStream()), StandardCharsets.UTF_8);
            assertTrue(answer, answer.startsWith("HTTP/1.1 200"));
            assertTrue(answer.endsWith("{\"versionCode\":99}"));
        }
        assertTrue(new File(dir, "data/tls.p12").isFile());
        relay.close();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().keepIn(new File(dir, "data")).start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
        try (Socket s = RelayTransport.openWay(at, RelayTransport.Way.WEB, 5000, false)) {
            assertArrayEquals("same certificate after a restart", first, ((SSLSocket) s).getSession().getPeerCertificates()[0].getEncoded());
        }
    }

    /** Inside TLS only web requests are taken: the relay's own protocols there need the WebSocket. */
    @Test public void tlsWithoutAWebSocketOnlyServesWebRequests() throws Exception {
        try (Socket s = RelayTransport.openWay(at, RelayTransport.Way.WEB, 5000, false)) {
            s.setSoTimeout(3000);
            s.getOutputStream().write(RelayLink.hello(new byte[RelayLink.TOKEN_LEN], new byte[RelayLink.PHONE_LEN]));
            s.getOutputStream().flush();
            int b;
            try { b = s.getInputStream().read(); } catch (IOException e) { b = -1; }
            assertEquals(-1, b);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
