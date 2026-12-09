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
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        relay.adminCode(CODE);
        relay.start();
        at = new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port());
    }

    @After public void stop() { relay.close(); }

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
}
