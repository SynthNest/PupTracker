package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.puptracker.relay.PupRelay;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * IPv4 or IPv6 (2.18.0): a relay line that can reach its relay both ways learns each way's pings per network and uses
 * the one that lets pings be furthest apart. Against the real relay program; "IPv6" and "IPv4" are the loopback
 * addresses ::1 and 127.0.0.1, each through its own middle box that can forget the line like a mobile network does.
 */
public class RelayFamilyTest {
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
    private final String idA = "phoneA_1", idB = "phoneB_2";
    private static final InetAddress V4 = loop("127.0.0.1"), V6 = loop("::1");
    private PupRelay relay;
    private int port;
    private final List<RelayLine> open = new ArrayList<>();
    private final List<AutoCloseable> closeMe = new ArrayList<>();

    private static InetAddress loop(String s) {
        try { return InetAddress.getByName(s); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    @Before public void start() throws IOException {
        No443.on();
        relay = new PupRelay(new InetSocketAddress(V4, 0)).quiet();
        relay.start();
        port = relay.port();
    }

    @After public void stop() throws Exception {
        for (RelayLine l : open) l.close();
        for (AutoCloseable c : closeMe) c.close();
        relay.close();
        No443.off();
    }

    private static final class Heard implements RelayLine.Handler {
        final LinkedBlockingQueue<Boolean> states = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<List<InetSocketAddress>> also = new LinkedBlockingQueue<>();
        @Override public void onState(RelayLine line, boolean connected, String problem) { states.add(connected); }
        @Override public void onPresence(RelayLine line, String inbox, boolean present) { }
        @Override public void onLetter(RelayLine line, String inbox, byte[] id, int slot, byte[] blob) { }
        @Override public void onAlsoAt(RelayLine line, List<InetSocketAddress> where) { also.add(where); }
    }

    /** Between a line and the relay, listening on one loopback address: counts connections, notes the pings asked for. */
    private final class Middle implements AutoCloseable {
        final ServerSocket ss;
        volatile boolean swallow;
        final AtomicInteger connections = new AtomicInteger();
        final LinkedBlockingQueue<Integer> pings = new LinkedBlockingQueue<>();
        final List<Socket> socks = new CopyOnWriteArrayList<>();
        Middle(InetAddress on) throws IOException {
            ss = new ServerSocket(0, 50, on);
            closeMe.add(this);
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        Socket in = ss.accept(), out = new Socket(V4, port);
                        connections.incrementAndGet();
                        in.setTcpNoDelay(true); out.setTcpNoDelay(true);
                        socks.add(in); socks.add(out);
                        pump(in, out, true); pump(out, in, false);
                    } catch (IOException e) { return; }
                }
            });
            t.setDaemon(true);
            t.start();
        }
        InetSocketAddress at() { return new InetSocketAddress(ss.getInetAddress(), ss.getLocalPort()); }
        private void pump(Socket from, Socket to, boolean hello) {
            Thread t = new Thread(() -> {
                try {
                    java.io.InputStream i = from.getInputStream();
                    java.io.OutputStream o = to.getOutputStream();
                    if (hello) {
                        byte[] h = new byte[RelayLine.MAGIC.length + 1];
                        new java.io.DataInputStream(i).readFully(h);
                        pings.add(h[h.length - 1] & 0xff);
                        o.write(h);
                    }
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = i.read(b)) > 0) if (!swallow) { o.write(b, 0, n); o.flush(); }
                } catch (IOException ignored) { }
            });
            t.setDaemon(true);
            t.start();
        }
        @Override public void close() throws IOException { ss.close(); for (Socket s : socks) s.close(); }
    }

    private NetMemory memoryOn(String network) {
        NetMemory m = new NetMemory(null, null);
        m.useNetwork(network, System.currentTimeMillis());
        return m;
    }

    /** A line to these addresses (looked up again before each connection, like the app's), not started yet. */
    private RelayLine line(List<InetSocketAddress> where, NetMemory m, Heard h) throws Exception {
        RelayLine l = new RelayLine("relay.test:48400", () -> new ArrayList<>(where), 8, h);
        l.kickWaitMs = 1500;
        l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.singletonList(Mailbox.inbox(Mailbox.claim(key, idB))));
        if (m != null) l.setMemory(m);
        open.add(l);
        return l;
    }

    private static void waitFor(java.util.function.BooleanSupplier c, long ms) throws Exception {
        long until = System.currentTimeMillis() + ms;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > until) fail("timed out");
            Thread.sleep(50);
        }
    }

    // ----------------------------------------------------------------- the relay says where else it answers

    @Test public void theRelayTellsEachLineItsOtherAddressesAndOldLinesDontMind() throws Exception {
        relay.pingMinuteMs = 50; // before the first line: the relay's pinger starts with it
        relay.pingCheckMs = 20;
        relay.announceLocal = true;
        relay.alsoAt(Arrays.asList(new InetSocketAddress(V4, 1234), new InetSocketAddress(V6, 5678),
                new InetSocketAddress(loop("127.0.0.2"), 9))); // one of each kind: the second IPv4 isn't told
        Heard h = new Heard();
        RelayLine l = line(Collections.singletonList(new InetSocketAddress(V4, port)), null, h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        List<InetSocketAddress> also = h.also.poll(5, TimeUnit.SECONDS);
        assertNotNull(also);
        assertEquals(Arrays.asList(new InetSocketAddress(V4, 1234), new InetSocketAddress(V6, 5678)), also);

        // A line of an older app has no onAlsoAt: the frame is skipped and the line works as before (pings come).
        final AtomicInteger pings = new AtomicInteger();
        RelayLine.Handler old = new RelayLine.Handler() {
            @Override public void onState(RelayLine line, boolean connected, String problem) { }
            @Override public void onPresence(RelayLine line, String inbox, boolean present) { }
            @Override public void onLetter(RelayLine line, String inbox, byte[] id, int slot, byte[] blob) { }
            @Override public void onPing(RelayLine line) { pings.incrementAndGet(); }
        };
        RelayLine o = new RelayLine("old", () -> Collections.singletonList(new InetSocketAddress(V4, port)), 8, old);
        o.growAfter = 0;
        o.setInterest(Collections.singletonList(Mailbox.interest(key, idB)), Collections.<byte[]>emptyList());
        open.add(o);
        o.start();
        waitFor(() -> pings.get() >= 2 && o.isConnected(), 8000);
    }

    @Test public void aRealRelayOnlyTellsAddressesOnTheInternet() throws Exception {
        relay.alsoAt(Arrays.asList(new InetSocketAddress(V4, 1234), new InetSocketAddress(V6, 5678),
                new InetSocketAddress(loop("10.1.2.3"), 1), new InetSocketAddress(loop("fe80::1"), 1)));
        Heard h = new Heard();
        RelayLine l = line(Collections.singletonList(new InetSocketAddress(V4, port)), null, h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertNull("nothing to tell: no frame", h.also.poll(1500, TimeUnit.MILLISECONDS));

        relay.alsoAt(Arrays.asList(new InetSocketAddress(loop("203.0.113.5"), 48400), new InetSocketAddress(loop("2001:db8::5"), 48400)));
        Heard h2 = new Heard();
        RelayLine l2 = line(Collections.singletonList(new InetSocketAddress(V4, port)), null, h2);
        l2.start();
        assertEquals(Boolean.TRUE, h2.states.poll(5, TimeUnit.SECONDS));
        assertEquals(2, h2.also.poll(5, TimeUnit.SECONDS).size());
    }

    @Test public void theAlsoAtFrameIsReadCarefully() throws Exception {
        assertTrue(RelayLine.parseAlsoAt(new byte[0]).isEmpty());
        assertTrue("a wrong length", RelayLine.parseAlsoAt(new byte[]{5, 1, 2, 3, 4, 5, 0, 1}).isEmpty());
        assertTrue("cut short", RelayLine.parseAlsoAt(new byte[]{4, 1, 2, 3, 4, 0}).isEmpty());
        assertTrue("port 0", RelayLine.parseAlsoAt(new byte[]{4, (byte) 203, 0, 113, 5, 0, 0}).isEmpty());
        List<InetSocketAddress> two = RelayLine.parseAlsoAt(new byte[]{4, (byte) 203, 0, 113, 5, (byte) 0xbd, 0x10, 4, 1, 1, 1, 1, 0, 1});
        assertEquals("one IPv4 only", 1, two.size());
        assertEquals(new InetSocketAddress(loop("203.0.113.5"), 48400), two.get(0));
        assertEquals(new InetSocketAddress(loop("2001:db8::5"), 443), PupRelay.literalAddress("[2001:db8::5]:443"));
        assertNull(PupRelay.literalAddress("relay.example.com:48400"));
        assertNull(PupRelay.literalAddress("203.0.113.5"));
    }

    // ----------------------------------------------------------------- which kind first

    @Test public void withoutAKnownNetworkTheTypedAddressComesFirst() throws Exception {
        Middle m4 = new Middle(V4), m6 = new Middle(V6);
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), m6.at()), null, h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        assertEquals(0, m6.connections.get());
    }

    @Test public void aNewNetworkTriesIpv6First() throws Exception {
        Middle m4 = new Middle(V4), m6 = new Middle(V6);
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), m6.at()), memoryOn("mobile|310260"), h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(6, l.family());
        assertEquals(Integer.valueOf(8), m6.pings.poll(5, TimeUnit.SECONDS));
        assertEquals(0, m4.connections.get());
    }

    @Test public void ipv6ThatCantConnectFallsBackAtOnceAndIsSkippedAfterwards() throws Exception {
        Middle m4 = new Middle(V4);
        ServerSocket gone = new ServerSocket(0, 1, V6);
        InetSocketAddress dead6 = new InetSocketAddress(V6, gone.getLocalPort());
        gone.close(); // nothing listens there: refused at once (a network without IPv6 fails as quickly)
        NetMemory mem = memoryOn("mobile|310260");
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), dead6), mem, h);
        long t0 = System.currentTimeMillis();
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
        assertTrue("no long wait", System.currentTimeMillis() - t0 < 9000);
        assertEquals(4, l.family());
        assertTrue(mem.unreachable(l.memoryKey(6), System.currentTimeMillis()));
        assertFalse(mem.unreachable(l.memoryKey(4), System.currentTimeMillis()));
        assertEquals(java.util.Arrays.asList(m4.at(), dead6), l.ordered(Arrays.asList(dead6, m4.at())));
    }

    @Test public void ipv6ThatConnectsButIsntTheRelayDoesntStrandTheLine() throws Exception {
        // Something else answers on the IPv6 address now (the home's addresses changed, say): it accepts and hangs up.
        final ServerSocket other = new ServerSocket(0, 5, V6);
        closeMe.add(other);
        Thread t = new Thread(() -> { while (!other.isClosed()) try { other.accept().close(); } catch (IOException e) { return; } });
        t.setDaemon(true);
        t.start();
        Middle m4 = new Middle(V4);
        NetMemory mem = memoryOn("mobile|310260");
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), new InetSocketAddress(V6, other.getLocalPort())), mem, h);
        l.start();
        assertEquals("IPv4 after one failed try over IPv6", Boolean.TRUE, h.states.poll(15, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        assertTrue(mem.unreachable(l.memoryKey(6), System.currentTimeMillis()));
    }

    // ----------------------------------------------------------------- learning each kind's pings

    @Test public void eachKindLearnsItsOwnPingsAndTheLongerOneWins() throws Exception {
        Middle m4 = new Middle(V4), m6 = new Middle(V6);
        NetMemory mem = memoryOn("mobile|310260");
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), m6.at()), mem, h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(6, l.family());
        assertEquals(Integer.valueOf(8), m6.pings.poll(5, TimeUnit.SECONDS));

        // IPv6 forgets the line here at 8 minutes: it learns "4, at most 6", and IPv4, not tried yet, gets its chance.
        m6.swallow = true;
        l.kick(true);
        assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        assertEquals("IPv4 starts from its own (nothing learned: 8), not IPv6's 4", Integer.valueOf(8), m4.pings.poll(5, TimeUnit.SECONDS));
        assertEquals(6, mem.ping(l.memoryKey(6), System.currentTimeMillis())[1]);
        m6.swallow = false;

        // IPv4 forgets it at 8 too: a tie (4, at most 6, each): the line stays where it is.
        m4.swallow = true;
        l.kick(true);
        assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
        m4.swallow = false;
        assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        assertEquals(Integer.valueOf(4), m4.pings.poll(5, TimeUnit.SECONDS));

        // And at 4: IPv4 is down to 2. IPv6 (4, at most 6) is better now: the line goes back, with IPv6's own pings.
        m4.swallow = true;
        l.kick(true);
        assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
        m4.swallow = false;
        assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
        assertEquals(6, l.family());
        assertEquals(Integer.valueOf(4), m6.pings.poll(5, TimeUnit.SECONDS));
        assertEquals(2, mem.ping(l.memoryKey(4), System.currentTimeMillis())[0]);

        // Both lessons are kept across a restart, each under its own name (IPv4's where it was before 2.18.0).
        NetMemory again = new NetMemory(mem.saved(), null);
        again.useNetwork("mobile|310260", System.currentTimeMillis());
        assertEquals(2, again.ping("relay.test:48400", System.currentTimeMillis())[0]);
        assertEquals(4, again.ping("relay.test:48400|6", System.currentTimeMillis())[0]);
    }

    @Test public void aLineSwitchesQuietlyAtAPingWhenTheOtherKindIsWorthTrying() throws Exception {
        relay.pingMinuteMs = 60; // a "minute" of pings is 60 ms here
        relay.pingCheckMs = 20;
        Middle m4 = new Middle(V4), m6 = new Middle(V6);
        NetMemory mem = memoryOn("mobile|310260");
        mem.notePing("relay.test:48400", 8, 12, System.currentTimeMillis()); // IPv4 here: dropped at 18 before
        final List<InetSocketAddress> where = new CopyOnWriteArrayList<>(Collections.singletonList(m4.at()));
        Heard h = new Heard();
        RelayLine l = new RelayLine("relay.test:48400", () -> new ArrayList<>(where), 8, h);
        l.growAfter = 0; // only the kind may change here
        l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.<byte[]>emptyList());
        l.setMemory(mem);
        open.add(l);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        // The relay tells its IPv6 address: at the next ping, the line reconnects over IPv6, telling nobody it was down.
        where.add(m6.at());
        waitFor(() -> m6.connections.get() == 1 && l.isConnected() && l.family() == 6, 8000);
        Thread.sleep(1500);
        assertFalse("never reported down", h.states.contains(Boolean.FALSE));
        assertEquals("and it stays there", 1, m6.connections.get());
        assertEquals(1, m4.connections.get());
    }

    @Test public void whereIpv4AlreadyManagesTheLongestPingsIpv6IsntTried() throws Exception {
        relay.pingMinuteMs = 60;
        relay.pingCheckMs = 20;
        Middle m4 = new Middle(V4), m6 = new Middle(V6);
        NetMemory mem = memoryOn("wifi|home");
        mem.notePing("relay.test:48400", 25, 25, System.currentTimeMillis());
        Heard h = new Heard();
        RelayLine l = line(Arrays.asList(m4.at(), m6.at()), mem, h);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        assertEquals(4, l.family());
        assertEquals(Integer.valueOf(25), m4.pings.poll(5, TimeUnit.SECONDS));
        Thread.sleep(25 * 60 * 3 + 1000); // three pings
        assertEquals(0, m6.connections.get());
        assertEquals(1, m4.connections.get());
    }

    /**
     * 2.24.2: one failure (a relay restarting, a phone just on Wi-Fi without its IPv6 address yet) costs that kind 15
     * minutes, not 12 hours; failing again after each wait makes it 1 h, 4 h, then 12 h; one success forgets it all.
     */
    @Test public void anUnreachableMarkGrowsOnlyWhileItKeepsFailing() {
        long t = 1_000_000_000_000L, min = 60_000L;
        NetMemory m = new NetMemory(null, null);
        m.useNetwork("wifi|home", t);
        m.noteUnreachable("r|6", t);
        assertTrue(m.unreachable("r|6", t + 14 * min));
        assertFalse("tried again after 15 minutes", m.unreachable("r|6", t + 15 * min));
        // Failing again while still marked doesn't make the wait longer.
        m.noteUnreachable("r|6", t + 5 * min);
        assertFalse(m.unreachable("r|6", t + 20 * min + 1));
        long[] want = {60 * min, 4 * 60 * min, 12 * 60 * min, 12 * 60 * min};
        long at = t + 21 * min;
        for (long w : want) {
            m.noteUnreachable("r|6", at);
            assertTrue(m.unreachable("r|6", at + w - 1));
            assertFalse(m.unreachable("r|6", at + w));
            at += w + 1;
        }
        // Kept across restarts.
        NetMemory kept = new NetMemory(m.saved(), null);
        kept.useNetwork("wifi|home", t);
        kept.noteUnreachable("r|6", at);
        assertTrue(kept.unreachable("r|6", at + 12 * 60 * min - 1));
        // One success: the next failure is back to 15 minutes.
        kept.noteReachable("r|6");
        assertFalse(kept.unreachable("r|6", at + 1));
        kept.noteUnreachable("r|6", at + 2);
        assertFalse(kept.unreachable("r|6", at + 2 + 15 * min));
        // A mark saved by 2.18-2.24.1 (eight fields) loads as a first failure.
        NetMemory old = new NetMemory(NetMemory.hash("wifi|home") + "\t" + t + "\t" + NetMemory.hash("r|6") + "\t0\t25\t0\tPLAIN\t" + t + "\n", null);
        old.useNetwork("wifi|home", t);
        assertTrue(old.unreachable("r|6", t + 1000));
        assertFalse(old.unreachable("r|6", t + 15 * min));
    }

    @Test public void anUnreachableMarkIsForgottenAfterAWhileAndOnSuccess() {
        long t = 1_000_000_000_000L;
        NetMemory m = new NetMemory(null, null);
        m.useNetwork("mobile|1", t);
        m.noteUnreachable("r|6", t);
        assertTrue(m.unreachable("r|6", t + 1000));
        assertFalse(m.unreachable("r|6", t + NetMemory.UNREACHABLE_KEEP_MS + 1));
        assertNull("a mark alone teaches no pings", m.ping("r|6", t));
        NetMemory kept = new NetMemory(m.saved(), null);
        kept.useNetwork("mobile|1", t);
        assertTrue(kept.unreachable("r|6", t + 1000));
        kept.noteReachable("r|6");
        assertFalse(kept.unreachable("r|6", t + 1000));
        // Another network knows nothing of it.
        kept.noteUnreachable("r|6", t);
        kept.useNetwork("wifi|2", t);
        assertFalse(kept.unreachable("r|6", t + 1000));
        // What an app before 2.18.0 saved (seven fields) still loads.
        NetMemory old = new NetMemory(NetMemory.hash("mobile|1") + "\t" + t + "\t" + NetMemory.hash("r") + "\t12\t18\t" + t + "\tPLAIN\n", null);
        old.useNetwork("mobile|1", t);
        assertEquals(12, old.ping("r", t)[0]);
    }
}
