package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

/** What each network taught the relay lines, kept across restarts (2.15.0). */
public class NetMemoryTest {
    private static final long DAY = 24 * 3600_000L;
    private static final int MAX = RelayLine.MAX_PING_MINUTES;

    @After public void forget() { RelayTransport.memory = null; RelayTransport.reset(); }

    @Test public void nothingIsKeptUntilTheNetworkIsKnown() {
        NetMemory m = new NetMemory("", null);
        m.notePing("relay", 18, MAX, 0);
        m.noteWay("relay:48400", "WEB");
        assertNull(m.ping("relay", 0));
        assertNull(m.way("relay:48400"));
        assertEquals(0, m.networks());
        m.useNetwork("", 0);
        assertFalse(m.knowsNetwork());
    }

    @Test public void eachNetworkKeepsItsOwnPingsAndWays() {
        AtomicReference<String> saved = new AtomicReference<>("");
        NetMemory m = new NetMemory("", saved::set);
        m.useNetwork("wifi|home", 1000);
        m.notePing("relay", 25, MAX, 1000);
        m.noteWay("relay:48400", "WEB_443");
        m.useNetwork("mobile|310260", 2000);
        assertNull("another network starts with nothing", m.ping("relay", 2000));
        assertNull(m.way("relay:48400"));
        m.notePing("relay", 12, 12, 2000);
        m.useNetwork("wifi|home", 3000);
        assertArrayEquals(new int[]{25, MAX}, m.ping("relay", 3000));
        assertEquals("WEB_443", m.way("relay:48400"));

        // Kept across a restart, and nothing in it says which network or relay it was.
        NetMemory again = new NetMemory(saved.get(), null);
        again.useNetwork("mobile|310260", 4000);
        assertArrayEquals(new int[]{12, 12}, again.ping("relay", 4000));
        again.useNetwork("wifi|home", 4000);
        assertEquals("WEB_443", again.way("relay:48400"));
        assertFalse(saved.get().contains("home"));
        assertFalse(saved.get().contains("310260"));
        assertFalse(saved.get().contains("relay"));
    }

    @Test public void aFailureIsBelievedForTwoDaysThenTheLongerStepIsTriedAgain() {
        NetMemory m = new NetMemory("", null);
        m.useNetwork("mobile|1", 0);
        m.notePing("relay", 12, 18, 0); // 25 failed: half of it, and never more than 18 here
        assertArrayEquals(new int[]{12, 18}, m.ping("relay", DAY));
        // The line climbs back to 18 (the ceiling is carried along): that doesn't renew the failure.
        m.notePing("relay", 18, 18, DAY);
        assertArrayEquals(new int[]{18, 18}, m.ping("relay", 2 * DAY));
        assertArrayEquals("after two days, 25 may be tried again", new int[]{18, MAX}, m.ping("relay", 2 * DAY + 1));
        // It fails again: believed for another two days from now.
        m.notePing("relay", 12, 18, 3 * DAY);
        assertArrayEquals(new int[]{12, 18}, m.ping("relay", 4 * DAY + 1000));
        // A lower failure lowers the ceiling, and the interval is never above it.
        m.notePing("relay", 25, 8, 4 * DAY);
        assertArrayEquals(new int[]{8, 8}, m.ping("relay", 4 * DAY));
    }

    @Test public void onlyADozenNetworksAreKeptAndTheOneInUseStays() {
        NetMemory m = new NetMemory("", null);
        m.useNetwork("first", 0);
        m.notePing("relay", 25, MAX, 0);
        for (int i = 0; i < NetMemory.MAX_NETS + 3; i++) {
            m.useNetwork("net" + i, 1000 + i);
            m.notePing("relay", 18, MAX, 1000 + i);
        }
        assertEquals(NetMemory.MAX_NETS, m.networks());
        m.useNetwork("first", 5000);
        assertNull("the oldest one was forgotten", m.ping("relay", 5000));
        m.useNetwork("net" + (NetMemory.MAX_NETS + 2), 6000);
        assertArrayEquals(new int[]{18, MAX}, m.ping("relay", 6000));
        // A network not used for months is forgotten when another one is used.
        m.useNetwork("later", 6000 + NetMemory.FORGET_MS + 1);
        m.useNetwork("net" + (NetMemory.MAX_NETS + 2), 6000 + NetMemory.FORGET_MS + 2);
        assertNull(m.ping("relay", 6000 + NetMemory.FORGET_MS + 2));
    }

