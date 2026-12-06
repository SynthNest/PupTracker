package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.puptracker.app.sync.RemoteLink;
import com.puptracker.app.sync.SyncCrypto;
import com.puptracker.app.sync.SyncProtocol;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.InetAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Internet sync's firewall punch on Android's own network stack: two sockets dial each other at the same moment with
 * no listener anywhere (TCP simultaneous open), agree who asks, and run a real sync over the result.
 */
@RunWith(AndroidJUnit4.class)
public class RemoteLinkDeviceTest {
    private final SecureRandom random = new SecureRandom();

    @Test public void punchedConnectionCarriesASync() throws Exception {
        final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
        final InetAddress a = InetAddress.getByName("127.0.0.1"), b = InetAddress.getByName("127.0.0.2");
        final int port = 46000 + random.nextInt(1000);
        final long deadline = System.currentTimeMillis() + 10_000;
        final AtomicReference<String> merged = new AtomicReference<>();
        final AtomicReference<Throwable> err = new AtomicReference<>();

        Thread other = new Thread(() -> {
            try (Socket s = RemoteLink.punch(b, port, a, port, deadline, new AtomicBoolean())) {
                assertNotNull("the other side never connected", s);
                s.setSoTimeout(5000);
                int role = RemoteLink.negotiate(s.getInputStream(), s.getOutputStream(), key, false, new RemoteLink.ReplayCache(8), random);
                assertEquals(RemoteLink.ROLE_HOST, role);
                RemoteLink.serveLoop(s.getInputStream(), s.getOutputStream(), new SyncProtocol.Host() {
                    @Override public String pairingCode() { return null; }
                    @Override public byte[] sharedKey() { return key.clone(); }
                    @Override public void onPairingFailure() { }
                    @Override public String onPaired(byte[] k, String info) { throw new AssertionError(); }
                    @Override public String onSync(String payload) { merged.set(payload); return "{\"from\":\"far away\"}"; }
                    @Override public byte[] onMedia(String id) { return null; }
                }, random, 1000);
            } catch (Throwable e) { err.set(e); }
        });
        other.start();
        Socket mine = RemoteLink.punch(a, port, b, port, deadline, new AtomicBoolean());
        assertNotNull("simultaneous open didn't connect", mine);
        try {
            mine.setSoTimeout(5000);
            int role = RemoteLink.negotiate(mine.getInputStream(), mine.getOutputStream(), key, true, new RemoteLink.ReplayCache(8), random);
            assertEquals(RemoteLink.ROLE_CLIENT, role);
            String reply = SyncProtocol.sync(mine.getInputStream(), mine.getOutputStream(), key, "{\"hello\":1}", random);
            assertEquals("{\"from\":\"far away\"}", reply);
        } finally {
            mine.close();
        }
        other.join(8000);
        if (err.get() != null) throw new AssertionError(err.get());
        assertEquals("{\"hello\":1}", merged.get());
    }

    @Test public void aPhoneNeverPunchesItself() throws Exception {
        final byte[] key = SyncCrypto.randomBytes(random, SyncCrypto.KEY_BYTES);
        InetAddress a = InetAddress.getByName("127.0.0.1");
        int port = 45000 + random.nextInt(1000);
        // Same address and port on both ends: Linux connects the socket to itself.
        Socket self = RemoteLink.punch(a, port, a, port, System.currentTimeMillis() + 3000, new AtomicBoolean());
        if (self == null) return; // this kernel refused instead, which is just as good
        try {
            self.setSoTimeout(3000);
            RemoteLink.negotiate(self.getInputStream(), self.getOutputStream(), key, true, new RemoteLink.ReplayCache(8), random);
            throw new AssertionError("talked to itself");
        } catch (SyncProtocol.ProtocolException expected) {
            assertTrue(expected.getMessage().contains("ourselves"));
        } finally {
            self.close();
        }
    }
}
