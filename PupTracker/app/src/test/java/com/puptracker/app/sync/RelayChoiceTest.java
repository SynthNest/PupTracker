package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** 2.12: which relays phones keep lines to, and which relays a partner may pass on. */
public class RelayChoiceTest {
    private final SecureRandom random = new SecureRandom();

    @Test public void bothPhonesOfAPairPutTheirRelaysInTheSameOrder() {
        byte[] key = SyncCrypto.randomBytes(random, 32);
        List<String> a = LanSync.meetingOrder(key, Arrays.asList("a.example:48400", "b.example:48400", "c.example:48400"));
        List<String> b = LanSync.meetingOrder(key, Arrays.asList("c.example:48400", "b.example:48400", "a.example:48400"));
        assertEquals(a, b);
        assertEquals(3, a.size());
    }

    /** The case that broke before 2.12: two phones that each already had 3 other relays never met on one. */
    @Test public void aPairSharesALineEvenWhenBothPhonesHaveManyOtherRelays() {
        byte[] ad = SyncCrypto.randomBytes(random, 32);
        Map<String, List<String>> phoneA = new LinkedHashMap<>();
        phoneA.put("B", LanSync.meetingOrder(SyncCrypto.randomBytes(random, 32), Arrays.asList("RA", "RB")));
        phoneA.put("C", LanSync.meetingOrder(SyncCrypto.randomBytes(random, 32), Arrays.asList("RA", "RC")));
        phoneA.put("D", LanSync.meetingOrder(ad, Arrays.asList("RA", "RD")));
        Map<String, List<String>> phoneD = new LinkedHashMap<>();
        phoneD.put("X", LanSync.meetingOrder(SyncCrypto.randomBytes(random, 32), Arrays.asList("RD", "RX")));
        phoneD.put("Y", LanSync.meetingOrder(SyncCrypto.randomBytes(random, 32), Arrays.asList("RD", "RY")));
        phoneD.put("A", LanSync.meetingOrder(ad, Arrays.asList("RD", "RA")));
        Map<String, List<String>> la = LanSync.planLines(phoneA, 1), ld = LanSync.planLines(phoneD, 1);
        String meeting = LanSync.meetingOrder(ad, Arrays.asList("RA", "RD")).get(0);
        assertTrue(la.containsKey(meeting) && la.get(meeting).contains("D"));
        assertTrue(ld.containsKey(meeting) && ld.get(meeting).contains("A"));
    }

    /** Many people, each on their own relay, paired at random: every pair has a relay both phones keep a line to. */
    @Test public void everyPairMeetsSomewhereInARandomGroup() {
        Random r = new Random(7);
        for (int round = 0; round < 200; round++) {
            int people = 3 + r.nextInt(10);
            List<List<String>> relays = new ArrayList<>();
            for (int p = 0; p < people; p++) {
                List<String> own = new ArrayList<>();
                int n = r.nextInt(3); // 0, 1 or 2 relays of their own
                for (int k = 0; k < n; k++) own.add("R" + p + "-" + k);
                if (n == 0 && r.nextBoolean()) own.add("R" + r.nextInt(people) + "-0"); // uses someone else's
                relays.add(own);
            }
            Map<String, byte[]> keys = new HashMap<>();
            Map<Integer, Map<String, List<String>>> ranked = new HashMap<>();
            for (int p = 0; p < people; p++) ranked.put(p, new LinkedHashMap<>());
            List<int[]> pairs = new ArrayList<>();
            for (int p = 0; p < people; p++) for (int q = p + 1; q < people; q++) {
                if (r.nextInt(3) != 0 || ranked.get(p).size() >= 8 || ranked.get(q).size() >= 8) continue;
                List<String> both = new ArrayList<>(relays.get(p));
                for (String x : relays.get(q)) if (!both.contains(x)) both.add(x);
                if (both.isEmpty()) continue;
                byte[] key = SyncCrypto.randomBytes(random, 32);
                List<String> pq = new ArrayList<>(both), qp = new ArrayList<>(both);
                Collections.reverse(qp); // each phone lists its own relays first
                ranked.get(p).put("P" + q, LanSync.meetingOrder(key, pq));
                ranked.get(q).put("P" + p, LanSync.meetingOrder(key, qp));
                pairs.add(new int[]{p, q});
            }
            Map<Integer, Map<String, List<String>>> plans = new HashMap<>();
            for (int p = 0; p < people; p++) plans.put(p, LanSync.planLines(ranked.get(p), 5));
            for (int[] pq : pairs) {
                boolean met = false;
                for (Map.Entry<String, List<String>> e : plans.get(pq[0]).entrySet()) {
                    List<String> there = plans.get(pq[1]).get(e.getKey());
                    if (e.getValue().contains("P" + pq[1]) && there != null && there.contains("P" + pq[0])) met = true;
                }
                assertTrue("pair " + pq[0] + "-" + pq[1] + " in round " + round, met);
            }
        }
    }

