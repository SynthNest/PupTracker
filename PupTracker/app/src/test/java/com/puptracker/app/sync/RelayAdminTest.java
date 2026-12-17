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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Remote control of a relay by its owner (2.6.1), against the real relay code. */
public class RelayAdminTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String CODE = "ABCD-EFGH-JKLM-NPQR";
    private PupRelay relay;
    private InetSocketAddress at;

    @Before public void start() throws IOException {
        No443.on();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        relay.adminCode(CODE);
        relay.start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
    }

    @After public void stop() { relay.close(); No443.off(); }

    private static byte[] key(String code) { return RelayAdmin.key(RelayAdmin.normalizeCode(code)); }

    @Test public void phoneAndRelayMakeTheSameKeyFromACode() {
        assertEquals("ABCDEFGHJKLMNPQR", RelayAdmin.normalizeCode(" abcd-efgh jklm-npqr "));
        assertNull(RelayAdmin.normalizeCode("ABCD-EFGH-JKLM-NPQ0")); // 0 isn't in the alphabet
        assertNull(RelayAdmin.normalizeCode("ABCD-EFGH-JKLM"));
        assertArrayEquals(PupRelay.adminKey(PupRelay.normalizeAdminCode(CODE)), key(CODE));
        String fresh = PupRelay.newAdminCode(new SecureRandom());
        assertNotNull(RelayAdmin.normalizeCode(fresh));
        assertEquals(19, fresh.length());
    }

    @Test public void theRightCodeGetsTheRelaysStatus() throws IOException {
        String status = RelayAdmin.ask(at, key(CODE), RelayAdmin.STATUS, 5000);
        assertTrue(status, status.contains("\"version\":\"" + PupRelay.VERSION + "\""));
        assertTrue(status, status.contains("\"canRestart\":false"));
    }

    @Test public void aWrongCodeIsRefusedAndTooManyStopRemoteControlForAWhile() throws IOException {
        for (int i = 0; i < relay.maxAdminFailsPerAddress; i++) {
            try { RelayAdmin.ask(at, key("BBBB-BBBB-BBBB-BBBB"), RelayAdmin.STATUS, 5000); fail("a wrong code was taken"); }
            catch (RelayAdmin.Refused e) { assertEquals(RelayAdmin.WRONG, e.reason); }
        }
        // Now even the right code waits (from this address), so guessing gets nowhere.
        try { RelayAdmin.ask(at, key(CODE), RelayAdmin.STATUS, 5000); fail("still taking codes"); }
        catch (RelayAdmin.Refused e) { assertEquals(RelayAdmin.LOCKED, e.reason); }
    }

    /** One wrong answer to the remote-control challenge, sent from a chosen local address; the relay's 2-byte reply. */
    private String wrongFrom(String local) throws IOException {
        try (Socket s = new Socket()) {
            s.bind(new InetSocketAddress(InetAddress.getByName(local), 0));
            s.connect(at, 5000);
            s.setSoTimeout(5000);
            s.getOutputStream().write("PUPADMN1".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            java.io.DataInputStream in = new java.io.DataInputStream(s.getInputStream());
            int first = in.read();
            if (first != 'H') return (char) first + "" + in.read();
            in.readFully(new byte[33]);
            byte[] ask = new byte[33];
            new java.security.SecureRandom().nextBytes(ask);
            ask[0] = 's';
            s.getOutputStream().write(ask);
            return (char) in.read() + "" + in.read();
        }
    }

    @Test public void strangersFromManyPlacesCantLockTheOwnerOut() throws IOException { // 2.9.7
        for (int a = 2; a <= 7; a++) { // 6 places × 5 wrong tries = 30, more than the old limit for everyone (20)
            String local = "127.0.0." + a;
            try { for (int i = 0; i < relay.maxAdminFailsPerAddress; i++) assertEquals("X" + RelayAdmin.WRONG, wrongFrom(local)); }
            catch (java.net.BindException e) { org.junit.Assume.assumeNoException("this system has no " + local, e); }
            assertEquals("X" + RelayAdmin.LOCKED, wrongFrom(local)); // each place is stopped
        }
        String status = RelayAdmin.ask(at, key(CODE), RelayAdmin.STATUS, 5000); // the owner, from elsewhere, still gets in
        assertTrue(status.contains("\"version\""));
    }

    @Test public void restartOnlyWhenTheRelayCanAndOnlyWithTheCode() throws Exception {
        try { RelayAdmin.ask(at, key(CODE), RelayAdmin.RESTART, 5000); fail("restarted without a way to"); }
        catch (RelayAdmin.Refused e) { assertEquals(RelayAdmin.CANT, e.reason); }
        CountDownLatch restarted = new CountDownLatch(1);
        relay.restartAction = restarted::countDown;
        try { RelayAdmin.ask(at, key("CCCC-CCCC-CCCC-CCCC"), RelayAdmin.RESTART, 5000); fail("a wrong code restarted it"); }
        catch (RelayAdmin.Refused e) { assertEquals(RelayAdmin.WRONG, e.reason); }
        assertFalse(restarted.await(800, TimeUnit.MILLISECONDS));
        String answer = RelayAdmin.ask(at, key(CODE), RelayAdmin.RESTART, 5000);
        assertTrue(answer, answer.contains("restarting"));
        assertTrue(restarted.await(5, TimeUnit.SECONDS));
    }

    @Test public void aRelayWithoutACodeSaysRemoteControlIsOff() throws IOException {
        PupRelay plain = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet().start();
        try {
            RelayAdmin.ask(new InetSocketAddress(InetAddress.getLoopbackAddress(), plain.port()), key(CODE), RelayAdmin.STATUS, 5000);
            fail("answered with remote control off");
        } catch (RelayAdmin.Refused e) {
            assertEquals(RelayAdmin.OFF, e.reason);
        } finally { plain.close(); }
    }

    @Test public void theCodeFileIsMadeOnceAndKept() throws IOException {
        File f = new File(tmp.getRoot(), "admin-code.txt");
        String a = PupRelay.adminCodeFile(f);
        assertNotNull(PupRelay.normalizeAdminCode(a));
        assertEquals(a, PupRelay.adminCodeFile(f));
        assertTrue(new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).startsWith(a));
    }

    @Test public void limitsCountAWholeIpv6NetworkAsOneAndTheLogHidesAddresses() throws IOException {
        String a = PupRelay.addrKey(InetAddress.getByName("2001:db8:1:2:aaaa::1"));
        String b = PupRelay.addrKey(InetAddress.getByName("2001:db8:1:2:bbbb:cccc:dddd:eeee"));
        String c = PupRelay.addrKey(InetAddress.getByName("2001:db8:1:3::1"));
        assertEquals(a, b);
        assertFalse(a.equals(c));
        assertEquals("203.0.113.7", PupRelay.addrKey(InetAddress.getByName("203.0.113.7")));
        assertEquals("203.0.x.x", PupRelay.masked("203.0.113.7"));
        assertEquals("2001:db8:1:…", PupRelay.masked(a));
    }

    @Test public void theLogFileStartsOverPastItsLimit() throws IOException {
        File f = new File(tmp.getRoot(), "relay.log");
        PupRelay.LogFile log = new PupRelay.LogFile(f, 100);
        byte[] line = "0123456789012345678901234567890123456789\n".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 5; i++) log.write(line, 0, line.length);
        log.flush();
        assertTrue(new File(tmp.getRoot(), "relay.log.1").isFile());
        assertTrue(f.length() <= 100 + line.length);
    }

    @Test public void aLogFileThatCantBeOpenedWritesToTheFallback() throws IOException {
        java.io.ByteArrayOutputStream console = new java.io.ByteArrayOutputStream();
        PupRelay.LogFile log = new PupRelay.LogFile(tmp.getRoot() /* a folder: can't be opened as a file */, 100, console);
        byte[] line = "Address already in use\n".getBytes(StandardCharsets.US_ASCII);
        log.write(line, 0, line.length);
        assertEquals("Address already in use\n", console.toString("US-ASCII"));
    }

    /** 2.9.10: the owner's phone names its partners' connections for the relay window; nobody else can. */
    @Test public void theOwnersPhoneNamesWhoIsConnected() throws Exception {
        relay.close();
        File dir = tmp.newFolder("data");
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        relay.adminCode(CODE);
        relay.keepIn(dir);
        relay.start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
        byte[] pair = SyncCrypto.randomBytes(new SecureRandom(), SyncCrypto.KEY_BYTES);
        final CountDownLatch up = new CountDownLatch(1);
        RelayLine kai = new RelayLine("test", () -> java.util.Collections.singletonList(at), 8, new RelayLine.Handler() {
            @Override public void onState(RelayLine l, boolean connected, String problem) { if (connected) up.countDown(); }
            @Override public void onPresence(RelayLine l, String inbox, boolean present) { }
            @Override public void onLetter(RelayLine l, String inbox, byte[] id, int slot, byte[] blob) { }
            @Override public void onPing(RelayLine l) { }
        });
        kai.setInterest(java.util.Collections.singletonList(Mailbox.interest(pair, "phoneKai")), java.util.Collections.<byte[]>emptyList());
        kai.start();
        try {
            assertTrue(up.await(5, TimeUnit.SECONDS));
            long until = System.currentTimeMillis() + 5000;
            while (relay.connections().isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50);
            Thread.sleep(200);
            assertEquals(1, relay.connections().size());
            assertEquals("not named yet", "", relay.connections().get(0).name);
            String inbox = RelayLine.hex(Mailbox.inbox(Mailbox.claim(pair, "phoneKai")), 0, 32);
            String payload = inbox + "\tKai <b>pup</b>\n" + "zz\tnot an inbox\n";
            // Someone without the code can't name anyone.
            try { RelayAdmin.ask(at, key("BBBB-BBBB-BBBB-BBBB"), RelayAdmin.NAMES, payload.getBytes(StandardCharsets.UTF_8), 5000); fail("named without the code"); }
            catch (RelayAdmin.Refused e) { assertEquals(RelayAdmin.WRONG, e.reason); }
            assertEquals(0, relay.namesKnown());
            String status = RelayAdmin.ask(at, key(CODE), RelayAdmin.NAMES, payload.getBytes(StandardCharsets.UTF_8), 5000);
            assertTrue(status, status.contains("\"version\""));
            assertEquals(1, relay.namesKnown());
            assertEquals("Kai bpup/b", relay.connections().get(0).name); // no markup gets into the window
            assertEquals(1, relay.phoneLines());
            // Kept in the data folder: a restarted relay still knows the name.
            String saved = new String(Files.readAllBytes(new File(dir, "names.txt").toPath()), StandardCharsets.UTF_8);
            assertEquals(inbox + "\tKai bpup/b\n", saved);
            assertEquals(1, PupRelay.parseNames(saved).size());
        } finally { kai.close(); }
        relay.close();
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        relay.keepIn(dir);
        relay.start();
        assertEquals(1, relay.namesKnown());
    }
}
