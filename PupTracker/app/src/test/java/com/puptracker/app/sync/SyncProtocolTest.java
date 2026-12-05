package com.puptracker.app.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class SyncProtocolTest {
    private static final int ITER = 1000; // fast for tests; the app uses SyncCrypto.PBKDF2_ITERATIONS
    private final SecureRandom random = new SecureRandom();

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // ------------------------------------------------------------------ crypto

    @Test public void pbkdf2MatchesRfc7914Vector() throws Exception {
        byte[] k = SyncCrypto.deriveKey("passwd", "salt".getBytes(StandardCharsets.UTF_8), 1);
        assertArrayEquals(hex("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"), k);
    }

    @Test public void pbkdf2MatchesJdkImplementation() throws Exception {
        for (int i = 0; i < 5; i++) {
            String code = SyncCrypto.newPairingCode(random);
            byte[] salt = SyncCrypto.randomBytes(random, 16);
            byte[] ours = SyncCrypto.deriveKey(code, salt, 2000);
            byte[] jdk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(new PBEKeySpec(code.toCharArray(), salt, 2000, 256)).getEncoded();
            assertArrayEquals(jdk, ours);
        }
    }

    @Test public void pairingCodesAreWellFormed() {
        for (int i = 0; i < 200; i++) {
            String c = SyncCrypto.newPairingCode(random);
            assertEquals(12, c.length());
            for (char ch : c.toCharArray()) assertTrue(SyncCrypto.CODE_ALPHABET.indexOf(ch) >= 0);
            assertEquals(c, SyncCrypto.normalizeCode(SyncCrypto.formatCode(c).toLowerCase()));
        }
        assertNull(SyncCrypto.normalizeCode("ABCD-EFGH-JKL"));   // too short
        assertNull(SyncCrypto.normalizeCode("ABCD-EFGH-JKL0"));  // 0 is not in the alphabet
        assertNull(SyncCrypto.normalizeCode(null));
    }

    @Test public void encryptionDetectsTamperingAndWrongContext() throws Exception {
        byte[] key = SyncCrypto.randomBytes(random, 32);
        byte[] aad = "ctx".getBytes(StandardCharsets.UTF_8);
        byte[] blob = SyncCrypto.encrypt(key, "hello".getBytes(StandardCharsets.UTF_8), aad, random);
        assertEquals("hello", new String(SyncCrypto.decrypt(key, blob, aad), StandardCharsets.UTF_8));
        byte[] tampered = blob.clone();
        tampered[tampered.length - 1] ^= 1;
        expectFailure(() -> SyncCrypto.decrypt(key, tampered, aad));
        expectFailure(() -> SyncCrypto.decrypt(key, blob, "other".getBytes(StandardCharsets.UTF_8)));
        expectFailure(() -> SyncCrypto.decrypt(SyncCrypto.randomBytes(random, 32), blob, aad));
        expectFailure(() -> SyncCrypto.decrypt(key, new byte[5], aad));
    }

    @Test public void fingerprintIsStableAndOpaque() {
        byte[] key = SyncCrypto.randomBytes(random, 32);
        assertEquals(SyncCrypto.fingerprint(key), SyncCrypto.fingerprint(key.clone()));
        assertEquals(12, SyncCrypto.fingerprint(key).length());
    }

    // ------------------------------------------------------------------ framing

    @Test public void oversizedFramesAreRejected() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new DataOutputStream(buf).writeInt(SyncProtocol.MAX_FRAME + 1);
        try {
            SyncProtocol.readFrame(new ByteArrayInputStream(buf.toByteArray()));
            fail("expected rejection");
        } catch (SyncProtocol.ProtocolException expected) { }
    }

    // ------------------------------------------------------------------ end to end over loopback sockets

    /** A host that records what happened. */
    private static class TestHost implements SyncProtocol.Host {
        volatile String code;
        volatile byte[] key;
        final AtomicInteger failures = new AtomicInteger();
        final AtomicReference<String> clientInfo = new AtomicReference<>();
        @Override public String pairingCode() { return code; }
        @Override public byte[] sharedKey() { return key; }
        @Override public void onPairingFailure() { failures.incrementAndGet(); }
        @Override public String onPaired(byte[] k, String info) { key = k.clone(); clientInfo.set(info); code = null; return "{\"deviceId\":\"d-host\"}"; }
        @Override public String onSync(String payload) { return "merged:" + payload; }
    }

    private interface Client<T> { T run(Socket s) throws Exception; }

    private <T> T exchange(TestHost host, Client<T> client) throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            AtomicReference<Exception> hostError = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(10_000);
                    SyncProtocol.serve(s.getInputStream(), s.getOutputStream(), host, random, ITER);
                } catch (Exception e) { hostError.set(e); }
            });
            t.start();
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort())) {
                s.setSoTimeout(10_000);
                return client.run(s);
            } finally {
                t.join(10_000);
            }
        }
    }

    @Test public void pairingWithTheRightCodeSharesOneKey() throws Exception {
        TestHost host = new TestHost();
        host.code = SyncCrypto.newPairingCode(random);
        SyncProtocol.PairResult r = exchange(host, s -> SyncProtocol.pair(s.getInputStream(), s.getOutputStream(), host.code, "{\"deviceId\":\"d-client\"}", random, ITER));
        assertNotNull(host.key);
        assertArrayEquals(host.key, r.key);
        assertEquals("{\"deviceId\":\"d-host\"}", r.hostInfoJson);
        assertEquals("{\"deviceId\":\"d-client\"}", host.clientInfo.get());
        assertNull("code is single use", host.code);
    }

    @Test public void pairingWithAWrongCodeFailsAndIsCounted() throws Exception {
        TestHost host = new TestHost();
        host.code = SyncCrypto.newPairingCode(random);
        String wrong = host.code.substring(0, 11) + (host.code.charAt(11) == 'A' ? 'B' : 'A');
        try {
            exchange(host, s -> SyncProtocol.pair(s.getInputStream(), s.getOutputStream(), wrong, "{}", random, ITER));
            fail("pairing should fail");
        } catch (Exception expected) { }
        assertEquals(1, host.failures.get());
        assertNull(host.key);
    }

    @Test public void pairingIsRefusedWhenNotInPairingMode() throws Exception {
        TestHost host = new TestHost();
        try {
            exchange(host, s -> SyncProtocol.pair(s.getInputStream(), s.getOutputStream(), "ABCDEFGHJKLM", "{}", random, ITER));
            fail("pairing should fail");
        } catch (Exception expected) { }
        assertNull(host.key);
    }

    @Test public void syncRoundTripWithSharedKey() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        String reply = exchange(host, s -> SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), host.key, "{\"tasks\":[]}", random));
        assertEquals("merged:{\"tasks\":[]}", reply);
    }

    @Test public void syncWithTheWrongKeyFails() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        byte[] other = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), other, "{}", random));
            fail("sync should fail");
        } catch (Exception expected) { }
    }

    @Test public void clientRejectsNonPupTrackerServers() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) { SyncProtocol.writeFrame(s.getOutputStream(), "HTTP/1.1 200 OK".getBytes(StandardCharsets.US_ASCII)); }
                catch (Exception ignored) { }
            });
            t.start();
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort())) {
                s.setSoTimeout(5000);
                SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), new byte[32], "{}", random);
                fail("should reject");
            } catch (SyncProtocol.ProtocolException expected) {
            } finally { t.join(5000); }
        }
    }

    private interface Failing { void run() throws Exception; }
    private static void expectFailure(Failing f) {
        try { f.run(); fail("expected failure"); } catch (GeneralSecurityException expected) { } catch (Exception other) { fail("unexpected " + other); }
    }
}
