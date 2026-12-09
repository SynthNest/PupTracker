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
        final java.util.Map<String, byte[]> media = new java.util.HashMap<>();
        @Override public byte[] onMedia(String id) { return media.get(id); }
        final AtomicInteger fresh = new AtomicInteger();
        @Override public void onFresh() { fresh.incrementAndGet(); }
        @Override public String onAddresses(String info) { return "mine:" + info; }
        volatile String locationAnswer; // null: this phone refuses (an older phone, or not sharing)
        @Override public String onLocation(String json) { return locationAnswer == null ? null : locationAnswer + json; }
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

    /** A phone paired with several partners: each request is opened with whichever partner's key fits. */
    private static final class MultiHost extends TestHost {
        byte[][] keys;
        final AtomicInteger used = new AtomicInteger(-1);
        volatile String syncedAs;
        @Override public byte[] sharedKey() { return null; }
        @Override public byte[][] sharedKeys() { byte[][] out = new byte[keys.length][]; for (int i = 0; i < keys.length; i++) out[i] = keys[i] == null ? null : keys[i].clone(); return out; }
        @Override public void usePeer(int index) { used.set(index); }
        @Override public String onSync(String payload) { syncedAs = "partner" + used.get(); return "merged:" + payload; }
    }

    @Test public void severalPartnersEachSyncWithTheirOwnKey() throws Exception {
        MultiHost host = new MultiHost();
        byte[] alex = SyncCrypto.randomBytes(random, 32), sam = SyncCrypto.randomBytes(random, 32);
        host.keys = new byte[][]{alex, null, sam};
        assertEquals("merged:{}", exchange(host, s -> SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), sam, "{}", random)));
        assertEquals("partner2", host.syncedAs);
        host.used.set(-1);
        assertEquals("merged:{}", exchange(host, s -> SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), alex, "{}", random)));
        assertEquals("partner0", host.syncedAs);
        // Someone who isn't a partner gets nothing, and no partner is picked.
        host.used.set(-1);
        host.syncedAs = null;
        byte[] stranger = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), stranger, "{}", random));
            fail("sync should fail");
        } catch (Exception expected) { }
        assertEquals(-1, host.used.get());
        assertNull(host.syncedAs);
    }

    private static byte[] fakeJpeg(int n) { byte[] b = new byte[n]; b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[n - 1] = 7; return b; }

    @Test public void mediaIsFetchedByIdWithTheSharedKey() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        byte[] photo = fakeJpeg(200_000);
        host.media.put("ph-abcdefgh1234", photo);
        byte[] got = exchange(host, s -> SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), host.key, "ph-abcdefgh1234", random));
        assertArrayEquals(photo, got);
        assertNull("a file the partner doesn't have comes back empty",
                exchange(host, s -> SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), host.key, "au-abcdefgh1234", random)));
    }

    @Test public void locationIsAskedAndAnsweredWithTheSharedKeyOnly() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        host.locationAnswer = "where:";
        assertEquals("where:{\"ask\":1}", exchange(host, s -> SyncProtocol.location(s.getInputStream(), s.getOutputStream(), host.key, "{\"ask\":1}", random)));
        byte[] other = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> SyncProtocol.location(s.getInputStream(), s.getOutputStream(), other, "{\"ask\":1}", random));
            fail("someone without the pairing key gets no answer");
        } catch (Exception expected) { }
        host.locationAnswer = null;
        try {
            exchange(host, s -> SyncProtocol.location(s.getInputStream(), s.getOutputStream(), host.key, "{\"ask\":1}", random));
            fail("a phone that doesn't answer closes the connection");
        } catch (Exception expected) { }
    }

    @Test public void mediaNeedsTheKeyAndAProperId() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        host.media.put("ph-abcdefgh1234", fakeJpeg(100));
        byte[] other = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), other, "ph-abcdefgh1234", random));
            fail("wrong key should fail");
        } catch (Exception expected) { }
        try {
            exchange(host, s -> SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), host.key, "../secret", random));
            fail("path-like ids are refused");
        } catch (SyncProtocol.ProtocolException expected) { }
    }

    @Test public void proofFilesOnlyKeepWhatTheyClaimToBe() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("proof").toFile();
        ProofFiles pf = new ProofFiles(dir);
        String id = ProofFiles.newId("ph", random);
        assertTrue(ProofFiles.validId(id));
        pf.write(id, fakeJpeg(5000));
        assertTrue(pf.has(id));
        assertEquals(5000, pf.read(id).length);
        try { pf.write("au-abcdefgh1234", fakeJpeg(5000)); fail("a JPEG isn't a recording"); } catch (java.io.IOException expected) { }
        try { pf.file("../../x"); fail("bad id"); } catch (IllegalArgumentException expected) { }
        byte[] m4a = new byte[64]; m4a[4] = 'f'; m4a[5] = 't'; m4a[6] = 'y'; m4a[7] = 'p';
        String au = ProofFiles.newId("au", random);
        pf.write(au, m4a);
        assertEquals(2, pf.list().size());
        java.util.Set<String> keep = new java.util.HashSet<>();
        keep.add(au);
        assertEquals("too new to prune", 0, pf.prune(keep, 60_000, System.currentTimeMillis()));
        assertEquals(1, pf.prune(keep, 60_000, System.currentTimeMillis() + 120_000));
        assertTrue(pf.has(au));
        assertTrue(!pf.has(id));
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

    // ----------------------------------------------------------------- fresh session keys (2.8)

    @Test public void freshKeyThenSyncOnOneConnection() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        String reply = exchange(host, s -> {
            byte[] k = SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), host.key, random);
            assertTrue("a session key, not the pairing key", !java.util.Arrays.equals(k, host.key));
            return SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), k, "{\"tasks\":[]}", random);
        });
        assertEquals("merged:{\"tasks\":[]}", reply);
        assertEquals("the host learns the partner opens fresh keys", 1, host.fresh.get());
    }

    @Test public void afterAFreshKeyThePairingKeyNoLongerWorksOnThatConnection() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> {
                SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), host.key, random);
                return SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), host.key, "{}", random);
            });
            fail("the pairing key must not open requests after a fresh key");
        } catch (Exception expected) { }
    }

    @Test public void freshKeyNeedsThePairingKey() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        try {
            exchange(host, s -> SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), SyncCrypto.randomBytes(random, 32), random));
            fail("a stranger can't open a fresh key");
        } catch (Exception expected) { }
        assertEquals(0, host.fresh.get());
    }

    @Test public void eachConnectionGetsItsOwnSessionKey() throws Exception {
        byte[] key = SyncCrypto.randomBytes(random, 32), nonce = SyncCrypto.randomBytes(random, 16);
        java.security.KeyPair a = RemotePair.newKeyPair(), b = RemotePair.newKeyPair(), c = RemotePair.newKeyPair();
        byte[] pa = a.getPublic().getEncoded(), pb = b.getPublic().getEncoded(), pc = c.getPublic().getEncoded();
        byte[] ab = SyncProtocol.freshSession(key, nonce, pa, pb, RemotePair.agree(a, pb));
        byte[] ba = SyncProtocol.freshSession(key, nonce, pa, pb, RemotePair.agree(b, pa));
        byte[] ac = SyncProtocol.freshSession(key, nonce, pa, pc, RemotePair.agree(a, pc));
        assertArrayEquals("both phones work out the same key", ab, ba);
        assertTrue("a new exchange gives a new key", !java.util.Arrays.equals(ab, ac));
        byte[] other = SyncProtocol.freshSession(SyncCrypto.randomBytes(random, 32), nonce, pa, pb, RemotePair.agree(a, pb));
        assertTrue("the pairing key is mixed in", !java.util.Arrays.equals(ab, other));
    }

    /** A phone from before 2.8 closes on a fresh-key request: the client sees an IOException and can sync the old way. */
    @Test public void anOlderPhoneJustClosesOnAFreshKeyRequest() throws Exception {
        byte[] key = SyncCrypto.randomBytes(random, 32);
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    SyncProtocol.writeFrame(s.getOutputStream(), SyncProtocol.concat(SyncProtocol.MAGIC, SyncCrypto.randomBytes(random, 16)));
                    byte[] req = SyncProtocol.readFrame(s.getInputStream());
                    assertEquals(SyncProtocol.TYPE_FRESH, req[0]); // 2.7 and older: "unknown request", connection closed
                } catch (Exception ignored) { }
            });
            t.start();
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort())) {
                s.setSoTimeout(5000);
                SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), key, random);
                fail("should fail");
            } catch (java.io.IOException expected) {
            } finally { t.join(5000); }
        }
    }

    @Test public void aSessionUsesOneFreshKeyForEverything() throws Exception {
        TestHost host = new TestHost();
        host.key = SyncCrypto.randomBytes(random, 32);
        host.media.put("ph-abcdefgh1234", new byte[]{1, 2, 3});
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            AtomicInteger served = new AtomicInteger(-1);
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) { s.setSoTimeout(10_000); served.set(RemoteLink.serveLoop(s.getInputStream(), s.getOutputStream(), host, random, ITER)); }
                catch (Exception ignored) { }
            });
            t.start();
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort())) {
                s.setSoTimeout(10_000);
                byte[] k = SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), host.key, random);
                assertEquals("merged:{}", SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), k, "{}", random));
                assertEquals("mine:here", SyncProtocol.exchangeAddresses(s.getInputStream(), s.getOutputStream(), k, "here", random));
                assertArrayEquals(new byte[]{1, 2, 3}, SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), k, "ph-abcdefgh1234", random));
                try { // no second fresh key on the same connection
                    SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), k, random);
                    fail("second fresh key");
                } catch (java.io.IOException expected) { }
            } finally { t.join(10_000); }
            assertEquals(3, served.get());
        }
    }

    @Test public void phonesSayTheyOpenFreshKeysAndOlderInfoDoesnt() {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 47391;
        String text = RemoteLink.format(i);
        assertTrue(text.contains("fresh 1\n"));
        assertTrue(RemoteLink.parse(text, true).fresh);
        assertTrue(!RemoteLink.parse(text.replace("fresh 1\n", ""), true).fresh);
    }

    private interface Failing { void run() throws Exception; }
    private static void expectFailure(Failing f) {
        try { f.run(); fail("expected failure"); } catch (GeneralSecurityException expected) { } catch (Exception other) { fail("unexpected " + other); }
    }
}
