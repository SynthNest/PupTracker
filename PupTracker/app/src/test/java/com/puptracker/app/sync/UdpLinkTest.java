package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class UdpLinkTest {
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
    private static final InetAddress LOOP = InetAddress.getLoopbackAddress();

    @After public void noLoss() { UdpLink.testLoss = 0; }

    @Test public void helloChecksTheKeyAndEveryByte() throws Exception {
        byte[] mine = SyncCrypto.randomBytes(random, UdpLink.NONCE), echo = SyncCrypto.randomBytes(random, UdpLink.NONCE);
        byte[] h = UdpLink.hello(key, mine, echo);
        assertEquals(UdpLink.HELLO_LEN, h.length);
        byte[][] r = UdpLink.readHello(key, h, 0, h.length);
        assertNotNull(r);
        assertArrayEquals(mine, r[0]);
        assertArrayEquals(echo, r[1]);

        byte[] first = UdpLink.readHello(key, UdpLink.hello(key, mine, null), 0, UdpLink.HELLO_LEN)[1];
        assertArrayEquals(new byte[UdpLink.NONCE], first); // nothing heard yet: echoes zeros

        byte[] other = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
        assertNull(UdpLink.readHello(other, h, 0, h.length));
        for (int i = 0; i < h.length; i++) {
            byte[] t = h.clone();
            t[i] ^= 1;
            assertNull("byte " + i, UdpLink.readHello(key, t, 0, t.length));
        }
        assertNull(UdpLink.readHello(key, h, 0, h.length - 1));
        byte[] padded = new byte[h.length + 3];
        System.arraycopy(h, 0, padded, 3, h.length);
        assertNotNull(UdpLink.readHello(key, padded, 3, h.length));
    }

    @Test public void eachPairingGetsItsOwnPort() {
        int p = UdpLink.portFor(key);
        assertEquals(p, UdpLink.portFor(key.clone()));
        assertTrue(p >= UdpLink.PORT_BASE && p < UdpLink.PORT_BASE + UdpLink.PORT_SPAN);
        int differ = 0;
        for (int i = 0; i < 20; i++) if (UdpLink.portFor(SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES)) != p) differ++;
        assertTrue(differ >= 18);
    }

    @Test public void placesSayWhetherThePhoneSpeaksUdp() {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 47391;
        i.udpPort = UdpLink.PORT;
        i.addrs.add("8.8.4.4");
        RemoteLink.Info p = RemoteLink.parse(RemoteLink.format(i), false);
        assertEquals(UdpLink.PORT, p.udpPort);
        assertTrue(p.samePlaces(i));
        RemoteLink.Info old = RemoteLink.parse("PUPA1\nport 47391\npunch 47393\naddr 8.8.4.4\nat 5\n", false);
        assertEquals(0, old.udpPort); // before 2.3: TCP only
        assertTrue(!old.samePlaces(i));
        assertEquals(0, RemoteLink.parse("PUPA1\nport 47391\nudp 80\n", false).udpPort);
        assertEquals(0, RemoteLink.parse("PUPA1\nport 47391\nudp lots\n", false).udpPort);
    }

    /** Both phones punch at once; returns { phone A's stream, phone B's stream }. */
    private UdpLink.Conn[] meet(byte[] keyA, byte[] keyB, long ms) throws Exception {
        DatagramSocket a = new DatagramSocket(new InetSocketAddress(LOOP, 0));
        DatagramSocket b = new DatagramSocket(new InetSocketAddress(LOOP, 0));
        long deadline = System.currentTimeMillis() + ms;
        final AtomicReference<UdpLink.Conn> fromB = new AtomicReference<>();
        Thread tb = new Thread(() -> fromB.set(UdpLink.punch(new ArrayList<>(List.of(b)),
                List.of((InetSocketAddress) a.getLocalSocketAddress()), keyB, deadline, new AtomicBoolean(), random)));
        tb.start();
        UdpLink.Conn ca = UdpLink.punch(new ArrayList<>(List.of(a)),
                List.of((InetSocketAddress) b.getLocalSocketAddress()), keyA, deadline, new AtomicBoolean(), random);
        tb.join(ms + 3000);
        return new UdpLink.Conn[]{ca, fromB.get()};
    }

    private static byte[] readN(InputStream in, int n) throws Exception {
        byte[] out = new byte[n];
        int at = 0;
        while (at < n) {
            int r = in.read(out, at, n - at);
            if (r < 0) throw new AssertionError("ended early at " + at + " of " + n);
            at += r;
        }
        return out;
    }

    /** Both sides write at once, in odd-sized pieces; each must read exactly the other's bytes. Then A closes: B reads the end. */
    private void exchange(UdpLink.Conn a, UdpLink.Conn b, int size) throws Exception {
        final byte[] da = SyncCrypto.randomBytes(random, size), db = SyncCrypto.randomBytes(random, size / 2 + 7);
        final AtomicReference<byte[]> gotByB = new AtomicReference<>();
        final AtomicReference<Throwable> err = new AtomicReference<>();
        Thread tb = new Thread(() -> {
            try {
                Thread reader = new Thread(() -> { try { gotByB.set(readN(b.in(), da.length)); } catch (Throwable t) { err.set(t); } });
                reader.start();
                write(b.out(), db);
                reader.join();
            } catch (Throwable t) { err.set(t); }
        });
        tb.start();
        final AtomicReference<byte[]> gotByA = new AtomicReference<>();
        Thread reader = new Thread(() -> { try { gotByA.set(readN(a.in(), db.length)); } catch (Throwable t) { err.set(t); } });
        reader.start();
        write(a.out(), da);
        reader.join(120_000);
        tb.join(120_000);
        if (err.get() != null) throw new AssertionError(err.get());
        assertArrayEquals(db, gotByA.get());
        assertArrayEquals(da, gotByB.get());
        a.close();
        assertEquals(-1, b.in().read()); // the end mark arrived
        b.close();
    }

    private void write(OutputStream out, byte[] d) throws Exception {
        int at = 0, step = 1;
        while (at < d.length) {
            int n = Math.min(d.length - at, step);
            out.write(d, at, n);
            at += n;
            step = step * 3 % 7001 + 1; // 1, 4, 13, ... up to a few KB: tiny writes and big ones
        }
        out.flush();
    }

    @Test public void phonesMeetAndStreamBothWays() throws Exception {
        UdpLink.Conn[] c = meet(key, key.clone(), 5000);
        assertNotNull(c[0]);
        assertNotNull(c[1]);
        assertEquals("127.0.0.1", c[0].remoteHost());
        c[0].setReadTimeout(20_000);
        c[1].setReadTimeout(20_000);
        exchange(c[0], c[1], 600_000);
    }

    @Test public void lostPacketsAreSentAgain() throws Exception {
        UdpLink.Conn[] c = meet(key, key.clone(), 5000);
        assertNotNull(c[0]);
        assertNotNull(c[1]);
        UdpLink.testLoss = 0.15;
        c[0].setReadTimeout(30_000);
        c[1].setReadTimeout(30_000);
        exchange(c[0], c[1], 150_000);
    }

    @Test public void aWrongKeyNeverMeets() throws Exception {
        long t0 = System.currentTimeMillis();
        UdpLink.Conn[] c = meet(key, SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES), 1200);
        assertNull(c[0]);
        assertNull(c[1]);
        assertTrue(System.currentTimeMillis() - t0 < 6000);
    }

    @Test public void strangersCantSlipPacketsIn() throws Exception {
        UdpLink.Conn[] c = meet(key, key.clone(), 5000);
        assertNotNull(c[0]);
        assertNotNull(c[1]);
        // Someone else sends to A's socket from elsewhere, and a copy of a real-looking but unsigned packet.
        try (DatagramSocket evil = new DatagramSocket(new InetSocketAddress(LOOP, 0))) {
            InetSocketAddress aAddr = c[1].remote();
            byte[] junk = new byte[UdpLink.DATA_HEAD + 20 + UdpLink.TAG];
            junk[0] = UdpLink.DATA;
            for (int i = 0; i < 20; i++) evil.send(new DatagramPacket(junk, junk.length, aAddr));
            byte[] fin = new byte[UdpLink.DATA_HEAD + UdpLink.TAG];
            fin[0] = UdpLink.DATA;
            fin[UdpLink.DATA_HEAD - 1] = UdpLink.FLAG_FIN;
            evil.send(new DatagramPacket(fin, fin.length, aAddr));
        }
        c[0].setReadTimeout(10_000);
        c[1].setReadTimeout(10_000);
        exchange(c[0], c[1], 20_000); // still exactly the partner's bytes, no early end
    }

    @Test public void readTimesOutWhenNothingComes() throws Exception {
        UdpLink.Conn[] c = meet(key, key.clone(), 5000);
        assertNotNull(c[0]);
        c[0].setReadTimeout(300);
        long t0 = System.currentTimeMillis();
        try {
            c[0].in().read();
            throw new AssertionError("read returned");
        } catch (java.net.SocketTimeoutException expected) {
            assertTrue(System.currentTimeMillis() - t0 >= 250);
        }
        c[0].close();
        c[1].close();
    }

    @Test public void meetsOnTheRightSocketWhenThereAreSeveral() throws Exception {
        DatagramSocket a1 = new DatagramSocket(new InetSocketAddress(LOOP, 0));
        DatagramSocket a2 = new DatagramSocket(new InetSocketAddress(LOOP, 0));
        DatagramSocket b = new DatagramSocket(new InetSocketAddress(LOOP, 0));
        int p1 = a1.getLocalPort(), p2 = a2.getLocalPort(), pb = b.getLocalPort(); // closed sockets forget their port
        // B only knows A's second address (the first is "unreachable"); A tries B from both.
        long deadline = System.currentTimeMillis() + 5000;
        final AtomicReference<UdpLink.Conn> fromB = new AtomicReference<>();
        final byte[] kb = key.clone();
        Thread tb = new Thread(() -> fromB.set(UdpLink.punch(new ArrayList<>(List.of(b)),
                List.of((InetSocketAddress) a2.getLocalSocketAddress()), kb, deadline, new AtomicBoolean(), random)));
        tb.start();
        List<InetSocketAddress> targets = new ArrayList<>();
        targets.add(new InetSocketAddress(LOOP, 9)); // nobody there
        targets.add((InetSocketAddress) b.getLocalSocketAddress());
        UdpLink.Conn ca = UdpLink.punch(new ArrayList<>(List.of(a1, a2)), targets, key, deadline, new AtomicBoolean(), random);
        tb.join(8000);
        assertNotNull(ca);
        assertNotNull(fromB.get());
        ca.setReadTimeout(10_000);
        fromB.get().setReadTimeout(10_000);
        exchange(ca, fromB.get(), 5000);
        int bSees = fromB.get().remote().getPort();
        assertTrue(bSees == p1 || bSees == p2);
        assertEquals(pb, ca.remote().getPort());
        assertTrue(a1.isClosed() && a2.isClosed());
    }

    @Test public void phonesThatMetOnDifferentPathsSettleOnOne() throws Exception {
        for (boolean aLeads : new boolean[]{true, false}) {
            DatagramSocket a1 = new DatagramSocket(new InetSocketAddress(LOOP, 0));
            DatagramSocket a2 = new DatagramSocket(new InetSocketAddress(LOOP, 0));
            DatagramSocket b = new DatagramSocket(new InetSocketAddress(LOOP, 0));
            int p1 = a1.getLocalPort(), p2 = a2.getLocalPort();
            byte[] na = SyncCrypto.randomBytes(random, UdpLink.NONCE), nb = SyncCrypto.randomBytes(random, UdpLink.NONCE);
            na[0] = (byte) (aLeads ? 0x10 : 0x90); // the lower nonce leads
            nb[0] = (byte) (aLeads ? 0x90 : 0x10);
            // A thinks the path is a1 -> b; B thinks it's b -> a2.
            UdpLink.Conn ca = new UdpLink.Conn(List.of(a1, a2), a1, (InetSocketAddress) b.getLocalSocketAddress(), key, na, nb);
            UdpLink.Conn cb = new UdpLink.Conn(List.of(b), b, (InetSocketAddress) a2.getLocalSocketAddress(), key.clone(), nb, na);
            ca.setReadTimeout(10_000);
            cb.setReadTimeout(10_000);
            exchange(ca, cb, 50_000);
            assertEquals(aLeads ? p1 : p2, cb.remote().getPort()); // B followed A to a1, or kept a2 (A came to it)
        }
    }

    /** The partner's side of a sync, as the app would answer it. */
    private static final class Host implements SyncProtocol.Host {
        final byte[] key;
        final java.util.concurrent.atomic.AtomicInteger syncs = new java.util.concurrent.atomic.AtomicInteger();
        Host(byte[] key) { this.key = key; }
        @Override public String pairingCode() { return "ABCDEFGHJKLM"; }
        @Override public byte[] sharedKey() { return key.clone(); }
        @Override public void onPairingFailure() { }
        @Override public String onPaired(byte[] k, String info) { throw new AssertionError("no pairing here"); }
        @Override public String onSync(String payload) { syncs.incrementAndGet(); return "merged:" + payload.length(); }
        @Override public byte[] onMedia(String id) { return "ph-abcdefgh1234".equals(id) ? new byte[300_000] : null; }
        @Override public boolean onKnock(byte[] frame) { return false; }
        @Override public String onAddresses(String info) { return "PUPA1\nport 47391\nat 5\n"; }
    }

    @Test public void theEncryptedSyncRunsOverUdp() throws Exception {
        UdpLink.Conn[] c = meet(key, key.clone(), 5000);
        assertNotNull(c[0]);
        assertNotNull(c[1]);
        UdpLink.testLoss = 0.05;
        c[0].setReadTimeout(20_000);
        c[1].setReadTimeout(20_000);
        final Host host = new Host(key);
        final AtomicReference<Throwable> err = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger served = new java.util.concurrent.atomic.AtomicInteger(-1);
        Thread tb = new Thread(() -> {
            try {
                int role = RemoteLink.negotiate(c[1].in(), c[1].out(), key, false, new RemoteLink.ReplayCache(10), random);
                assertEquals(RemoteLink.ROLE_HOST, role);
                served.set(RemoteLink.serveLoop(c[1].in(), c[1].out(), host, random, 1000));
            } catch (Throwable t) { err.set(t); }
            finally { c[1].close(); }
        });
        tb.start();
        assertEquals(RemoteLink.ROLE_CLIENT, RemoteLink.negotiate(c[0].in(), c[0].out(), key, true, new RemoteLink.ReplayCache(10), random));
        StringBuilder big = new StringBuilder();
        while (big.length() < 250_000) big.append("{\"task\":\"Kneel and wait\",\"pts\":5},");
        assertEquals("merged:" + big.length(), SyncProtocol.sync(c[0].in(), c[0].out(), key, big.toString(), random));
        assertEquals(300_000, SyncProtocol.fetchMedia(c[0].in(), c[0].out(), key, "ph-abcdefgh1234", random).length);
        c[0].close();
        tb.join(30_000);
        if (err.get() != null) throw new AssertionError(err.get());
        assertEquals(1, host.syncs.get());
        assertEquals(2, served.get());
    }
}
