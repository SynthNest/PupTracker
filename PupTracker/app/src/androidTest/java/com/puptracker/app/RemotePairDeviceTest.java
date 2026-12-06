package com.puptracker.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.puptracker.app.sync.RemoteLink;
import com.puptracker.app.sync.RemotePair;
import com.puptracker.app.sync.SyncProtocol;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pairing from far away on Android's own crypto providers and network stack: the invite knock, the P-256 key
 * exchange and the number check, over a real socket.
 */
@RunWith(AndroidJUnit4.class)
public class RemotePairDeviceTest {
    private final SecureRandom random = new SecureRandom();

    @Test public void invitePairsOverARealSocket() throws Exception {
        final RemotePair.Invite inv = RemotePair.Invite.create("PUPA1\nport 47391\naddr 2001:db8::1\nat 1\n", System.currentTimeMillis(), random);
        final RemotePair.Invite joined = RemotePair.decodeInvite("Join me 🐾 " + RemotePair.encodeInvite(inv));
        assertNotNull(joined);
        final AtomicReference<RemotePair.Result> hostResult = new AtomicReference<>();
        final AtomicReference<String> hostNumber = new AtomicReference<>();
        final AtomicReference<Throwable> err = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread host = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(10_000);
                    byte[] frame = RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN);
                    assertEquals(SyncProtocol.TYPE_INVITE, frame[0]);
                    RemoteLink.Knock k = RemoteLink.verifyInviteKnock(inv.secret, frame);
                    assertNotNull("invite knock didn't check out", k);
                    SyncProtocol.writeFrame(s.getOutputStream(), RemoteLink.inviteOk(inv.secret, k.nonce));
                    hostResult.set(RemotePair.host(s.getInputStream(), s.getOutputStream(), inv, "{\"name\":\"Alex\"}",
                            (n, peer) -> { hostNumber.set(n); return true; }, random));
                } catch (Throwable e) { err.set(e); }
            });
            host.start();
            final AtomicReference<String> joinNumber = new AtomicReference<>();
            RemotePair.Result mine;
            try (Socket s = new Socket(server.getInetAddress(), server.getLocalPort())) {
                s.setSoTimeout(10_000);
                RemoteLink.openInvite(s.getInputStream(), s.getOutputStream(), joined.secret, random);
                mine = RemotePair.join(s.getInputStream(), s.getOutputStream(), joined, "{\"name\":\"Nebula\"}",
                        (n, peer) -> { joinNumber.set(n); return true; }, random);
            }
            host.join(10_000);
            if (err.get() != null) throw new AssertionError(err.get());
            assertTrue(joinNumber.get().matches("\\d{3} \\d{3}"));
            assertEquals(hostNumber.get(), joinNumber.get());
            assertArrayEquals(hostResult.get().key, mine.key);
            assertEquals("{\"name\":\"Alex\"}", mine.peerInfo);
            assertEquals("{\"name\":\"Nebula\"}", hostResult.get().peerInfo);
        }
    }
}
