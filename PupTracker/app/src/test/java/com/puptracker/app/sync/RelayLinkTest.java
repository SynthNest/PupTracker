package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.puptracker.relay.PupRelay;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** The phones' side of the relay (RelayLink) against the real relay program (relay/PupRelay.java). */
public class RelayLinkTest {
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
    private PupRelay relay;
    private InetSocketAddress at;

    @Before public void startRelay() throws IOException {
        No443.on();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
    }

    @After public void stopRelay() { relay.close(); No443.off(); }

    private byte[] phone() { return SyncCrypto.randomBytes(random, RelayLink.PHONE_LEN); }

    /** Two phones go to the relays at once; returns what each got. */
    private Socket[] meet(final List<InetSocketAddress> a, final byte[] tokenA, final List<InetSocketAddress> b, final byte[] tokenB, long ms) throws Exception {
        final byte[] pa = phone(), pb = phone();
        final long deadline = System.currentTimeMillis() + ms;
        final Socket[] out = new Socket[2];
        Thread t = new Thread(() -> out[1] = RelayLink.meetAny(b, tokenB, pb, deadline, new AtomicBoolean(), null));
        t.start();
        out[0] = RelayLink.meetAny(a, tokenA, pa, deadline, new AtomicBoolean(), null);
        t.join(ms + 5000);
        return out;
    }

    private static void close(Socket... ss) { for (Socket s : ss) if (s != null) RelayLink.close(s); }