    @Test public void aRelayWithOnlyItsWayKnownHasNoPingsAfterARestart() {
        AtomicReference<String> saved = new AtomicReference<>("");
        NetMemory m = new NetMemory("", saved::set);
        m.useNetwork("mobile|1", 0);
        m.noteWay("10.0.2.2:48401", "PLAIN");
        m.noteWay("r", "PLAIN");
        NetMemory again = new NetMemory(saved.get(), null);
        again.useNetwork("mobile|1", 0);
        assertEquals("PLAIN", again.way("10.0.2.2:48401"));
        assertNull("not the shortest pings: nothing was learned", again.ping("r", 0));
    }

    @Test public void damagedSavedTextIsIgnored() {
        NetMemory m = new NetMemory("garbage\nab\t1\tcd\tx\t25\t0\t\n\t\t\t\t\t\t\n", null);
        m.useNetwork("anything", 0);
        assertNull(m.ping("cd", 0));
    }

    @Test public void theRelayWayIsTakenFromTheNetworkAfterAMove() throws Exception {
        InetSocketAddress relay = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 48400);
        NetMemory m = new NetMemory("", null);
        RelayTransport.memory = m;
        m.useNetwork("wifi|work", 0);
        m.noteWay("127.0.0.1:48400", "WEB_443");
        m.useNetwork("wifi|home", 0);
        RelayTransport.reset();
        assertEquals(RelayTransport.Way.PLAIN, RelayTransport.preferred(relay));
        m.useNetwork("wifi|work", 0);
        RelayTransport.reset();
        assertEquals("the network where only 443 got through", RelayTransport.Way.WEB_443, RelayTransport.preferred(relay));
    }

    @Test public void aLineStartsWithThePingsItsNetworkAllowed() {
        NetMemory m = new NetMemory("", null);
        m.useNetwork("wifi|home", System.currentTimeMillis());
        m.notePing("r", 25, MAX, System.currentTimeMillis());
        m.useNetwork("mobile|1", System.currentTimeMillis());
        m.notePing("r", 4, 6, System.currentTimeMillis());
        RelayLine l = new RelayLine("r", java.util.Collections::emptyList, 8, new Quiet());
        l.setMemory(m);
        assertEquals(4, l.pingMinutes());
        assertEquals(6, l.pingCeiling());
        m.useNetwork("wifi|home", System.currentTimeMillis());
        l.resetPing();
        assertEquals(25, l.pingMinutes());
        assertEquals(MAX, l.pingCeiling());
        m.useNetwork("somewhere new", System.currentTimeMillis());
        l.resetPing();
        assertEquals("nothing learned there: the usual start", 8, l.pingMinutes());
        l.close();
    }

    @Test public void retriesWaitLongerAfterANoAndNeverAllAtOnce() {
        assertTrue(RelayLine.refusal("private relay"));
        assertTrue(RelayLine.refusal("wrong relay key"));
        assertTrue(RelayLine.refusal("relay is full"));
        assertFalse(RelayLine.refusal("unreachable"));
        assertFalse(RelayLine.refusal(""));
        assertFalse("a timeout may be the network", RelayLine.refusal("relay needs updating"));
        assertEquals(1600, RelayLine.jittered(2000, 0));
        assertEquals(2000, RelayLine.jittered(2000, 0.5));
        assertTrue(RelayLine.jittered(300_000, 0.999999) <= 360_000);
    }

    private static final class Quiet implements RelayLine.Handler {
        @Override public void onState(RelayLine line, boolean connected, String problem) { }
        @Override public void onPresence(RelayLine line, String inboxHex, boolean present) { }
        @Override public void onLetter(RelayLine line, String inboxHex, byte[] id, int slot, byte[] blob) { }
    }
}
