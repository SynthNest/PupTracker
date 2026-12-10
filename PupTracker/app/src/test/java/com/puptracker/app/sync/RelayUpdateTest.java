package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.puptracker.relay.PupRelay;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Relay updates from GitHub (2.13, relay 2.9.0): only signed, matching updates from the owner's releases. */
public class RelayUpdateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String BASE = PupRelay.RELEASES + "latest/download/";
    private static final String DL = PupRelay.RELEASES + "download/v2.13.1/";
    private ServerSocket server;

    @After public void stop() throws IOException {
        System.clearProperty("puprelay.updateBase");
        if (server != null) server.close();
    }

    private static String manifest(String jar, long size, String sha) {
        return "pup-relay-update 1\nversion=2.9.1\njar=" + jar + "\nsize=" + size + "\nsha256=" + sha
                + "\nzip=" + jar.substring(0, jar.lastIndexOf('/') + 1) + "PupRelay-2.9.1-windows.zip\nminLauncher=1\napp=55\nnotes=Faster lines\n";
    }

    private static byte[] sign(KeyPair k, byte[] m) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(k.getPrivate());
        s.update(m);
        return (Base64.getEncoder().encodeToString(s.sign()) + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static String pub(KeyPair k) { return Base64.getEncoder().encodeToString(k.getPublic().getEncoded()); }

    private static String sha(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    @Test public void theBuiltInUpdateKeyIsARealEd25519Key() throws Exception {
        assertNotNull(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(PupRelay.UPDATE_KEY))));
        assertTrue(PupRelay.updateBase().startsWith("https://github.com/"));
    }

    @Test public void aSignedUpdateIsReadAndAnyChangeOrOtherKeyIsRefused() throws Exception {
        KeyPair owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] m = manifest(DL + "PupRelay-2.9.1.jar", 1234, sha(new byte[]{1})).getBytes(StandardCharsets.UTF_8);
        PupRelay.Update u = PupRelay.Update.parse(m, sign(owner, m), pub(owner), BASE);
        assertNotNull(u);
        assertEquals("2.9.1", u.version);
        assertEquals(1234, u.size);
        assertEquals(55, u.app);
        assertEquals(1, u.minLauncher);
        assertEquals("Faster lines", u.notes);

        assertNull("signed by someone else", PupRelay.Update.parse(m, sign(other, m), pub(owner), BASE));
        byte[] changed = m.clone();
        changed[30] ^= 1;
        assertNull("changed after signing", PupRelay.Update.parse(changed, sign(owner, m), pub(owner), BASE));
        assertNull("no signature", PupRelay.Update.parse(m, "".getBytes(StandardCharsets.US_ASCII), pub(owner), BASE));
        assertNull("garbage signature", PupRelay.Update.parse(m, "!!!".getBytes(StandardCharsets.US_ASCII), pub(owner), BASE));
    }

    @Test public void evenASignedUpdateMustComeFromTheReleasesAndLookRight() throws Exception {
        KeyPair owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String s = sha(new byte[]{1});
        String[] bad = {
                manifest("https://example.com/PupRelay-2.9.1.jar", 10, s),
                manifest("http://github.com/SynthNest/PupTracker/releases/download/v2.13.1/PupRelay-2.9.1.jar", 10, s),
                manifest("https://github.com/Someone/PupTracker/releases/download/v2.13.1/PupRelay-2.9.1.jar", 10, s),
                manifest(DL + "sub/PupRelay-2.9.1.jar", 10, s),
                manifest(DL + "PupRelay-2.9.1.exe", 10, s),
                manifest(DL + "PupRelay-2.9.1.jar", 0, s),
                manifest(DL + "PupRelay-2.9.1.jar", PupRelay.MAX_RELAY_JAR + 1, s),
                manifest(DL + "PupRelay-2.9.1.jar", 10, "abc"),
                manifest(DL + "PupRelay-2.9.1.jar", 10, s).replace("version=2.9.1", "version=2.9.1;rm"),
                manifest(DL + "PupRelay-2.9.1.jar", 10, s).replace("pup-relay-update 1", "pup-relay-update 2"),
        };
        for (String b : bad) {
            byte[] m = b.getBytes(StandardCharsets.UTF_8);
            assertNull(b, PupRelay.Update.parse(m, sign(owner, m), pub(owner), BASE));
        }
    }

    @Test public void versionsCompareByNumber() {
        assertEquals(1, PupRelay.compareVersions("2.10.0", "2.9.3"));
        assertEquals(-1, PupRelay.compareVersions("2.9.0", "2.9.1"));
        assertEquals(0, PupRelay.compareVersions("2.9", "2.9.0"));
        assertTrue(PupRelay.compareVersions(PupRelay.VERSION, "2.8.0") > 0);
    }

    /** A tiny web server on this computer handing out one file. */
    private int serve(byte[] body) throws IOException {
        server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    StringBuilder req = new StringBuilder();
                    while (!req.toString().endsWith("\r\n\r\n")) { int c = in.read(); if (c < 0) break; req.append((char) c); }
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                } catch (IOException ignored) { }
            }
        });
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    @Test public void aDownloadIsKeptOnlyWhenItMatches() throws Exception {
        byte[] jar = "the new relay".getBytes(StandardCharsets.UTF_8);
        int port = serve(jar);
        String base = "http://127.0.0.1:" + port + "/";
        System.setProperty("puprelay.updateBase", base);
        assertEquals(base, PupRelay.updateBase());
        KeyPair owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

        byte[] good = manifest(base + "PupRelay-2.9.1.jar", jar.length, sha(jar)).getBytes(StandardCharsets.UTF_8);
        PupRelay.Update u = PupRelay.Update.parse(good, sign(owner, good), pub(owner), base);
        assertNotNull(u);
        File dest = new File(tmp.getRoot(), "PupRelay-2.9.1.jar");
        PupRelay.downloadRelease(u, dest);
        assertTrue(u.matches(dest));
        assertEquals("the new relay", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));

        byte[] other = manifest(base + "PupRelay-2.9.1.jar", jar.length, sha("something else".getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);
        PupRelay.Update v = PupRelay.Update.parse(other, sign(owner, other), pub(owner), base);
        File dest2 = new File(tmp.getRoot(), "other.jar");
        try {
            PupRelay.downloadRelease(v, dest2);
            fail("a download that doesn't match must not be kept");
        } catch (IOException expected) { /* refused */ }
        assertFalse(dest2.exists());
        assertFalse(new File(dest2.getPath() + ".part").exists());
    }

    @Test public void aRelayHearsWhichAppVersionPhonesHave() throws Exception {
        PupRelay relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).quiet();
        List<Long> heard = new CopyOnWriteArrayList<>();
        relay.onNewerApp = heard::add;
        relay.start();
        try {
            for (String v : new String[]{"54", "55", "54", "nonsense", "55"}) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port()), 3000);
                    s.setSoTimeout(5000);
                    s.getOutputStream().write(("GET /pup-update/latest.json HTTP/1.0\r\nHost: relay\r\nX-Pup-App: " + v + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    InputStream in = s.getInputStream();
                    while (in.read() >= 0) { /* the answer (404: no updates folder) */ }
                }
            }
            assertEquals("older ones and nonsense aren't passed on; the newest is, again too", List.of(54L, 55L, 55L), heard);
            assertEquals(55, relay.newestAppSeen());
        } finally {
            relay.close();
        }
    }
}
