package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.puptracker.relay.PupRelay;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Always-on lines and the mailbox (2.5): RelayLine and Mailbox against the real relay program. */
public class RelayLineTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final SecureRandom random = new SecureRandom();
    private final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
    private final String idA = "phoneA_1", idB = "phoneB_2";
    private PupRelay relay;
    private int port;
    private final List<RelayLine> open = new ArrayList<>();

    @Before public void startRelay() throws IOException { startRelay(0, null); }

    private void startRelay(int p, File dir) throws IOException {
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), p)).quiet();
        if (dir != null) relay.keepIn(dir);
        relay.start();
        port = relay.port();
    }

    @After public void stop() {
        for (RelayLine l : open) l.close();
        relay.close();
    }

    /** What a line heard. */
    private static final class Heard implements RelayLine.Handler {
        final LinkedBlockingQueue<Boolean> states = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> presence = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Object[]> letters = new LinkedBlockingQueue<>();
        @Override public void onState(RelayLine line, boolean connected, String problem) { states.add(connected); }
        @Override public void onPresence(RelayLine line, String inbox, boolean present) { presence.add(inbox + (present ? "+" : "-")); }
        @Override public void onLetter(RelayLine line, String inbox, byte[] id, int slot, byte[] blob) { letters.add(new Object[]{inbox, id, slot, blob}); }
    }

    private byte[] claimOf(String id) throws GeneralSecurityException { return Mailbox.claim(key, id); }
    private byte[] inboxOf(String id) throws GeneralSecurityException { return Mailbox.inbox(claimOf(id)); }
    private String hexInbox(String id) throws GeneralSecurityException { return RelayLine.hex(inboxOf(id), 0, 32); }

    /** A phone's line: its own inbox, watching the partner's. Waits until it's connected. */
    private RelayLine line(String me, String partner, Heard h) throws Exception {
        RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)), 8, h);
        l.setInterest(Collections.singletonList(claimOf(me)), Collections.singletonList(inboxOf(partner)));
        open.add(l);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        return l;
    }

    private byte[] letter(int slot, byte kind, long seq, String payload) throws Exception {
        return Mailbox.seal(key, inboxOf(idB), slot, new Mailbox.Letter(kind, seq, System.currentTimeMillis(), idA, idB, payload), random);
    }

    @Test public void sealedLettersOpenOnlyWithTheRightKeyInboxAndSlot() throws Exception {
        String big = new String(new char[100_000]).replace('\0', 'x') + "ünïcode";
        byte[] blob = letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 7, big);
        assertTrue("compressed", blob.length < 10_000);
        Mailbox.Letter l = Mailbox.open(key, inboxOf(idB), Mailbox.SLOT_SYNC, blob);
        assertEquals(Mailbox.SYNC, l.kind);
        assertEquals(7, l.seq);
        assertEquals(idA, l.from);
        assertEquals(idB, l.to);
        assertEquals(big, l.payload);
        try { Mailbox.open(key, inboxOf(idB), Mailbox.SLOT_REPLY, blob); fail("other slot"); } catch (GeneralSecurityException expected) { }
        try { Mailbox.open(key, inboxOf(idA), Mailbox.SLOT_SYNC, blob); fail("other inbox"); } catch (GeneralSecurityException expected) { }
        byte[] other = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
        try { Mailbox.open(other, inboxOf(idB), Mailbox.SLOT_SYNC, blob); fail("other key"); } catch (GeneralSecurityException expected) { }
        blob[blob.length - 3] ^= 1;
        try { Mailbox.open(key, inboxOf(idB), Mailbox.SLOT_SYNC, blob); fail("changed"); } catch (GeneralSecurityException expected) { }
    }

    @Test public void claimsDependOnKeyAndPhoneAndDontShowTheKey() throws Exception {
        assertArrayEquals(claimOf(idA), Mailbox.claim(key.clone(), idA));
        assertFalse(java.util.Arrays.equals(claimOf(idA), claimOf(idB)));
        assertFalse(java.util.Arrays.equals(claimOf(idA), Mailbox.claim(SyncCrypto.randomBytes(random, 32), idA)));
        assertFalse(java.util.Arrays.equals(claimOf(idA), inboxOf(idA)));
    }

    @Test public void lettersArriveAtOnceAndPresenceIsTold() throws Exception {
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(hexInbox(idB) + "-", ha.presence.poll(5, TimeUnit.SECONDS));
        RelayLine b = line(idB, idA, hb);
        assertEquals(hexInbox(idB) + "+", ha.presence.poll(5, TimeUnit.SECONDS));
        assertEquals(hexInbox(idA) + "+", hb.presence.poll(5, TimeUnit.SECONDS));
        assertTrue(a.isPresent(hexInbox(idB)));

        int st = a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "{\"hello\":1}"), 5000);
        assertEquals(RelayLine.NOW | RelayLine.KEPT, st);
        Object[] got = hb.letters.poll(5, TimeUnit.SECONDS);
        assertNotNull(got);
        assertEquals(hexInbox(idB), got[0]);
        assertEquals(Mailbox.SLOT_SYNC, got[2]);
        assertEquals("{\"hello\":1}", Mailbox.open(key, inboxOf(idB), Mailbox.SLOT_SYNC, (byte[]) got[3]).payload);
        assertEquals(1, relay.keptMessages());
        b.ack((byte[]) got[1]);
        waitFor(() -> relay.keptMessages() == 0);

        b.close();
        assertEquals(hexInbox(idB) + "-", ha.presence.poll(5, TimeUnit.SECONDS));
    }

    @Test public void aLetterWaitsForAnOfflinePhoneAndOnlyTheNewestIsKept() throws Exception {
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "old"), 5000));
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 2, "new"), 5000));
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), true, Mailbox.SLOT_REPLY, letter(Mailbox.SLOT_REPLY, Mailbox.REPLY, 3, "reply"), 5000));
        // A "now" letter for a phone that isn't there is dropped.
        assertEquals(0, a.post(inboxOf(idB), false, Mailbox.SLOT_NOW, letter(Mailbox.SLOT_NOW, Mailbox.MEET, 4, ""), 5000));
        assertEquals(2, relay.keptMessages());

        RelayLine b = line(idB, idA, hb);
        List<String> payloads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Object[] got = hb.letters.poll(5, TimeUnit.SECONDS);
            assertNotNull(got);
            payloads.add(Mailbox.open(key, inboxOf(idB), (Integer) got[2], (byte[]) got[3]).payload);
            b.ack((byte[]) got[1]);
        }
        assertEquals(java.util.Arrays.asList("new", "reply"), payloads);
        assertNull(hb.letters.poll(300, TimeUnit.MILLISECONDS));
        waitFor(() -> relay.keptMessages() == 0);
    }

    @Test public void onlyTheInboxOwnerCanMakeTheRelayForgetALetter() throws Exception {
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "x"), 5000);
        RelayLine b = line(idB, idA, hb);
        Object[] got = hb.letters.poll(5, TimeUnit.SECONDS);
        assertNotNull(got);
        a.ack((byte[]) got[1]); // the sender (or a stranger) can't
        Thread.sleep(300);
        assertEquals(1, relay.keptMessages());
        b.ack((byte[]) got[1]);
        waitFor(() -> relay.keptMessages() == 0);
    }

    @Test public void aStrangerWithoutTheClaimGetsNothing() throws Exception {
        Heard ha = new Heard(), hs = new Heard();
        RelayLine a = line(idA, idB, ha);
        a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "secret"), 5000);
        // Knowing the inbox (say from watching it) isn't enough: claiming takes what only the pair can make.
        RelayLine s = new RelayLine("x", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)), 8, hs);
        open.add(s);
        s.setInterest(Collections.singletonList(inboxOf(idB)), Collections.<byte[]>emptyList());
        s.start();
        assertEquals(Boolean.TRUE, hs.states.poll(5, TimeUnit.SECONDS));
        assertNull(hs.letters.poll(500, TimeUnit.MILLISECONDS));
        assertEquals(1, relay.keptMessages());
    }

    @Test public void keptLettersSurviveARelayRestart() throws Exception {
        relay.close();
        File dir = tmp.newFolder("mailbox");
        startRelay(0, dir);
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "kept"), 5000));
        a.close();
        int was = port;
        relay.close();
        startRelay(was, dir);
        assertEquals(1, relay.keptMessages());
        RelayLine b = line(idB, idA, hb);
        Object[] got = hb.letters.poll(5, TimeUnit.SECONDS);
        assertNotNull(got);
        assertEquals("kept", Mailbox.open(key, inboxOf(idB), Mailbox.SLOT_SYNC, (byte[]) got[3]).payload);
        b.ack((byte[]) got[1]);
        waitFor(() -> relay.keptMessages() == 0);
        String[] left = dir.list((d, n) -> n.endsWith(".msg"));
        assertEquals(0, left == null ? 0 : left.length);
    }

    @Test public void theLineComesBackAfterTheRelayRestarts() throws Exception {
        Heard ha = new Heard();
        RelayLine a = line(idA, idB, ha);
        int was = port;
        relay.close();
        assertEquals(Boolean.FALSE, ha.states.poll(5, TimeUnit.SECONDS));
        startRelay(was, null);
        assertEquals(Boolean.TRUE, ha.states.poll(10, TimeUnit.SECONDS));
        a.kick(); // a ping that the relay answers keeps the line
        Thread.sleep(500);
        assertTrue(a.isConnected());
    }

    @Test public void anOldRelaySaysItNeedsUpdating() throws Exception {
        try (ServerSocket old = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (Socket s = old.accept()) { InputStream in = s.getInputStream(); in.read(new byte[9]); Thread.sleep(200); }
                catch (Exception ignored) { }
            });
            t.start();
            Heard h = new Heard();
            RelayLine l = new RelayLine("old", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), old.getLocalPort())), 8, h);
            open.add(l);
            l.start();
            waitFor(() -> "relay needs updating".equals(l.problem()));
            assertFalse(l.isConnected());
        }
    }

    @Test public void postingWhileDownFailsQuickly() throws Exception {
        RelayLine l = new RelayLine("none", Collections::emptyList, 8, new Heard());
        open.add(l);
        l.start();
        try { l.post(new byte[32], true, 1, new byte[10], 1000); fail(); } catch (IOException expected) { }
    }

    private interface Cond { boolean ok() throws Exception; }

    private static void waitFor(Cond c) throws Exception {
        long until = System.currentTimeMillis() + 5000;
        while (!c.ok()) {
            if (System.currentTimeMillis() > until) fail("timed out");
            Thread.sleep(50);
        }
    }
}
