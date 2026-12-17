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

    @Before public void startRelay() throws IOException { No443.on(); startRelay(0, null); }

    private void startRelay(int p, File dir) throws IOException {
        relay = new PupRelay(new InetSocketAddress(InetAddress.getLoopbackAddress(), p)).quiet();
        if (dir != null) relay.keepIn(dir);
        relay.start();
        port = relay.port();
    }

    @After public void stop() {
        for (RelayLine l : open) l.close();
        relay.close();
        No443.off();
    }

    /** What a line heard. */
    private static final class Heard implements RelayLine.Handler {
        final LinkedBlockingQueue<Boolean> states = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> presence = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Object[]> letters = new LinkedBlockingQueue<>();
        @Override public void onState(RelayLine line, boolean connected, String problem) { states.add(connected); }
        @Override public void onPresence(RelayLine line, String inbox, boolean present) { presence.add(inbox + (present ? "+" : "-")); }
        @Override public void onLetter(RelayLine line, String inbox, byte[] id, int slot, byte[] blob) { letters.add(new Object[]{inbox, id, slot, blob}); }
        final java.util.concurrent.atomic.AtomicInteger pings = new java.util.concurrent.atomic.AtomicInteger();
        @Override public void onPing(RelayLine line) { pings.incrementAndGet(); }
    }

    private byte[] claimOf(String id) throws GeneralSecurityException { return Mailbox.claim(key, id); }
    private byte[] inboxOf(String id) throws GeneralSecurityException { return Mailbox.inbox(claimOf(id)); }
    private byte[] passB() throws GeneralSecurityException { return Mailbox.postPass(key, idB); }

    /** Phone B has been connected once (so the relay knows its inbox and who may post to it), and is gone now. */
    private void registerB() throws Exception {
        Heard h = new Heard();
        RelayLine b = line(idB, idA, h);
        waitFor(() -> relay.knownInboxes() >= 1);
        b.close();
        open.remove(b);
    }

    private String hexInbox(String id) throws GeneralSecurityException { return RelayLine.hex(inboxOf(id), 0, 32); }

    /** A phone's line: its own inbox, watching the partner's. Waits until it's connected. */
    private RelayLine line(String me, String partner, Heard h) throws Exception {
        RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)), 8, h);
        l.setInterest(Collections.singletonList(Mailbox.interest(key, me)), Collections.singletonList(inboxOf(partner)));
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

    /** A recording of n bytes that looks like one (an MP4 box), the rest random so it doesn't compress. */
    private byte[] recording(int n) {
        byte[] b = SyncCrypto.randomBytes(random, n);
        b[0] = 0; b[1] = 0; b[2] = 0; b[3] = 24; b[4] = 'f'; b[5] = 't'; b[6] = 'y'; b[7] = 'p';
        return b;
    }

    @Test public void proofFileLettersCarryTheExactBytesAndNothingElse() throws Exception {
        for (int n : new int[]{12, 13, 14, 1000, 1001, 1002}) {
            byte[] data = recording(n);
            Object[] f = Mailbox.readFileLetter(Mailbox.fileLetter("au-Abcdefgh123", data));
            assertNotNull(f);
            assertEquals("au-Abcdefgh123", f[0]);
            assertArrayEquals(data, (byte[]) f[1]);
        }
        String text = Mailbox.fileLetter("au-Abcdefgh123", recording(300));
        assertNull("not a file letter", Mailbox.readFileLetter("{\"format\":1}"));
        assertNull("damaged base64", Mailbox.readFileLetter(text.substring(0, text.length() - 1)));
        assertNull("bad character", Mailbox.readFileLetter(text.substring(0, text.length() - 4) + "ab!d"));
        assertNull("padding inside", Mailbox.readFileLetter(text.substring(0, text.length() - 8) + "ab==abcd"));
        assertNull("a bad id", Mailbox.readFileLetter(text.replace("au-Abcdefgh123", "au-x/../evil")));
        // A photo id with recording bytes (or the other way round) isn't taken.
        assertNull(Mailbox.readFileLetter(text.replace("au-Abcdefgh123", "ph-Abcdefgh123")));
        try { Mailbox.fileLetter("ph-Abcdefgh123", recording(50)); fail("not a JPEG"); } catch (IllegalArgumentException expected) { }
        // A real photo goes through too.
        byte[] jpeg = SyncCrypto.randomBytes(random, 5000); jpeg[0] = (byte) 0xFF; jpeg[1] = (byte) 0xD8;
        assertArrayEquals(jpeg, (byte[]) Mailbox.readFileLetter(Mailbox.fileLetter("ph-Abcdefgh123", jpeg))[1]);
        // Chat pictures (2.25.0): GIF, PNG and WebP keep their own kind under "im-"; anything else isn't taken.
        byte[] gif = SyncCrypto.randomBytes(random, 3000); System.arraycopy("GIF89a".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, gif, 0, 6);
        byte[] png = SyncCrypto.randomBytes(random, 3000); png[0] = (byte) 0x89; png[1] = 'P'; png[2] = 'N'; png[3] = 'G';
        byte[] webp = SyncCrypto.randomBytes(random, 3000); System.arraycopy("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, webp, 0, 4); System.arraycopy("WEBP".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, webp, 8, 4);
        assertEquals("image/gif", ProofFiles.mime("im-Abcdefgh123", gif));
        assertEquals("image/png", ProofFiles.mime("im-Abcdefgh123", png));
        assertEquals("image/webp", ProofFiles.mime("im-Abcdefgh123", webp));
        assertEquals("image/jpeg", ProofFiles.mime("im-Abcdefgh123", jpeg));
        for (byte[] b : new byte[][]{gif, png, webp, jpeg}) assertArrayEquals(b, (byte[]) Mailbox.readFileLetter(Mailbox.fileLetter("im-Abcdefgh123", b))[1]);
        assertFalse("a recording isn't a picture", ProofFiles.looksRight("im-Abcdefgh123", recording(3000)));
        assertFalse("a GIF isn't a JPEG photo", ProofFiles.looksRight("ph-Abcdefgh123", gif));
        byte[] huge = new byte[ProofFiles.MAX_IMAGE_BYTES + 1]; System.arraycopy(gif, 0, huge, 0, 12);
        assertFalse("too big", ProofFiles.looksRight("im-Abcdefgh123", huge));
    }

    @Test public void aBigRecordingWaitsAtTheRelayForAnOfflinePhone() throws Exception {
        registerB();
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        byte[] data = recording(ProofFiles.MAX_AUDIO_BYTES); // the largest a recording may be: still fits in one letter
        byte[] blob = letter(Mailbox.SLOT_FILE_FIRST, Mailbox.FILE, 9, Mailbox.fileLetter("au-Abcdefgh123", data));
        assertTrue("fits " + blob.length, blob.length <= PupRelay.MAX_MESSAGE);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_FILE_FIRST, blob, 20000));
        RelayLine b = line(idB, idA, hb);
        Object[] got = hb.letters.poll(20, TimeUnit.SECONDS);
        assertNotNull(got);
        Mailbox.Letter l = Mailbox.open(key, inboxOf(idB), (Integer) got[2], (byte[]) got[3]);
        assertEquals(Mailbox.FILE, l.kind);
        assertArrayEquals(data, (byte[]) Mailbox.readFileLetter(l.payload)[1]);
        b.ack((byte[]) got[1]);
        waitFor(() -> relay.keptMessages() == 0);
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

        int st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "{\"hello\":1}"), 5000);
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
        registerB();
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "old"), 5000));
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 2, "new"), 5000));
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_REPLY, letter(Mailbox.SLOT_REPLY, Mailbox.REPLY, 3, "reply"), 5000));
        // A "now" letter for a phone that isn't there is dropped.
        assertEquals(0, a.post(inboxOf(idB), passB(), false, Mailbox.SLOT_NOW, letter(Mailbox.SLOT_NOW, Mailbox.MEET, 4, ""), 5000));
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
        registerB();
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "x"), 5000);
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
        registerB();
        Heard ha = new Heard(), hs = new Heard();
        RelayLine a = line(idA, idB, ha);
        a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "secret"), 5000);
        // Knowing the inbox (say from watching it) isn't enough: claiming takes what only the pair can make.
        RelayLine s = new RelayLine("x", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)), 8, hs);
        open.add(s);
        s.setInterest(Collections.singletonList(SyncProtocol.concat(inboxOf(idB), new byte[32])), Collections.<byte[]>emptyList());
        s.start();
        assertEquals(Boolean.TRUE, hs.states.poll(5, TimeUnit.SECONDS));
        assertNull(hs.letters.poll(500, TimeUnit.MILLISECONDS));
        assertEquals(1, relay.keptMessages());
    }

    @Test public void keptLettersSurviveARelayRestart() throws Exception {
        relay.close();
        File dir = tmp.newFolder("mailbox");
        startRelay(0, dir);
        registerB();
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "kept"), 5000));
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
        try { l.post(new byte[32], new byte[32], true, 1, new byte[10], 1000); fail(); } catch (IOException expected) { }
    }

    @Test public void lettersNeedThePairsPostPass() throws Exception {
        registerB();
        Heard ha = new Heard();
        RelayLine a = line(idA, idB, ha);
        // A wrong pass: refused, nothing kept, and the line is closed (it comes back by itself).
        assertEquals(0, a.post(inboxOf(idB), new byte[32], true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "junk"), 5000));
        assertEquals(0, relay.keptMessages());
        assertEquals(Boolean.FALSE, ha.states.poll(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, ha.states.poll(10, TimeUnit.SECONDS));
        // An inbox nobody ever claimed takes nothing either.
        assertEquals(0, a.post(inboxOf("nobody_9"), Mailbox.postPass(key, "nobody_9"), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 2, "x"), 5000));
        assertEquals(Boolean.FALSE, ha.states.poll(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, ha.states.poll(10, TimeUnit.SECONDS));
        // The right pass works.
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 3, "ok"), 5000));
    }

    @Test public void knownInboxesSurviveARelayRestart() throws Exception {
        relay.close();
        File dir = tmp.newFolder("mailbox2");
        startRelay(0, dir);
        registerB();
        int was = port;
        relay.close();
        startRelay(was, dir);
        assertEquals(1, relay.knownInboxes());
        RelayLine a = line(idA, idB, new Heard());
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "after restart"), 5000));
    }

    @Test public void aConnectionThatNeverSaysWhoseItIsIsClosed() throws Exception {
        relay.claimWithinMs = 500;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(SyncProtocol.concat(RelayLine.MAGIC, new byte[]{8}));
            InputStream in = s.getInputStream();
            byte[] hello = new byte[6];
            int got = 0;
            while (got < 6) { int n = in.read(hello, got, 6 - got); assertTrue(n > 0); got += n; }
            assertEquals('H', hello[0]);
            long t = System.currentTimeMillis();
            assertEquals(-1, in.read()); // closed by the relay
            assertTrue(System.currentTimeMillis() - t < 4000);
        }
    }

    @Test public void aStrangerCantMakeTheRelayReadABigLetter() throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(5000);
            java.io.DataOutputStream o = new java.io.DataOutputStream(s.getOutputStream());
            o.write(SyncProtocol.concat(RelayLine.MAGIC, new byte[]{8}));
            o.write('S'); o.writeInt(64); o.write(new byte[64]);            // claims some made-up inbox
            o.write('M'); o.writeInt(8 << 20); o.write(new byte[66]);       // "8 MB coming", with a wrong pass
            o.flush();
            InputStream in = s.getInputStream();
            byte[] k = new byte[12];                                       // H, then K
            int got = 0;
            while (got < 12) { int n = in.read(k, got, 12 - got); if (n < 0) break; got += n; }
            assertEquals(12, got);
            k = java.util.Arrays.copyOfRange(k, 6, 12);
            assertEquals('K', k[0]);
            assertEquals(0, k[5]);
            assertEquals(-1, in.read()); // and closed before reading the rest
        }
    }

    @Test public void theWebPageDoesntSayWhatItIs() throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String page = new String(readAll(s.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(page.contains("Relay is running"));
            assertFalse(page.toLowerCase(java.util.Locale.ROOT).contains("pup"));
        }
    }

    @Test public void theLinkPageHandsTheLinkToTheAppAndSaysNothingElse() throws Exception {
        String page;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write("GET /open HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            page = new String(readAll(s.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertFalse(page.toLowerCase(java.util.Locale.ROOT).contains("pup"));
        assertTrue(page.contains("<script>" + PupRelay.OPEN_SCRIPT + "</script>"));
        // The only script allowed is exactly that one.
        String hash = "sha256-" + java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                .digest(PupRelay.OPEN_SCRIPT.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(page.contains("script-src '" + hash + "'"));
        assertTrue(page.contains("default-src 'none'"));
        // Any other path is the plain page, with no script allowed.
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write("GET /opener HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String other = new String(readAll(s.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(other.contains("Relay is running"));
            assertFalse(other.contains("script-src"));
        }
    }

    @Test public void theRelayHandsOutUpdatesButNothingElseFromThatFolder() throws Exception {
        File dir = tmp.newFolder("updates");
        byte[] apk = new byte[200_000];
        random.nextBytes(apk);
        java.nio.file.Files.write(new File(dir, "PupTracker-2.5.12.apk").toPath(), apk);
        java.nio.file.Files.write(new File(dir, "latest.json").toPath(), "{\"versionCode\":35}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.write(new File(dir, "secret.txt").toPath(), "no".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Not set up yet: nothing to hand out.
        assertTrue(get("/pup-update/latest.json").startsWith("HTTP/1.1 404"));
        relay.serveUpdatesFrom(dir);

        String json = get("/pup-update/latest.json");
        assertTrue(json.startsWith("HTTP/1.1 200"));
        assertTrue(json.contains("application/json"));
        assertTrue(json.endsWith("\r\n\r\n{\"versionCode\":35}"));

        byte[] raw;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write("GET /pup-update/PupTracker-2.5.12.apk HTTP/1.0\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            raw = readAll(s.getInputStream());
        }
        String head = new String(raw, 0, 300, java.nio.charset.StandardCharsets.ISO_8859_1);
        int body = head.indexOf("\r\n\r\n") + 4;
        assertTrue(head.contains("Content-Length: " + apk.length));
        assertArrayEquals(apk, java.util.Arrays.copyOfRange(raw, body, raw.length));

        // Only the update files: no other names, no climbing out of the folder.
        for (String p : new String[]{"/pup-update/secret.txt", "/pup-update/../updates/latest.json", "/pup-update/PupTracker-2.5.11.apk",
                "/pup-update/PupTracker-1/../../secret.apk", "/pup-update/", "/pup-update/LATEST.json"})
            assertTrue(p, get(p).startsWith("HTTP/1.1 404"));
    }

    private String get(String path) throws IOException {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return new String(readAll(s.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private interface Cond { boolean ok() throws Exception; }

    private static void waitFor(Cond c) throws Exception {
        long until = System.currentTimeMillis() + 5000;
        while (!c.ok()) {
            if (System.currentTimeMillis() > until) fail("timed out");
            Thread.sleep(50);
        }
    }

    /** Between a line and the relay: passes everything on until told to swallow it (a network that forgot the line). */
    private static final class Middle implements AutoCloseable {
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        volatile boolean swallow;
        final LinkedBlockingQueue<Integer> pings = new LinkedBlockingQueue<>(); // the ping minutes each line asked for
        final List<java.net.Socket> socks = java.util.Collections.synchronizedList(new ArrayList<>());
        Middle(int relayPort) throws IOException {
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        java.net.Socket in = ss.accept(), out = new java.net.Socket(InetAddress.getLoopbackAddress(), relayPort);
                        in.setTcpNoDelay(true); out.setTcpNoDelay(true); // pass small frames on at once, like the line does
                        socks.add(in); socks.add(out);
                        pump(in, out, true); pump(out, in, false);
                    } catch (IOException e) { return; }
                }
            });
            t.setDaemon(true);
            t.start();
        }
        private void pump(java.net.Socket from, java.net.Socket to, boolean hello) {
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
        @Override public void close() throws IOException { ss.close(); for (java.net.Socket s : socks) s.close(); }
    }

    @Test public void aLineDroppedInSilenceAsksForPingsMoreOften() throws Exception {
        try (Middle mid = new Middle(port)) {
            Heard h = new Heard();
            RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), mid.ss.getLocalPort())), 8, h);
            l.kickWaitMs = 1500;
            l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.singletonList(inboxOf(idB)));
            open.add(l);
            l.start();
            assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(8), mid.pings.poll(5, TimeUnit.SECONDS));

            // An ordinary check on a healthy line changes nothing.
            // (The answer can come within the same millisecond: it still counts.)
            l.kick(true);
            Thread.sleep(2000);
            assertTrue(l.isConnected());
            assertEquals(8, l.pingMinutes());

            // The network forgets the connection: nothing gets through any more, and nobody hears it close.
            mid.swallow = true;
            l.kick(true);
            assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
            assertEquals(4, l.pingMinutes());
            mid.swallow = false;
            assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
            assertEquals("the new connection asks for pings twice as often", Integer.valueOf(4), mid.pings.poll(5, TimeUnit.SECONDS));

            mid.swallow = true;
            l.kick(true);
            assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
            mid.swallow = false;
            assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(2), mid.pings.poll(5, TimeUnit.SECONDS));
            assertEquals("never more often than every 2 minutes", 2, Math.max(RelayLine.MIN_PING_MINUTES, l.pingMinutes()));

            // A check because the phone moved networks isn't a silent drop; and a new network starts over.
            l.resetPing();
            assertEquals(8, l.pingMinutes());
            mid.swallow = true;
            l.kick(false);
            assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
            assertEquals(8, l.pingMinutes());
            mid.swallow = false;
            assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(8), mid.pings.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test public void aLineThatKeepsHearingPingsAsksForThemLessOften() throws Exception {
        relay.pingMinuteMs = 60; // a "minute" of pings is 60 ms here
        relay.pingCheckMs = 20;
        try (Middle mid = new Middle(port)) {
            Heard h = new Heard();
            RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), mid.ss.getLocalPort())), 8, h);
            l.kickWaitMs = 1500;
            l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.singletonList(inboxOf(idB)));
            open.add(l);
            l.start();
            assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(8), mid.pings.poll(5, TimeUnit.SECONDS));
            // Three pings heard at each step: the next longer one, up to 25 minutes, and no further.
            assertEquals(Integer.valueOf(12), mid.pings.poll(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(18), mid.pings.poll(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(25), mid.pings.poll(10, TimeUnit.SECONDS));
            assertNull(mid.pings.poll(6, TimeUnit.SECONDS));
            assertEquals(25, l.pingMinutes());
            assertTrue(l.isConnected());
            assertTrue("asking for longer pings isn't a drop", !h.states.contains(Boolean.FALSE));
            h.states.clear(); // each reconnection said "connected" again

            // 25 minutes turns out too long on this network: half as long, and never more than the step below 25.
            mid.swallow = true;
            l.kick(true);
            assertEquals(Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
            mid.swallow = false;
            assertEquals(Boolean.TRUE, h.states.poll(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(12), mid.pings.poll(5, TimeUnit.SECONDS));
            assertEquals(18, l.pingCeiling());
            assertEquals(Integer.valueOf(18), mid.pings.poll(10, TimeUnit.SECONDS));
            assertNull("not 25 again on this network", mid.pings.poll(6, TimeUnit.SECONDS));

            // A new network starts over.
            l.resetPing();
            assertEquals(8, l.pingMinutes());
            assertEquals(RelayLine.MAX_PING_MINUTES, l.pingCeiling());
        }
    }

    @Test public void aLetterNobodyAnswersStartsTheLineOverAndCanGoAgain() throws Exception {
        registerB();
        try (Middle mid = new Middle(port)) {
            Heard h = new Heard();
            RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), mid.ss.getLocalPort())), 8, h);
            l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.singletonList(inboxOf(idB)));
            open.add(l);
            l.start();
            assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
            // A router forgot the connection; the phone still thinks it's open (2.5.15: seen with the owner's relay).
            mid.swallow = true;
            byte[] blob = letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "hi");
            try { l.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, blob, 1500); fail("no answer"); }
            catch (IOException expected) { }
            assertEquals("the dead connection is given up at once", Boolean.FALSE, h.states.poll(5, TimeUnit.SECONDS));
            mid.swallow = false;
            assertTrue(l.awaitConnected(10_000));
            assertEquals(RelayLine.KEPT, l.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, blob, 5000));
        }
    }

    @Test public void movingNetworksConnectsAgainQuietly() throws Exception {
        try (Middle mid = new Middle(port)) {
            Heard h = new Heard();
            RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), mid.ss.getLocalPort())), 8, h);
            l.setInterest(Collections.singletonList(Mailbox.interest(key, idA)), Collections.singletonList(inboxOf(idB)));
            open.add(l);
            l.start();
            assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(8), mid.pings.poll(5, TimeUnit.SECONDS));
            l.reconnect();
            assertEquals("a new connection", Integer.valueOf(8), mid.pings.poll(5, TimeUnit.SECONDS));
            assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
            assertFalse("nobody is told it was down", h.states.contains(Boolean.FALSE));
            waitFor(l::isConnected);
        }
    }

    @Test public void eachRelayPingIsReported() throws Exception {
        relay.pingMinuteMs = 100;
        relay.pingCheckMs = 20;
        Heard h = new Heard();
        RelayLine l = line(idA, idB, h);
        l.growAfter = 0;
        waitFor(() -> h.pings.get() >= 3);
        assertTrue(l.isConnected());
    }

    @Test public void lettersOnTheLineStandInForPings() throws Exception {
        relay.pingMinuteMs = 100; // pings every 800 ms here
        relay.pingCheckMs = 20;
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        RelayLine b = line(idB, idA, hb);
        a.growAfter = 0;
        b.growAfter = 0;
        assertEquals(hexInbox(idA) + "+", hb.presence.poll(5, TimeUnit.SECONDS));
        hb.pings.set(0);
        ha.pings.set(0);
        // A letter every 200 ms for 3 s: B's phone (and A's, which gets the relay's answers) needs no ping meanwhile (2.9.4).
        long until = System.currentTimeMillis() + 3000;
        for (int i = 2; System.currentTimeMillis() < until; i++) {
            a.post(inboxOf(idB), passB(), false, Mailbox.SLOT_NOW, letter(Mailbox.SLOT_NOW, Mailbox.TEST, i, ""), 5000);
            Thread.sleep(200);
        }
        assertEquals(0, hb.pings.get());
        assertEquals(0, ha.pings.get());
        // Quiet again: the pings come back.
        waitFor(() -> hb.pings.get() >= 1);
        assertTrue(b.isConnected());
    }

    @Test public void aLetterThatWasntTakenComesAgainWhenAskedFor() throws Exception {
        registerB();
        Heard ha = new Heard(), hb = new Heard();
        RelayLine a = line(idA, idB, ha);
        assertEquals(RelayLine.KEPT, a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "hi"), 5000));
        RelayLine b = line(idB, idA, hb);
        Object[] first = hb.letters.poll(5, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNull(hb.letters.poll(300, TimeUnit.MILLISECONDS));
        // Not acknowledged (the app couldn't take it just then): asking again brings it again, on the same line.
        b.redeliver();
        Object[] again = hb.letters.poll(5, TimeUnit.SECONDS);
        assertNotNull(again);
        assertArrayEquals((byte[]) first[1], (byte[]) again[1]);
        assertTrue(b.isConnected());
        assertTrue("still connected as the inbox's owner", a.isPresent(hexInbox(idB)));
        b.ack((byte[]) again[1]);
        waitFor(() -> relay.keptMessages() == 0);
        b.redeliver();
        assertNull("taken letters don't come again", hb.letters.poll(500, TimeUnit.MILLISECONDS));
    }

    /**
     * Mobile data (2.9.8): a carrier drops a phone's connection without a word, the phone connects again, and the relay
     * still holds the old one until its read times out. Those left-over lines used to count against the limit per
     * address, so after a few the phone was turned away as "full". Now a line whose phone took its inboxes to a newer
     * line doesn't count, and goes when that phone connects again.
     */
    @Test public void linesLeftOverByASilentlyDroppedConnectionDontLockThePhoneOut() throws Exception {
        relay.maxLinesPerAddress = 3;
        byte[] claim = Mailbox.interest(key, idB);
        List<Socket> zombies = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            // A phone's line that the network forgot: it said hello and claimed B's inbox, then went silent (never closed).
            Socket z = new Socket(InetAddress.getLoopbackAddress(), port);
            zombies.add(z);
            java.io.DataOutputStream o = new java.io.DataOutputStream(z.getOutputStream());
            o.write(RelayLine.MAGIC); o.write(8);
            InputStream in = z.getInputStream();
            assertEquals('H', in.read());
            o.write('S'); o.writeInt(claim.length); o.write(claim); o.flush();
            final int n = i + 1;
            waitFor(() -> relay.knownInboxes() >= 1);
            Thread.sleep(150);
            // Never more than the newest one plus the old one it's replacing.
            assertTrue("lines open: " + relay.lines() + " after " + n, relay.lines() <= 2);
        }
        // B's phone connects for real now: let in, gets a letter for it.
        Heard h = new Heard();
        RelayLine b = line(idB, idA, h);
        RelayLine a = line(idA, idB, new Heard());
        int st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "hi"), 5000);
        assertTrue((st & RelayLine.NOW) != 0);
        assertNotNull(h.letters.poll(5, TimeUnit.SECONDS));
        // Different phones from one address are still limited as before.
        relay.maxLinesPerAddress = 2;
        Heard h3 = new Heard();
        RelayLine c = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), port)), 8, h3);
        c.setInterest(Collections.singletonList(Mailbox.interest(key, "phoneC_3")), Collections.<byte[]>emptyList());
        open.add(c);
        c.start();
        assertNull("a third phone from the same address is still turned away", h3.states.poll(3, TimeUnit.SECONDS));
        for (Socket z : zombies) z.close();
    }

    /** 2.20.4: a retry after a letter got no answer waits for a new connection, not the dead one that still looks open. */
    @Test public void awaitNewConnectionWaitsForAnotherConnection() throws Exception {
        Heard h = new Heard();
        RelayLine l = line(idA, idB, h);
        long first = l.connection();
        assertTrue(first >= 0);
        assertTrue(l.awaitConnected(100)); // what the retry used to wait for: true at once
        assertFalse("the same connection isn't a new one", l.awaitNewConnection(first, 600));
        int p = port;
        relay.close();
        startRelay(p, null);
        assertTrue(l.awaitNewConnection(first, 20_000));
        assertTrue(l.connection() > first);
    }

    /**
     * A connection a mobile network can drop without a word: cut() makes every connection made so far stop passing
     * anything on, both ways, without closing it. New connections pass normally.
     */
    private static final class Cuttable implements AutoCloseable {
        final ServerSocket ss;
        final List<boolean[]> pairs = Collections.synchronizedList(new ArrayList<>());
        final List<Socket> socks = Collections.synchronizedList(new ArrayList<>());
        Cuttable(int target) throws IOException {
            ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        Socket c = ss.accept(), r = new Socket(InetAddress.getLoopbackAddress(), target);
                        socks.add(c); socks.add(r);
                        boolean[] dead = {false};
                        pairs.add(dead);
                        pump(c, r, dead); pump(r, c, dead);
                    } catch (IOException e) { return; }
                }
            });
            t.setDaemon(true);
            t.start();
        }
        private static void pump(Socket from, Socket to, boolean[] dead) {
            Thread t = new Thread(() -> {
                byte[] b = new byte[8192];
                try {
                    InputStream in = from.getInputStream();
                    int n;
                    while ((n = in.read(b)) >= 0) { if (!dead[0]) { to.getOutputStream().write(b, 0, n); to.getOutputStream().flush(); } }
                    if (!dead[0]) to.close();
                } catch (IOException ignored) { }
            });
            t.setDaemon(true);
            t.start();
        }
        int port() { return ss.getLocalPort(); }
        void cut() { synchronized (pairs) { for (boolean[] d : pairs) d[0] = true; } }
        @Override public void close() throws IOException { ss.close(); synchronized (socks) { for (Socket x : socks) x.close(); } }
    }

    private RelayLine lineVia(int via, String me, String partner, Heard h) throws Exception {
        RelayLine l = new RelayLine("test", () -> Collections.singletonList(new InetSocketAddress(InetAddress.getLoopbackAddress(), via)), 8, h);
        l.setInterest(Collections.singletonList(Mailbox.interest(key, me)), Collections.singletonList(inboxOf(partner)));
        open.add(l);
        l.start();
        assertEquals(Boolean.TRUE, h.states.poll(5, TimeUnit.SECONDS));
        return l;
    }

    /** 2.20.5: before a letter, a quiet line gets a quick ping; a connection the network dropped is found in seconds. */
    @Test public void aQuickPingFindsAConnectionTheNetworkDroppedSilently() throws Exception {
        try (Cuttable net = new Cuttable(port)) {
            Heard hb = new Heard();
            RelayLine b = line(idB, idA, hb);
            RelayLine a = lineVia(net.port(), idA, idB, new Heard());
            assertTrue("a live line answers", a.alive(0, 3000));
            long conn = a.connection();
            net.cut();
            long t0 = System.currentTimeMillis();
            assertFalse("no answer on the dropped connection", a.alive(0, 1500));
            assertTrue(System.currentTimeMillis() - t0 < 3000);
            assertTrue("a new connection comes", a.awaitNewConnection(conn, 15_000));
            int st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "after the drop"), 5000);
            assertTrue((st & RelayLine.NOW) != 0);
            assertNotNull(hb.letters.poll(5, TimeUnit.SECONDS));
        }
    }

    /**
     * Relay 2.9.9: a letter handed to a phone whose connection the network dropped silently. The relay hears nothing
     * back, closes that line, and the sender's phone hears the partner isn't on the relay (letters are then kept).
     */
    @Test public void theRelayClosesALineThatDoesntAnswerAfterALetter() throws Exception {
        relay.answerWithinMs = 800;
        relay.pingCheckMs = 100;
        try (Cuttable net = new Cuttable(port)) {
            Heard hb = new Heard(), ha = new Heard();
            RelayLine b = lineVia(net.port(), idB, idA, hb);
            RelayLine a = line(idA, idB, ha);
            String inboxB = hexInbox(idB);
            assertEquals(inboxB + "+", ha.presence.poll(5, TimeUnit.SECONDS));
            // A live phone says it took the letter, and stays.
            int st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 1, "one"), 5000);
            assertTrue((st & RelayLine.NOW) != 0);
            Object[] got = hb.letters.poll(5, TimeUnit.SECONDS);
            assertNotNull(got);
            b.ack((byte[]) got[1]);
            assertNull("a phone that answers isn't dropped", ha.presence.poll(2000, TimeUnit.MILLISECONDS));
            // The network drops B's connection without a word.
            net.cut();
            st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 2, "two"), 5000);
            assertTrue("the relay still thinks B is there", (st & RelayLine.NOW) != 0);
            assertEquals(inboxB + "-", ha.presence.poll(5, TimeUnit.SECONDS));
            st = a.post(inboxOf(idB), passB(), true, Mailbox.SLOT_SYNC, letter(Mailbox.SLOT_SYNC, Mailbox.SYNC, 3, "three"), 5000);
            assertEquals("kept for B's phone, not handed to a dead connection", RelayLine.KEPT, st);
        }
    }
}
