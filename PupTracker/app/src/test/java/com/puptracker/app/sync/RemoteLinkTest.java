package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class RemoteLinkTest {
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);

    /** A partner that merges by echoing, serves one file, and swaps addresses. */
    private static final class FakeHost implements SyncProtocol.Host {
        final byte[] key;
        final AtomicInteger syncs = new AtomicInteger();
        final AtomicReference<String> gotAddresses = new AtomicReference<>();
        final AtomicReference<byte[]> knocked = new AtomicReference<>();
        FakeHost(byte[] key) { this.key = key; }
        @Override public String pairingCode() { return "ABCDEFGHJKLM"; }
        @Override public byte[] sharedKey() { return key.clone(); }
        @Override public void onPairingFailure() { }
        @Override public String onPaired(byte[] k, String info) { throw new AssertionError("no pairing over a session"); }
        @Override public String onSync(String payload) { syncs.incrementAndGet(); return "merged:" + payload; }
        @Override public byte[] onMedia(String id) { return "ph-abcdefgh1234".equals(id) ? new byte[]{1, 2, 3} : null; }
        @Override public boolean onKnock(byte[] frame) {
            RemoteLink.Knock k = RemoteLink.verifyKnock(key, frame);
            if (k == null) return false;
            knocked.set(k.nonce);
            return true;
        }
        @Override public String onAddresses(String info) { gotAddresses.set(info); return "PUPA1\nport 47391\naddr 2001:db8::2\nat 5\n"; }
    }

    // ------------------------------------------------------------------ knock

    @Test public void knockProvesTheKey() throws Exception {
        byte[] k = RemoteLink.knock(key, RemoteLink.FLAG_CLIENT, random);
        assertEquals(RemoteLink.KNOCK_LEN, k.length);
        RemoteLink.Knock v = RemoteLink.verifyKnock(key, k);
        assertNotNull(v);
        assertTrue(v.wantsClient());
        assertNull(RemoteLink.verifyKnock(SyncCrypto.randomBytes(random, 32), k));
        for (int i = 0; i < k.length; i++) {
            byte[] bad = k.clone();
            bad[i] ^= 1;
            assertNull("tampered byte " + i, RemoteLink.verifyKnock(key, bad));
        }
        assertNull(RemoteLink.verifyKnock(key, new byte[10]));
        // A phone recognises its own knock when a connection loops back to itself.
        assertTrue(RemoteLink.isOwn(java.util.Arrays.copyOfRange(k, 1, 1 + SyncCrypto.NONCE_BYTES)));
        assertFalse(RemoteLink.isOwn(SyncCrypto.randomBytes(random, SyncCrypto.NONCE_BYTES)));
        assertNull(RemoteLink.verifyKnock(null, k));
    }

    @Test public void replayCacheRejectsRepeats() {
        RemoteLink.ReplayCache c = new RemoteLink.ReplayCache(2);
        byte[] a = {1}, b = {2}, d = {3};
        assertTrue(c.add(a));
        assertFalse(c.add(a));
        assertTrue(c.add(b));
        assertTrue(c.add(d)); // a falls out of the small cache
        assertTrue(c.add(a));
    }

    // ------------------------------------------------------------------ addresses

    @Test public void addressInfoRoundTripsAndDropsJunk() {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 47391;
        i.addrs.add("2001:db8:0:0:0:0:0:5"); // as Java writes addresses
        i.addrs.add("8.8.4.4");
        i.endpoint = "home.example.net:5000";
        i.at = 1234;
        RemoteLink.Info p = RemoteLink.parse(RemoteLink.format(i), false);
        assertNotNull(p);
        assertEquals(47391, p.port);
        assertEquals(RemoteLink.PUNCH_PORT, p.punchPort);
        assertEquals(2, p.addrs.size());
        assertEquals("home.example.net:5000", p.endpoint);
        assertEquals(1234, p.at);
        assertTrue(p.samePlaces(i));

        String junk = "PUPA1\nport 47391\naddr 192.168.1.5\naddr fd00::1\naddr fe80::1\naddr 127.0.0.1\naddr evil.example.com\naddr 100.64.1.1\n"
                + "addr 2001:db8::9\nendpoint not a host!\nwhatever\nat x\n";
        RemoteLink.Info q = RemoteLink.parse(junk, false);
        assertNotNull(q);
        assertEquals(List.of("2001:db8:0:0:0:0:0:9"), q.addrs);
        assertEquals("", q.endpoint);
        RemoteLink.Info local = RemoteLink.parse(junk, true);
        assertTrue(local.addrs.contains("192.168.1.5"));
        assertFalse(local.addrs.contains("127.0.0.1"));

        assertNull(RemoteLink.parse("PUPA1\nport 80\n", false));
        assertNull(RemoteLink.parse("hello", false));
        assertNull(RemoteLink.parse(null, false));
    }

    @Test public void endpointsParse() {
        assertArrayEquals(new String[]{"home.example.net", "5000"}, RemoteLink.parseEndpoint("home.example.net:5000", 47391));
        assertArrayEquals(new String[]{"203.0.113.5", "47391"}, RemoteLink.parseEndpoint(" 203.0.113.5 ", 47391));
        assertArrayEquals(new String[]{"2001:db8::5", "6000"}, RemoteLink.parseEndpoint("[2001:db8::5]:6000", 47391));
        assertArrayEquals(new String[]{"2001:db8::5", "47391"}, RemoteLink.parseEndpoint("2001:db8::5", 47391));
        assertNull(RemoteLink.parseEndpoint("http://x", 1));
        assertNull(RemoteLink.parseEndpoint("a b", 1));
        assertNull(RemoteLink.parseEndpoint("host:99999", 1));
        assertNull(RemoteLink.parseEndpoint("999.1.1.1", 1));
        assertNull(RemoteLink.parseEndpoint("[nope]:1", 1));
        assertNull(RemoteLink.parseEndpoint("", 1));
    }

    @Test public void onlyPublicAddressesCountAsGlobal() throws Exception {
        for (String a : new String[]{"8.8.8.8", "2001:db8::1", "2a00:1450::1"}) assertTrue(a, RemoteLink.isGlobal(InetAddress.getByName(a)));
        for (String a : new String[]{"10.0.0.1", "192.168.1.1", "172.16.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1", "192.0.0.4",
                "224.0.0.1", "0.0.0.0", "fd00::1", "fe80::1", "::1", "64:ff9b::1"}) assertFalse(a, RemoteLink.isGlobal(InetAddress.getByName(a)));
        assertNull(RemoteLink.literal("example.com"));
        assertNotNull(RemoteLink.literal("2001:db8::1"));
    }

    // ------------------------------------------------------------------ connection code

    @Test public void connectionCodeIsSealedWithTheKey() throws Exception {
        String info = "PUPA1\nport 47391\naddr 2001:db8::5\nat 99\n";
        String code = RemoteLink.encodeCode(key, info, random);
        assertTrue(code.startsWith(RemoteLink.CODE_PREFIX));
        assertFalse(code.contains("2001"));
        assertEquals(info, RemoteLink.decodeCode(key, code));
        assertEquals(info, RemoteLink.decodeCode(key, "Here you go 💌 " + code + "\nlove you"));
        assertNull(RemoteLink.decodeCode(SyncCrypto.randomBytes(random, 32), code));
        assertNull(RemoteLink.decodeCode(key, code.substring(0, code.length() - 3) + "AAA"));
        assertNull(RemoteLink.decodeCode(key, "no code here"));
    }

    @Test public void base64UrlRoundTrips() {
        for (int n = 0; n < 40; n++) {
            byte[] b = SyncCrypto.randomBytes(random, n);
            assertArrayEquals(b, RemoteLink.unb64(RemoteLink.b64(b)));
        }
        assertNull(RemoteLink.unb64("a"));
        assertNull(RemoteLink.unb64("ab+c"));
    }

    // ------------------------------------------------------------------ sessions over real sockets

    private interface Server { void serve(Socket s) throws Exception; }

    private ServerSocket listen(Server server, AtomicReference<Throwable> err) throws Exception {
        ServerSocket ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            try (Socket s = ss.accept()) { s.setSoTimeout(5000); server.serve(s); }
            catch (Throwable e) { err.set(e); }
        });
        t.setDaemon(true);
        t.start();
        return ss;
    }

    private Socket dial(ServerSocket ss) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), ss.getLocalPort()), 3000);
        s.setSoTimeout(5000);
        return s;
    }

    private void clientWork(Socket c, FakeHost host) throws Exception {
        InputStream in = c.getInputStream();
        OutputStream out = c.getOutputStream();
        RemoteLink.openSession(in, out, key, random);
        assertEquals("merged:hello", SyncProtocol.sync(in, out, key, "hello", random));
        assertArrayEquals(new byte[]{1, 2, 3}, SyncProtocol.fetchMedia(in, out, key, "ph-abcdefgh1234", random));
        assertNull(SyncProtocol.fetchMedia(in, out, key, "au-abcdefgh9999", random));
        String theirs = SyncProtocol.exchangeAddresses(in, out, key, "PUPA1\nport 47391\naddr 2001:db8::1\nat 4\n", random);
        assertTrue(theirs.contains("2001:db8::2"));
        c.close();
    }

    @Test public void publicSessionCarriesSeveralRequests() throws Exception {
        FakeHost host = new FakeHost(key);
        AtomicReference<Throwable> err = new AtomicReference<>();
        AtomicInteger served = new AtomicInteger();
        try (ServerSocket ss = listen(s -> {
            RemoteLink.Knock k = RemoteLink.verifyKnock(key, RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN));
            assertNotNull(k);
            served.set(RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, k.nonce, host, random, 1000));
        }, err); Socket c = dial(ss)) {
            clientWork(c, host);
        }
        Thread.sleep(300);
        assertNull(err.get());
        assertEquals(4, served.get());
        assertEquals(1, host.syncs.get());
        assertTrue(host.gotAddresses.get().contains("2001:db8::1"));
    }

    @Test public void sessionAlsoWorksWhenTheLocalProtocolGreetsFirst() throws Exception {
        // A phone reached from a local address (VPN, router loop-back) says hello before it reads the knock.
        FakeHost host = new FakeHost(key);
        AtomicReference<Throwable> err = new AtomicReference<>();
        try (ServerSocket ss = listen(s -> {
            boolean knocked = SyncProtocol.serve(s.getInputStream(), s.getOutputStream(), host, random, 1000);
            assertTrue(knocked);
            RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, host.knocked.get(), host, random, 1000);
        }, err); Socket c = dial(ss)) {
            clientWork(c, host);
        }
        Thread.sleep(300);
        assertNull(err.get());
        assertEquals(1, host.syncs.get());
    }

    @Test public void publicListenerSaysNothingToStrangers() throws Exception {
        AtomicReference<Throwable> err = new AtomicReference<>();
        try (ServerSocket ss = listen(s -> {
            RemoteLink.Knock k = RemoteLink.verifyKnock(key, RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN));
            if (k == null) return; // close without a word
            RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, k.nonce, new FakeHost(key), random, 1000);
        }, err); Socket c = dial(ss)) {
            byte[] wrongKey = SyncCrypto.randomBytes(random, 32);
            SyncProtocol.writeFrame(c.getOutputStream(), RemoteLink.knock(wrongKey, RemoteLink.FLAG_CLIENT, random));
            assertEquals(-1, c.getInputStream().read()); // nothing at all, then closed
        }
        // A huge claimed frame length is refused before anything is allocated.
        try (ServerSocket ss = listen(s -> RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN), err); Socket c = dial(ss)) {
            new java.io.DataOutputStream(c.getOutputStream()).writeInt(16 * 1024 * 1024);
            assertEquals(-1, c.getInputStream().read());
        }
        Thread.sleep(200);
        assertTrue(err.get() instanceof SyncProtocol.ProtocolException);
    }

    @Test public void clientRefusesAPartnerWithoutTheKey() throws Exception {
        AtomicReference<Throwable> err = new AtomicReference<>();
        byte[] other = SyncCrypto.randomBytes(random, 32);
        try (ServerSocket ss = listen(s -> {
            byte[] frame = RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN);
            // Pretend to accept without knowing the key.
            SyncProtocol.writeFrame(s.getOutputStream(), RemoteLink.knockOk(other, java.util.Arrays.copyOfRange(frame, 1, 17)));
        }, err); Socket c = dial(ss)) {
            try { RemoteLink.openSession(c.getInputStream(), c.getOutputStream(), key, random); throw new AssertionError("accepted"); }
            catch (SyncProtocol.ProtocolException expected) { /* good */ }
        }
    }

    // ------------------------------------------------------------------ firewall punch & roles

    private int[] negotiatePair(boolean aWants, boolean bWants) throws Exception {
        AtomicReference<Throwable> err = new AtomicReference<>();
        AtomicInteger hostRole = new AtomicInteger(-1);
        try (ServerSocket ss = listen(s -> hostRole.set(RemoteLink.negotiate(s.getInputStream(), s.getOutputStream(), key, bWants, new RemoteLink.ReplayCache(10), random)), err);
             Socket c = dial(ss)) {
            int mine = RemoteLink.negotiate(c.getInputStream(), c.getOutputStream(), key, aWants, new RemoteLink.ReplayCache(10), random);
            Thread.sleep(200);
            assertNull(err.get());
            return new int[]{mine, hostRole.get()};
        }
    }

    @Test public void punchedPhonesAgreeWhoAsks() throws Exception {
        assertArrayEquals(new int[]{RemoteLink.ROLE_CLIENT, RemoteLink.ROLE_HOST}, negotiatePair(true, false));
        assertArrayEquals(new int[]{RemoteLink.ROLE_HOST, RemoteLink.ROLE_CLIENT}, negotiatePair(false, true));
        assertArrayEquals(new int[]{RemoteLink.ROLE_NONE, RemoteLink.ROLE_NONE}, negotiatePair(false, false));
        for (int i = 0; i < 10; i++) {
            int[] r = negotiatePair(true, true);
            assertTrue(r[0] != r[1] && r[0] != RemoteLink.ROLE_NONE && r[1] != RemoteLink.ROLE_NONE);
        }
    }

    @Test public void punchGivesUpAtTheDeadline() throws Exception {
        long t0 = System.currentTimeMillis();
        Socket s = RemoteLink.punch(InetAddress.getLoopbackAddress(), 0, InetAddress.getByName("127.0.0.1"), 9, t0 + 1500, new AtomicBoolean());
        assertNull(s);
        assertTrue(System.currentTimeMillis() - t0 < 6000);
        AtomicBoolean stop = new AtomicBoolean(true);
        assertNull(RemoteLink.punch(InetAddress.getLoopbackAddress(), 0, InetAddress.getLoopbackAddress(), 9, t0 + 60000, stop));
    }

    /** Both ends dial each other at once (no listener anywhere): TCP simultaneous open, as across two firewalls. */
    @Test public void simultaneousOpenMeetsInTheMiddle() throws Exception {
        InetAddress a = InetAddress.getByName("127.0.0.1"), b = InetAddress.getByName("127.0.0.2");
        int port = 47000 + random.nextInt(2000);
        long deadline = System.currentTimeMillis() + 8000;
        AtomicReference<Socket> other = new AtomicReference<>();
        Thread t = new Thread(() -> other.set(RemoteLink.punch(b, port, a, port, deadline, new AtomicBoolean())));
        t.start();
        Socket mine = RemoteLink.punch(a, port, b, port, deadline, new AtomicBoolean());
        t.join();
        List<Socket> both = new ArrayList<>();
        if (mine != null) both.add(mine);
        if (other.get() != null) both.add(other.get());
        org.junit.Assume.assumeTrue("this OS doesn't do TCP simultaneous open on loopback", both.size() == 2);
        mine.getOutputStream().write("hi".getBytes(StandardCharsets.US_ASCII));
        byte[] got = new byte[2];
        other.get().setSoTimeout(3000);
        new java.io.DataInputStream(other.get().getInputStream()).readFully(got);
        assertEquals("hi", new String(got, StandardCharsets.US_ASCII));
        for (Socket s : both) s.close();
    }

    @Test public void connectFirstTriesEveryAddressAtOnceAndKeepsOnlyTheOneThatAnswers() throws Exception {
        try (ServerSocket good = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
             ServerSocket wrong = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            int closedPort;
            try (ServerSocket gone = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) { closedPort = gone.getLocalPort(); }
            java.util.List<InetSocketAddress> targets = java.util.Arrays.asList(
                    new InetSocketAddress("192.0.2.1", 47391),                       // nowhere: never answers
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), closedPort), // refused
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), wrong.getLocalPort()),
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), good.getLocalPort()));
            long t0 = System.currentTimeMillis();
            Socket s = RemoteLink.connectFirst(targets, 3000, c -> c.getPort() == good.getLocalPort());
            long took = System.currentTimeMillis() - t0;
            assertNotNull(s);
            assertEquals(good.getLocalPort(), s.getPort());
            assertTrue("didn't wait for the address that never answers: " + took + " ms", took < 2500);
            wrong.setSoTimeout(3000);
            try (Socket other = wrong.accept()) {
                other.setSoTimeout(3000);
                assertEquals("the one that failed the check was hung up", -1, other.getInputStream().read());
            }
            s.close();
        }
        assertNull(RemoteLink.connectFirst(java.util.Collections.emptyList(), 1000, c -> true));
    }
}
