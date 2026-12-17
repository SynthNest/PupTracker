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
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** The relay key and private relays (2.7), against the real relay code. */
public class RelayKeyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String KEY = "WXYZ-2345-6789-ABCD", ADMIN = "ABCD-EFGH-JKLM-NPQR";
    private PupRelay relay;
    private InetSocketAddress at;
    private final List<RelayLine> lines = new ArrayList<>();

    @Before public void start() throws IOException {
        No443.on();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        relay.relayKeyCode(KEY);
        relay.adminCode(ADMIN);
        relay.start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
    }

    @After public void stop() {
        for (RelayLine l : lines) l.close();
        relay.close();
        RelayKey.remember(at, null);
        No443.off();
    }

    private static byte[] key(String code) { return RelayKey.key(RelayKey.normalize(code)); }

    private static void waitFor(java.util.function.BooleanSupplier ok) throws InterruptedException {
        long end = System.currentTimeMillis() + 8000;
        while (!ok.getAsBoolean()) { if (System.currentTimeMillis() > end) fail("timed out"); Thread.sleep(25); }
    }

    @Test public void phoneAndRelayMakeTheSameKeyAndAddressesCanCarryIt() {
        assertArrayEquals(PupRelay.relayKeyOf(PupRelay.normalizeAdminCode(KEY)), key(KEY));
        assertEquals(KEY, relay.relayKeyCode());
        String[] s = RelayKey.split("203.0.113.7:48400#wxyz-2345-6789-abcd");
        assertEquals("203.0.113.7:48400", s[0]);
        assertEquals("WXYZ23456789ABCD", s[1]);
        assertNull(RelayKey.split("203.0.113.7:48400#nope")[1]);
        assertNull(RelayKey.split("203.0.113.7:48400")[1]);
        assertEquals(KEY, RelayKey.format("WXYZ23456789ABCD"));
    }

    @Test public void anOpenRelayServesPhonesWithAndWithoutTheKey() throws IOException {
        assertTrue(RelayLink.check(at, 5000) >= 0);
        RelayKey.remember(at, key(KEY));
        assertTrue(RelayLink.check(at, 5000) >= 0);
    }

    @Test public void aPrivateRelayServesOnlyPhonesWithItsKey() throws IOException {
        assertTrue(relay.setPrivate(true));
        try { RelayLink.check(at, 5000); fail("a phone without the key got in"); }
        catch (RelayKey.Refused e) { assertEquals(RelayKey.PRIVATE, e.reason); }
        RelayKey.remember(at, key("BBBB-BBBB-BBBB-BBBB"));
        try { RelayLink.check(at, 5000); fail("a wrong key got in"); }
        catch (RelayKey.Refused e) { assertEquals(RelayKey.WRONG_KEY, e.reason); }
        RelayKey.remember(at, key(KEY));
        assertTrue(RelayLink.check(at, 5000) >= 0);
    }

    @Test public void tooManyWrongKeysFromOnePlaceAreStopped() throws IOException {
        relay.maxWrongKeysPerAddress = 3;
        relay.setPrivate(true);
        RelayKey.remember(at, key("BBBB-BBBB-BBBB-BBBB"));
        for (int i = 0; i < 3; i++) {
            try { RelayLink.check(at, 5000); fail(); } catch (RelayKey.Refused e) { assertEquals(RelayKey.WRONG_KEY, e.reason); }
        }
        RelayKey.remember(at, key(KEY)); // even the right key waits now (from here), so guessing gets nowhere
        try { RelayLink.check(at, 5000); fail("still taking guesses"); } catch (RelayKey.Refused e) { assertEquals(RelayKey.WRONG_KEY, e.reason); }
    }

    @Test public void aPhoneWithAnOldKeyDoesntLockOutOthersOnItsInternetAddress() throws IOException { // 2.9.7
        relay.setPrivate(true);
        RelayKey.remember(at, key("BBBB-BBBB-BBBB-BBBB"));
        for (int i = 0; i < 30; i++) { // an old key, tried every few minutes for over an hour: more than the old limit (20)
            try { RelayLink.check(at, 5000); fail(); } catch (RelayKey.Refused e) { assertEquals(RelayKey.WRONG_KEY, e.reason); }
        }
        RelayKey.remember(at, key(KEY)); // a housemate with the right key still gets in
        assertTrue(RelayLink.check(at, 5000) >= 0);
        assertTrue("guessing must stay limited", relay.maxWrongKeysPerAddress <= 1000);
    }

    @Test public void aFullRelayDropsSilentStrangersSoAPhoneGetsIn() throws Exception { // 2.9.7
        relay.setPrivate(true);
        relay.maxConnections = 4;
        RelayKey.remember(at, key(KEY));
        Socket phone = new Socket(); // a phone that proved the key: never dropped to make room
        phone.connect(at, 5000);
        RelayKey.prove(phone, at, 5000);
        List<Socket> silent = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) { Socket x = new Socket(); x.connect(at, 5000); silent.add(x); Thread.sleep(50); }
            Thread.sleep(200); // the relay is full now: 1 phone + 3 strangers that never say anything
            assertTrue("a phone gets in", RelayLink.check(at, 5000) >= 0);
            silent.get(0).setSoTimeout(3000);
            assertEquals("the oldest stranger made room", -1, silent.get(0).getInputStream().read());
            phone.setSoTimeout(300);
            try { assertTrue(phone.getInputStream().read() >= 0); fail("the phone's connection should still be open and quiet"); }
            catch (java.net.SocketTimeoutException stillOpen) { /* good */ }
        } finally {
            for (Socket x : silent) x.close();
            phone.close();
        }
    }

    @Test public void twoPhonesWithTheKeyMeetAtAPrivateRelayAndOneWithoutIsToldWhy() throws Exception {
        relay.setPrivate(true);
        RelayLink.Outcome o = new RelayLink.Outcome();
        byte[] token = RelayLink.token(new byte[32]);
        assertNull(RelayLink.meet(at, token, phone(), System.currentTimeMillis() + 2000, new AtomicBoolean(), o));
        assertTrue(o.reached);
        assertTrue(o.needsKey);

        RelayKey.remember(at, key(KEY));
        AtomicReference<RelayLink.Met> other = new AtomicReference<>();
        Thread t = new Thread(() -> other.set(RelayLink.meet(at, token, phone(), System.currentTimeMillis() + 5000, new AtomicBoolean(), null)));
        t.start();
        RelayLink.Met me = RelayLink.meet(at, token, phone(), System.currentTimeMillis() + 5000, new AtomicBoolean(), new RelayLink.Outcome());
        t.join(6000);
        assertNotNull(me);
        assertNotNull(other.get());
        me.socket.getOutputStream().write(7);
        assertEquals(7, other.get().socket.getInputStream().read());
        RelayLink.close(me.socket);
        RelayLink.close(other.get().socket);
    }

    private static byte[] phone() { byte[] p = new byte[RelayLink.PHONE_LEN]; new SecureRandom().nextBytes(p); return p; }

    private static final class Watch implements RelayLine.Handler {
        volatile boolean connected;
        @Override public void onState(RelayLine line, boolean c, String problem) { connected = c; }
        @Override public void onPresence(RelayLine line, String inboxHex, boolean present) { }
        @Override public void onLetter(RelayLine line, String inboxHex, byte[] id, int slot, byte[] blob) { }
    }

    private RelayLine line(Watch w) {
        RelayLine l = new RelayLine("t", () -> Collections.singletonList(at), 8, w);
        lines.add(l);
        l.start();
        return l;
    }

    @Test public void anAlwaysOnLineNeedsTheKeyAtAPrivateRelay() throws Exception {
        relay.setPrivate(true);
        Watch w = new Watch();
        RelayLine l = line(w);
        waitFor(() -> "private relay".equals(l.problem()));
        assertFalse(l.isConnected());
        l.close();
        RelayKey.remember(at, key(KEY));
        Watch w2 = new Watch();
        RelayLine l2 = line(w2);
        waitFor(() -> w2.connected);
    }

    @Test public void turningPrivateOnDropsPhonesWithoutTheKeyButNotThoseWithIt() throws Exception {
        Watch plain = new Watch();
        RelayLine p = line(plain);
        waitFor(() -> plain.connected);
        InetSocketAddress same = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), relay.port());
        RelayKey.remember(same, key(KEY));
        Watch keyed = new Watch();
        RelayLine k = new RelayLine("k", () -> Collections.singletonList(same), 8, keyed);
        lines.add(k);
        k.start();
        waitFor(() -> keyed.connected);
        try {
            relay.setPrivate(true);
            waitFor(() -> !plain.connected);
            Thread.sleep(300);
            assertTrue(keyed.connected);
        } finally { RelayKey.remember(same, null); }
        assertFalse(p.isConnected());
    }

    @Test public void theOwnersPhoneTurnsPrivateOnAndGetsTheKeySealed() throws Exception {
        byte[] admin = RelayAdmin.key(RelayAdmin.normalizeCode(ADMIN));
        String status = RelayAdmin.ask(at, admin, RelayAdmin.STATUS, 5000);
        assertTrue(status, status.contains("\"private\":false"));
        assertEquals("WXYZ23456789ABCD", RelayAdmin.relayKeyIn(status));
        assertFalse(status, status.contains("WXYZ23456789ABCD\",\"key")); // only sealed on the wire: keyCode is added by the phone
        status = RelayAdmin.ask(at, admin, RelayAdmin.PRIVATE, 5000);
        assertTrue(status, status.contains("\"private\":true"));
        assertTrue(relay.privateOnly);
        status = RelayAdmin.ask(at, admin, RelayAdmin.OPEN, 5000);
        assertTrue(status, status.contains("\"private\":false"));
        assertFalse(relay.privateOnly);
    }

    @Test public void theKeyIsSealedOnTheWire() throws Exception {
        // Read the raw answer: the relay's key must not be in it in the clear.
        byte[] admin = RelayAdmin.key(RelayAdmin.normalizeCode(ADMIN));
        try (Socket s = new Socket()) {
            s.connect(at, 5000);
            s.setSoTimeout(5000);
            s.getOutputStream().write("PUPADMN1".getBytes(StandardCharsets.US_ASCII));
            InputStream in = s.getInputStream();
            assertEquals('H', in.read());
            in.read();
            byte[] challenge = new byte[32];
            new java.io.DataInputStream(in).readFully(challenge);
            byte[] cmd = {RelayAdmin.STATUS};
            s.getOutputStream().write(cmd);
            s.getOutputStream().write(RemoteLink.hmac(admin, SyncProtocol.concat("PUPADMIN1".getBytes(StandardCharsets.US_ASCII), challenge, cmd)));
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            try { while ((n = in.read(buf)) > 0) all.write(buf, 0, n); } catch (IOException ignored) { }
            String raw = new String(all.toByteArray(), StandardCharsets.ISO_8859_1);
            assertTrue(raw, raw.contains("\"key\":\""));
            assertFalse(raw, raw.contains("WXYZ23456789ABCD"));
        }
    }

    @Test public void theKeyFileKeepsTheKeyAndThePrivateSetting() throws IOException {
        File f = new File(tmp.getRoot(), "relay-key.txt");
        PupRelay a = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().keyFile(f);
        String made = a.relayKeyCode();
        assertNotNull(RelayKey.normalize(made));
        assertFalse(a.privateOnly);
        a.setPrivate(true);
        String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII);
        assertTrue(text, text.startsWith(made));
        assertTrue(text, text.contains("private: yes"));
        PupRelay b = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().keyFile(f);
        assertEquals(made, b.relayKeyCode());
        assertTrue(b.privateOnly);
        a.close();
        b.close();
    }

    @Test public void updatesAndTheInvitePageStayOpenWhenPrivate() throws IOException {
        relay.setPrivate(true);
        try (Socket s = new Socket()) {
            s.connect(at, 5000);
            s.setSoTimeout(5000);
            s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] b = new byte[12];
            new java.io.DataInputStream(s.getInputStream()).readFully(b);
            assertTrue(new String(b, StandardCharsets.US_ASCII).startsWith("HTTP/1."));
        }
    }

    @Test public void partnersTellEachOtherTheKeysOfTheirRelays() {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 48300;
        i.relays.add("203.0.113.7:48400");
        i.relayKeys.put("203.0.113.7:48400", "WXYZ23456789ABCD");
        i.relayKeys.put("198.51.100.1:48400", "AAAAAAAAAAAAAAAA"); // not one of its relays: not sent
        String text = RemoteLink.format(i);
        assertFalse(text, text.contains("198.51.100.1"));
        RemoteLink.Info back = RemoteLink.parse(text, false);
        assertEquals("WXYZ23456789ABCD", back.relayKeys.get("203.0.113.7:48400"));
        assertEquals(1, back.relayKeys.size());
        assertTrue(back.samePlaces(RemoteLink.parse(text, false)));
        // A malformed key line is ignored, not trusted.
        assertTrue(RemoteLink.parse(text.replace("WXYZ23456789ABCD", "nope"), false).relayKeys.isEmpty());
    }
}