    @Test public void tokenIsTheSameOnBothPhonesAndIsNotTheKey() throws Exception {
        byte[] t = RelayLink.token(key);
        assertEquals(32, t.length);
        assertTrue(Arrays.equals(t, RelayLink.token(key.clone())));
        assertTrue(!Arrays.equals(t, key));
        assertTrue(!Arrays.equals(t, RelayLink.token(SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES))));
    }

    @Test public void phonesMeetThroughTheRelayAndTheEncryptedSyncRuns() throws Exception {
        byte[] token = RelayLink.token(key);
        final Socket[] s = meet(Collections.singletonList(at), token, Collections.singletonList(at), token.clone(), 8000);
        assertNotNull(s[0]);
        assertNotNull(s[1]);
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
            @Override public boolean onKnock(byte[] frame) { return false; }
            @Override public String onAddresses(String info) { return "PUPA1\nport 47391\nat 5\n"; }
        };
        final AtomicReference<Throwable> err = new AtomicReference<>();
        final AtomicInteger served = new AtomicInteger(-1);
        Thread tb = new Thread(() -> {
            try {
                assertEquals(RemoteLink.ROLE_HOST, RemoteLink.negotiate(s[1].getInputStream(), s[1].getOutputStream(), key, false, new RemoteLink.ReplayCache(10), random));
                served.set(RemoteLink.serveLoop(s[1].getInputStream(), s[1].getOutputStream(), host, random, 1000));
            } catch (Throwable t) { err.set(t); }
            finally { close(s[1]); }
        });
        tb.start();
        assertEquals(RemoteLink.ROLE_CLIENT, RemoteLink.negotiate(s[0].getInputStream(), s[0].getOutputStream(), key, true, new RemoteLink.ReplayCache(10), random));
        StringBuilder big = new StringBuilder();
        while (big.length() < 250_000) big.append("{\"task\":\"Kneel and wait\",\"pts\":5},");
        assertEquals("merged:" + big.length(), SyncProtocol.sync(s[0].getInputStream(), s[0].getOutputStream(), key, big.toString(), random));
        assertEquals(300_000, SyncProtocol.fetchMedia(s[0].getInputStream(), s[0].getOutputStream(), key, "ph-abcdefgh1234", random).length);
        close(s[0]);
        tb.join(30_000);
        if (err.get() != null) throw new AssertionError(err.get());
        assertEquals(1, syncs.get());
        assertEquals(2, served.get());
        assertEquals(1, relay.matches());
    }

    @Test public void differentPairsAreNeverJoined() throws Exception {
        Socket[] s = meet(Collections.singletonList(at), RelayLink.token(key), Collections.singletonList(at), RelayLink.token(SyncCrypto.randomBytes(random, 32)), 1500);
        assertNull(s[0]);
        assertNull(s[1]);
        assertEquals(0, relay.matches());
    }

    @Test public void aPhoneIsNeverJoinedToItself() throws Exception {
        final byte[] token = RelayLink.token(key), me = phone();
        final long deadline = System.currentTimeMillis() + 1500;
        final Socket[] out = new Socket[2];
        Thread t = new Thread(() -> out[1] = RelayLink.meetAny(Collections.singletonList(at), token, me, deadline, new AtomicBoolean(), null));
        t.start();
        out[0] = RelayLink.meetAny(Collections.singletonList(at), token, me, deadline, new AtomicBoolean(), null);
        t.join(5000);
        assertNull(out[0]);
        assertNull(out[1]);
        assertEquals(0, relay.matches());
    }

    @Test public void phonesThatReachTheRelayTwiceStillEndUpOnOneConnection() throws Exception {
        byte[] token = RelayLink.token(key);
        // Like a relay with an IPv6 and an IPv4 address: both phones connect to it twice.
        Socket[] s = meet(Arrays.asList(at, at), token, Arrays.asList(at, at), token, 6000);
        assertNotNull(s[0]);
        assertNotNull(s[1]);
        assertEquals(1, relay.matches());
        s[0].getOutputStream().write(42);
        s[1].setSoTimeout(3000);
        assertEquals(42, s[1].getInputStream().read());
        close(s);
    }

    @Test public void twoRelaysBothPhonesPickTheSameOne() throws Exception {
        PupRelay second = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().start();
        try {
            InetSocketAddress at2 = new InetSocketAddress(InetAddress.getLoopbackAddress(), second.port());
            byte[] token = RelayLink.token(key);
            for (int round = 0; round < 3; round++) {
                Socket[] s = meet(Arrays.asList(at, at2), token, Arrays.asList(at2, at), token, 6000);
                assertNotNull(s[0]);
                assertNotNull(s[1]);
                s[0].getOutputStream().write(7 + round);
                s[1].setSoTimeout(3000);
                assertEquals(7 + round, s[1].getInputStream().read());
                close(s);
                Thread.sleep(PupRelay.DUPLICATE_MS + 200); // the next meeting, like the next half-minute slot
            }
        } finally {
            second.close();
        }
    }

    @Test public void aPhoneWaitingTooLongIsSentAway() throws Exception {
        relay.waitMs = 600;
        Socket s = new Socket();
        s.connect(at, 2000);
        s.setSoTimeout(5000);
        s.getOutputStream().write(RelayLink.hello(RelayLink.token(key), phone()));
        InputStream in = s.getInputStream();
        assertEquals('W', in.read());
        assertEquals('X', in.read());
        assertEquals(PupRelay.NO_TIMEOUT, in.read());
        assertEquals(-1, in.read());
        close(s);
    }

    @Test public void garbageIsDroppedWithoutAWord() throws Exception {
        Socket s = new Socket();
        s.connect(at, 2000);
        s.setSoTimeout(5000);
        byte[] junk = new byte[PupRelay.HELLO_LEN];
        random.nextBytes(junk);
        junk[0] = 'Z';
        s.getOutputStream().write(junk);
        assertEquals(-1, s.getInputStream().read());
        close(s);
    }

    @Test public void stoppingGivesUpRightAway() throws Exception {
        final AtomicBoolean stop = new AtomicBoolean();
        long t0 = System.currentTimeMillis();
        new Thread(() -> { try { Thread.sleep(400); } catch (InterruptedException ignored) { } stop.set(true); }).start();
        assertNull(RelayLink.meetAny(Collections.singletonList(at), RelayLink.token(key), phone(), t0 + 20_000, stop, null));
        assertTrue(System.currentTimeMillis() - t0 < 3000);
    }

    @Test public void checkSaysWhetherTheRelayIsThere() throws Exception {
        assertTrue(RelayLink.check(at, 3000) >= 0);
        int free;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { free = ss.getLocalPort(); }
        try {
            RelayLink.check(new InetSocketAddress(InetAddress.getLoopbackAddress(), free), 1500);
            fail("nothing listens there");
        } catch (IOException expected) { }
        RelayLink.Outcome o = new RelayLink.Outcome();
        assertNull(RelayLink.meet(new InetSocketAddress(InetAddress.getLoopbackAddress(), free), RelayLink.token(key), phone(), System.currentTimeMillis() + 1500, new AtomicBoolean(), o));
        assertTrue(!o.reached);
    }

    @Test public void aBrowserGetsAPageSayingItRuns() throws Exception {
        try (Socket s = new Socket()) {
            s.connect(at, 2000);
            s.setSoTimeout(5000);
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] all = new byte[8192];
            int n = 0, r;
            while ((r = s.getInputStream().read(all, n, all.length - n)) > 0) n += r;
            String page = new String(all, 0, n, StandardCharsets.UTF_8);
            assertTrue(page.startsWith("HTTP/1.1 200 OK"));
            assertTrue(page.contains("Relay is running"));
        }
    }

    @Test public void addressesCarryTheRelays() {
        assertEquals("[2001:db8::5]:48400", RemoteLink.relayAddress("2001:db8::5"));
        assertEquals("[2001:db8::5]:9000", RemoteLink.relayAddress("[2001:db8::5]:9000"));
        assertEquals("home.example.net:48400", RemoteLink.relayAddress("Home.Example.net"));
        assertEquals("203.0.113.5:48400", RemoteLink.relayAddress("203.0.113.5"));
        assertNull(RemoteLink.relayAddress("http://evil/"));
        assertNull(RemoteLink.relayAddress("[2001:db8::5]:99999"));
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 47391;
        i.relays.add("[2001:db8::5]:48400");
        i.at = 7;
        assertTrue(!i.isEmpty());
        String text = RemoteLink.format(i);
        RemoteLink.Info back = RemoteLink.parse(text + "relay home.example.net\nrelay bad bad\nrelay a.example:1\nrelay b.example:2\n", false);
        assertNotNull(back);
        assertEquals(Arrays.asList("[2001:db8::5]:48400", "home.example.net:48400", "a.example:1"), back.relays); // at most 3
        assertTrue(!back.samePlaces(i));
        assertTrue(RemoteLink.parse(text, false).samePlaces(i));
    }
}
