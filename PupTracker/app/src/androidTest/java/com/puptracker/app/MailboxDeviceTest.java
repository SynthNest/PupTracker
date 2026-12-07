package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.puptracker.app.sync.LanSync;
import com.puptracker.app.sync.Mailbox;
import com.puptracker.app.sync.SyncCrypto;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.security.SecureRandom;

/** Relay letters (2.5) on Android's own crypto and JSON: sealing, and telling whether two payloads hold the same. */
@RunWith(AndroidJUnit4.class)
public class MailboxDeviceTest {
    private static String payload(String from, long sentAt, long stamped, String task) {
        return "{\"format\":\"pup-tracker-sync-v6\",\"from\":\"" + from + "\",\"sentAt\":" + sentAt + ",\"alerts\":[{\"t\":\"" + sentAt + "\"}],"
                + "\"data\":{\"tasks\":[{\"id\":\"t1\",\"title\":\"" + task + "\"}],\"members\":{\"" + from + "\":{\"name\":\"Rex\",\"updatedAt\":" + stamped + "}}}}";
    }

    @Test public void sealedLetterRoundTrips() throws Exception {
        SecureRandom r = new SecureRandom();
        byte[] key = SyncCrypto.randomBytes(r, SyncCrypto.KEY_BYTES);
        byte[] inbox = Mailbox.inbox(Mailbox.claim(key, "b"));
        String p = payload("a", 1, 1, "Walk");
        byte[] blob = Mailbox.seal(key, inbox, Mailbox.SLOT_SYNC, new Mailbox.Letter(Mailbox.SYNC, 5, 9, "a", "b", p), r);
        Mailbox.Letter l = Mailbox.open(key, inbox, Mailbox.SLOT_SYNC, blob);
        assertEquals(p, l.payload);
        assertEquals("a", l.from);
        assertEquals(5, l.seq);
    }

    @Test public void contentHashIgnoresOnlyWhatChangesEveryTime() {
        String h = LanSync.contentHash(payload("dev1", 100, 100, "Walk"));
        assertNotNull(h);
        assertEquals(h, LanSync.contentHash(payload("dev1", 999, 555, "Walk")));
        assertNotEquals(h, LanSync.contentHash(payload("dev1", 100, 100, "Sit")));
        assertNull(LanSync.contentHash("not json"));
    }

    @Test public void relaysAreReadFromPairingInfo() {
        assertEquals(java.util.Arrays.asList("[2001:db8::5]:48400", "203.0.113.5:48400"),
                LanSync.relaysIn("{\"deviceId\":\"d1\",\"relays\":[\"[2001:db8::5]:48400\",\"203.0.113.5\",\"not an address!\"]}"));
        assertEquals(0, LanSync.relaysIn("{\"deviceId\":\"d1\"}").size());
        assertEquals(0, LanSync.relaysIn("junk").size());
    }

    @Test public void fromIsReadFromThePayload() {
        assertEquals("dev_1-x", LanSync.fromOf(payload("dev_1-x", 1, 1, "a")));
        assertNull(LanSync.fromOf("{\"format\":\"x\"}"));
        assertNull(LanSync.fromOf("{\"from\":\"bad id!\"}"));
    }
}
