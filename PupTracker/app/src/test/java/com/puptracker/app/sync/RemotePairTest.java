package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicReference;

public class RemotePairTest {
    private final SecureRandom random = new SecureRandom();
    private static final String HOST_NET = "PUPA1\nport 47391\naddr 2001:db8::1\nat 1\n";
    private static final String HOST_INFO = "{\"deviceId\":\"d-host\",\"name\":\"Alex\",\"role\":\"organizer\"}";
    private static final String JOIN_INFO = "{\"deviceId\":\"d-join\",\"name\":\"Nebula\",\"role\":\"participant\"}";

    /** Two ends of an in-memory connection. */
    private static final class Pipe {
        final PipedInputStream aIn = new PipedInputStream(1 << 16), bIn = new PipedInputStream(1 << 16);
        final PipedOutputStream aOut, bOut;
        Pipe() throws Exception { aOut = new PipedOutputStream(bIn); bOut = new PipedOutputStream(aIn); }
    }

    private static final class Run {
        final AtomicReference<RemotePair.Result> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<String> number = new AtomicReference<>();
        final AtomicReference<String> peer = new AtomicReference<>();
    }

    private interface Side { RemotePair.Result run(RemotePair.Confirm c) throws Exception; }

    private Thread start(Side side, Run run, boolean answer) {
        Thread t = new Thread(() -> {
            try {
                run.result.set(side.run((n, p) -> { run.number.set(n); run.peer.set(p); return answer; }));
            } catch (Throwable e) { run.error.set(e); }
        });
        t.start();
        return t;
    }

    private Run[] pair(RemotePair.Invite inv, boolean hostSays, boolean joinerSays) throws Exception {
        Pipe p = new Pipe();
        Run host = new Run(), join = new Run();
        Thread h = start(c -> RemotePair.host(p.aIn, p.aOut, inv, HOST_INFO, c, random), host, hostSays);
        Thread j = start(c -> RemotePair.join(p.bIn, p.bOut, inv, JOIN_INFO, c, random), join, joinerSays);
        h.join(10_000);
        j.join(10_000);
        return new Run[]{host, join};
    }

    @Test public void nearbyInvitesRoundTripAndRejectJunk() {
        RemotePair.Invite inv = RemotePair.nearbyInvite(1_000_000L, random);
        String txt = RemotePair.encodeNearby(inv);
        assertTrue("fits an mDNS TXT value", txt.length() < 100);
        RemotePair.Invite back = RemotePair.decodeNearby(txt);
        assertNotNull(back);
        assertTrue(back.sameAs(inv));
        assertArrayEquals(inv.secret, back.secret);
        assertEquals(inv.expiresAt, back.expiresAt);
        assertTrue(RemotePair.nearbyServiceName(inv).startsWith(RemotePair.NEARBY_PREFIX));
        assertTrue(RemotePair.isNearby(inv));
        assertTrue(RemotePair.isNearby(back));
        assertFalse(RemotePair.isNearby(RemotePair.Invite.create(HOST_NET, 1_000_000L, random)));
        assertTrue("short enough for a DNS label", RemotePair.nearbyServiceName(inv).length() <= 63);
        assertNull(RemotePair.decodeNearby(txt.substring(1)));
        assertNull(RemotePair.decodeNearby("not an invite"));
        assertNull(RemotePair.decodeNearby(null));
    }