    @Test public void extraLinesStopAtTheLimitButMeetingRelaysDont() {
        Map<String, List<String>> ranked = new LinkedHashMap<>();
        for (int p = 0; p < 7; p++) ranked.put("P" + p, Arrays.asList("own", "theirs" + p));
        Map<String, List<String>> plan = LanSync.planLines(ranked, 5);
        assertEquals(5, plan.size()); // "own" for everyone, then 4 second choices
        assertEquals(7, plan.get("own").size());
        // When every partner's meeting relay differs, each still gets its line, past the limit.
        Map<String, List<String>> apart = new LinkedHashMap<>();
        for (int p = 0; p < 8; p++) apart.put("P" + p, Arrays.asList("theirs" + p, "own"));
        Map<String, List<String>> plan2 = LanSync.planLines(apart, 5);
        for (int p = 0; p < 8; p++) assertTrue(plan2.containsKey("theirs" + p));
        assertFalse(plan2.containsKey("own"));
    }

    /** A borrowed relay is told only to the partner it came from, unless that partner allows passing it on. */
    @Test public void aBorrowedRelayStaysWithThePartnerItCameFrom() {
        List<String> mine = Arrays.asList("own:48400", "nebula:48400");
        Map<String, String> from = new HashMap<>();
        from.put("nebula:48400", "NEBULA");
        Map<String, List<String>> passable = new HashMap<>();
        passable.put("NEBULA", Collections.<String>emptyList());
        assertEquals(mine, LanSync.tellable(mine, from, "NEBULA", passable));
        assertEquals(Collections.singletonList("own:48400"), LanSync.tellable(mine, from, "REX", passable));
        assertEquals(Collections.singletonList("own:48400"), LanSync.tellable(mine, from, null, passable)); // pairing someone new
        passable.put("NEBULA", Collections.singletonList("nebula:48400")); // Nebula allows it
        assertEquals(mine, LanSync.tellable(mine, from, "REX", passable));
        // A partner who is gone (no entry) allows nothing.
        assertEquals(Collections.singletonList("own:48400"), LanSync.tellable(mine, from, "REX", new HashMap<String, List<String>>()));
    }

    @Test public void sharedRelaysTravelAndOlderPhonesIgnoreThem() {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = 47391;
        i.relays.add("relay.example:48400");
        i.relays.add("other.example:48400");
        i.shareable.add("relay.example:48400");
        String text = RemoteLink.format(i);
        assertTrue(text.contains("relayshare relay.example:48400\n"));
        RemoteLink.Info back = RemoteLink.parse(text, false);
        assertEquals(Collections.singletonList("relay.example:48400"), back.shareable);
        assertTrue(back.samePlaces(i));
        // Only relays the phone actually told about can be marked passable.
        RemoteLink.Info odd = RemoteLink.parse("PUPA1\nport 47391\npunch 47392\nrelay a.example:48400\nrelayshare b.example:48400\n", false);
        assertTrue(odd.shareable.isEmpty());
        // Without the mark (older phones, or not allowed), nothing may be passed on.
        i.shareable.clear();
        assertFalse(RemoteLink.format(i).contains("relayshare"));
    }
}