    @Test public void invitesAndRepliesRoundTrip() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, 1000, random);
        String text = "Here's my invite 🐾 " + RemotePair.encodeInvite(inv) + "\nsee you";
        RemotePair.Invite back = RemotePair.decodeInvite(text);
        assertNotNull(back);
        assertTrue(back.sameAs(inv));
        assertArrayEquals(inv.secret, back.secret);
        assertEquals(1000 + RemotePair.INVITE_TTL_MS, back.expiresAt);
        assertEquals(HOST_NET, back.info);
        assertFalse(back.expired(1000));
        assertTrue(back.expired(1000 + RemotePair.INVITE_TTL_MS + 1));
        assertNull(RemotePair.decodeInvite("no invite"));
        assertNull(RemotePair.decodeInvite("PUPI1.AAAA"));

        String joinNet = "PUPA1\nport 47391\naddr 2001:db8::2\nat 2\n";
        String reply = RemotePair.encodeReply(inv, joinNet);
        assertEquals(joinNet, RemotePair.decodeReply(inv, "reply: " + reply));
        RemotePair.Invite other = RemotePair.Invite.create(HOST_NET, 1000, random);
        assertNull("a reply only fits its own invite", RemotePair.decodeReply(other, reply));
        String tampered = reply.substring(0, reply.length() - 4) + (reply.endsWith("AAAA") ? "BBBB" : "AAAA");
        assertNull(RemotePair.decodeReply(inv, tampered));
    }

    @Test public void bothConfirmingGivesBothTheSameKey() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        Run[] r = pair(inv, true, true);
        assertNull(r[0].error.get());
        assertNull(r[1].error.get());
        assertEquals("both phones show the same number", r[0].number.get(), r[1].number.get());
        assertTrue(r[0].number.get().matches("\\d{3} \\d{3}"));
        assertArrayEquals(r[0].result.get().key, r[1].result.get().key);
        assertEquals(SyncCrypto.KEY_BYTES, r[0].result.get().key.length);
        assertFalse("the key isn't the invite secret", java.util.Arrays.equals(inv.secret, java.util.Arrays.copyOf(r[0].result.get().key, 16)));
        assertEquals(JOIN_INFO, r[0].result.get().peerInfo);
        assertEquals(HOST_INFO, r[1].result.get().peerInfo);
    }

    @Test public void eitherPersonSayingNoStopsBoth() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        for (boolean[] says : new boolean[][]{{false, true}, {true, false}, {false, false}}) {
            Run[] r = pair(inv, says[0], says[1]);
            assertNull(r[0].result.get());
            assertNull(r[1].result.get());
            assertTrue(r[0].error.get() instanceof RemotePair.NotConfirmed);
            assertTrue(r[1].error.get() instanceof RemotePair.NotConfirmed);
            // A side that said yes learns it was the partner who said no.
            if (says[0]) assertTrue(((RemotePair.NotConfirmed) r[0].error.get()).byPartner);
            if (says[1]) assertTrue(((RemotePair.NotConfirmed) r[1].error.get()).byPartner);
        }
    }

    /** One person taps "Different" while the other is still looking: the other phone's question closes at once. */
    @Test public void aNoClosesTheOtherPhonesQuestion() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        Pipe p = new Pipe();
        final java.util.concurrent.LinkedBlockingQueue<Boolean> hostAnswer = new java.util.concurrent.LinkedBlockingQueue<>();
        final AtomicReference<Throwable> hostErr = new AtomicReference<>(), joinErr = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();
        RemotePair.Confirm waiting = new RemotePair.Confirm() {
            @Override public boolean confirm(String n, String peer) throws Exception {
                Boolean b = hostAnswer.poll(20, java.util.concurrent.TimeUnit.SECONDS); // a person who hasn't answered yet
                return b != null && b;
            }
            @Override public void peerStopped() { stopped.set(true); hostAnswer.offer(false); }
        };
        long t0 = System.currentTimeMillis();
        Thread h = new Thread(() -> { try { RemotePair.host(p.aIn, p.aOut, inv, HOST_INFO, waiting, random); } catch (Throwable e) { hostErr.set(e); } });
        Thread j = new Thread(() -> { try { RemotePair.join(p.bIn, p.bOut, inv, JOIN_INFO, (n, peer) -> false, random); } catch (Throwable e) { joinErr.set(e); } });
        h.start(); j.start();
        h.join(15_000); j.join(15_000);
        assertFalse(h.isAlive());
        assertTrue("the waiting phone stopped well before its own timeout", System.currentTimeMillis() - t0 < 10_000);
        assertTrue(stopped.get());
        assertTrue(hostErr.get() instanceof RemotePair.NotConfirmed);
        assertTrue(((RemotePair.NotConfirmed) hostErr.get()).byPartner);
        assertTrue(joinErr.get() instanceof RemotePair.NotConfirmed);
        assertFalse(((RemotePair.NotConfirmed) joinErr.get()).byPartner);
    }

    @Test public void freshKeysEachTimeSoNumbersDiffer() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        Run[] a = pair(inv, true, true), b = pair(inv, true, true);
        assertFalse(java.util.Arrays.equals(a[0].result.get().key, b[0].result.get().key));
    }

    /**
     * Someone who read the invite sits between the phones and runs one exchange with each. They can't make the two
     * numbers agree (beyond a one-in-a-million chance), so the people see different numbers and stop.
     */
    @Test public void aGoBetweenGetsDifferentNumbers() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        int same = 0;
        for (int i = 0; i < 20; i++) {
            Run[] toHost = pair(inv, true, true);   // attacker posing as the joiner
            Run[] toJoiner = pair(inv, true, true); // attacker posing as the host
            if (toHost[0].number.get().equals(toJoiner[1].number.get())) same++;
            assertFalse(java.util.Arrays.equals(toHost[0].result.get().key, toJoiner[1].result.get().key));
        }
        assertTrue(same <= 1);
    }

    @Test public void joinerMustRevealTheKeyItCommittedTo() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        Pipe p = new Pipe();
        Run host = new Run();
        Thread h = start(c -> RemotePair.host(p.aIn, p.aOut, inv, HOST_INFO, c, random), host, true);
        KeyPair committed = RemotePair.newKeyPair(), swapped = RemotePair.newKeyPair();
        SyncProtocol.writeFrame(p.bOut, RemotePair.sha256("PUPC-COMMIT".getBytes(), committed.getPublic().getEncoded()));
        RemoteLink.readSmall(p.bIn, 256);
        SyncProtocol.writeFrame(p.bOut, swapped.getPublic().getEncoded()); // chosen after seeing the host's key
        h.join(5000);
        assertNull(host.result.get());
        assertNull("the number is never shown", host.number.get());
        assertTrue(host.error.get() instanceof SyncProtocol.ProtocolException);
    }

    @Test public void inviteKnocksNeedTheSecret() throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, 0, random);
        byte[] k = RemoteLink.knockWith(SyncProtocol.TYPE_INVITE, RemotePair.JOIN_LABEL, inv.secret, RemoteLink.FLAG_CLIENT, random);
        assertNotNull(RemoteLink.verifyInviteKnock(inv.secret, k));
        assertNull(RemoteLink.verifyInviteKnock(SyncCrypto.randomBytes(random, 16), k));
        // A paired-sync knock is not an invite knock, and the other way round.
        byte[] key = SyncCrypto.randomBytes(random, 32);
        assertNull(RemoteLink.verifyInviteKnock(key, RemoteLink.knock(key, (byte) 1, random)));
        assertNull(RemoteLink.verifyKnock(inv.secret, k));
    }

    /** Counts what one side writes, to see the "still here" frames go out. */
    private static final class Counting extends java.io.FilterOutputStream {
        final java.util.concurrent.atomic.AtomicInteger flushes = new java.util.concurrent.atomic.AtomicInteger();
        Counting(java.io.OutputStream o) { super(o); }
        @Override public void write(byte[] b, int off, int len) throws java.io.IOException { out.write(b, off, len); }
        @Override public void flush() throws java.io.IOException { flushes.incrementAndGet(); out.flush(); }
    }

    private Run[] slowPair(String hostInfo, String joinInfo, long hostLooksMs, Counting[] hostOut) throws Exception {
        RemotePair.Invite inv = RemotePair.Invite.create(HOST_NET, System.currentTimeMillis(), random);
        Pipe p = new Pipe();
        Counting out = new Counting(p.aOut);
        hostOut[0] = out;
        Run host = new Run(), join = new Run();
        final java.util.concurrent.atomic.AtomicInteger atNumber = new java.util.concurrent.atomic.AtomicInteger(-1);
        Thread h = new Thread(() -> {
            try {
                host.result.set(RemotePair.host(p.aIn, out, inv, hostInfo, (n, peer) -> {
                    host.number.set(n);
                    atNumber.set(out.flushes.get());
                    Thread.sleep(hostLooksMs);
                    host.peer.set(String.valueOf(out.flushes.get() - atNumber.get()));
                    return true;
                }, random));
            } catch (Throwable e) { host.error.set(e); }
        });
        h.start();
        Thread j = start(c -> RemotePair.join(p.bIn, p.bOut, inv, joinInfo, c, random), join, true);
        h.join(10_000);
        j.join(10_000);
        return new Run[]{host, join};
    }

    @Test public void stillHereFramesKeepTheLineBusyWhileTheNumberShows() throws Exception {
        long was = RemotePair.keepaliveMs;
        RemotePair.keepaliveMs = 40;
        try {
            String hostInfo = "{\"deviceId\":\"d-host\",\"name\":\"Alex\"," + RemotePair.KEEPALIVE_FLAG + "}";
            String joinInfo = "{\"deviceId\":\"d-join\",\"name\":\"Nebula\"," + RemotePair.KEEPALIVE_FLAG + "}";
            Counting[] out = new Counting[1];
            Run[] r = slowPair(hostInfo, joinInfo, 400, out);
            assertNull(r[0].error.get());
            assertNull(r[1].error.get());
            assertArrayEquals(r[0].result.get().key, r[1].result.get().key);
            assertTrue("the host sent still-here frames while its person looked: " + r[0].peer.get(), Integer.parseInt(r[0].peer.get()) >= 3);
        } finally { RemotePair.keepaliveMs = was; }
    }

    @Test public void anOlderPhoneWithoutStillHereStillPairs() throws Exception {
        long was = RemotePair.keepaliveMs;
        RemotePair.keepaliveMs = 40;
        try {
            String hostInfo = "{\"deviceId\":\"d-host\",\"name\":\"Alex\"," + RemotePair.KEEPALIVE_FLAG + "}";
            Counting[] out = new Counting[1];
            Run[] r = slowPair(hostInfo, JOIN_INFO, 300, out); // the joiner is an older version
            assertNull(r[0].error.get());
            assertNull(r[1].error.get());
            assertArrayEquals(r[0].result.get().key, r[1].result.get().key);
            assertEquals("nothing an older phone wouldn't understand", "0", r[0].peer.get());
        } finally { RemotePair.keepaliveMs = was; }
    }
}
