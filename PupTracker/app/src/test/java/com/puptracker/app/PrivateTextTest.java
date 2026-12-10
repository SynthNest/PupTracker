package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/** Private notifications (2.13.5): every kind of alert core.js alertsFor sends gets its own wording. */
public class PrivateTextTest {
    private static int w(String id, String kind, String title) { return LiveAlerts.privateText(id, kind, title); }

    @Test public void everyAlertHasItsOwnWording() {
        String[][] all = {
            {"n:n-1", "click", "🔔 Rex clicked you"}, {"n:n-1", "note", "💬 Rex"}, {"n:n-1", "chat", "💬 Rex in Pack"},
            {"gi:c-1", "note", "x"}, {"gb:c-1:5", "note", "x"}, {"gj:c-1:5", "note", "x"}, {"rx:r-1:2", "reaction", "x"},
            {"rq:q-1", "request", "x"}, {"ra:q-1:approved", "answer", "x"}, {"ra:q-1:declined", "answer", "x"},
            {"q:q-1", "consequence", "x"}, {"qa:q-1:accepted", "answer", "x"}, {"qa:q-1:declined", "answer", "x"},
            {"qa:q-1:done", "answer", "x"}, {"x:l-miss-t-1", "missed", "⏰ A task was missed"}, {"x:l-miss-t-1", "missed", "⏰ Rex missed a task"},
            {"d:l-d-1", "deduction", "x"}, {"yd:t-1:5", "note", "x"}, {"pf:s-1", "proof", "x"},
            {"pa:s-1:approved", "proof-answer", "x"}, {"pa:s-1:returned", "proof-answer", "x"},
            {"c:c-1", "checkin", "🔴 Rex called red"}, {"c:c-1", "checkin", "🟡 Rex checked in yellow"},
            {"t:t-1", "task", "x"}, {"rt:rt-1", "task", "x"}, {"rb:l-rb-1", "note", "x"},
            {"gs:g-1:s-1:0", "note", "🏆 Goal reached: Walks"}, {"gs:g-1:s-1:0", "note", "🐾 Rex marked a stage done"},
            {"lt:l-1", "note", "x"}, {"lo:l-1", "note", "x"}, {"ag:a-1:5", "agreement", "x"},
            {"n:n-1", "gift", "x"}, {"dn:l-1:mine", "done", "x"}, {"dn:l-1:yours", "done", "x"}, {"rf:rt-1:20261210", "routine-done", "x"},
            {"fg:l-fg-1", "forgive", "x"}, {"ru:l-1", "reward-used", "x"}, {"sc:l-sc-1", "self-click", "x"},
            {"te:t-1:5", "task-edit", "x"}, {"tx:t-1:5", "task-removed", "x"}, {"rn:r-1", "reward-new", "x"},
            {"gn:gl-1", "goal-new", "x"}, {"aa:a-1:5:yes", "agreement-answer", "x"}, {"aa:a-1:5:no", "agreement-answer", "x"},
            {"pz:5:on", "pause", "x"}, {"pz:5:off", "pause", "x"},
            {"tku:tk-1", "ticket-used", "x"}, {"tkr:tk-1", "ticket-returned", "x"}, {"tkg:tk-1", "ticket-gift", "x"}, {"tks:tk-1", "ticket-saved", "x"},
        };
        for (String[] a : all) assertNotEquals(a[0] + " " + a[1], R.string.live_generic, w(a[0], a[1], a[2]));
    }

    @Test public void theRightWords() {
        assertEquals(R.string.live_generic_note, w("n:n-1", "note", "💬 Rex"));
        assertEquals(R.string.live_generic_task, w("t:t-1", "task", ""));
        assertEquals(R.string.live_generic_routine, w("rt:rt-1", "task", ""));
        assertEquals(R.string.live_generic_proof_yes, w("pa:s-1:approved", "proof-answer", ""));
        assertEquals(R.string.live_generic_proof_back, w("pa:s-1:returned", "proof-answer", ""));
        assertEquals(R.string.live_generic_request_yes, w("ra:q-1:approved", "answer", ""));
        assertEquals(R.string.live_generic_request_no, w("ra:q-1:declined", "answer", ""));
        assertEquals(R.string.live_generic_consequence_done, w("qa:q-1:done", "answer", ""));
        assertEquals(R.string.live_generic_missed_mine, w("x:l-miss-t-1", "missed", "⏰ A task was missed"));
        assertEquals(R.string.live_generic_red, w("c:c-1", "checkin", "🔴 Rex called red"));
        assertEquals(R.string.live_generic_done_yours, w("dn:l-1:yours", "done", ""));
        assertEquals(R.string.live_generic_done_mine, w("dn:l-1:mine", "done", ""));
        assertEquals(R.string.live_generic_withdrew, w("aa:a-1:5:no", "agreement-answer", ""));
        assertEquals(R.string.live_generic_resumed, w("pz:5:off", "pause", ""));
        assertEquals(R.string.live_generic_gift, w("n:n-1", "gift", ""));
        assertEquals(R.string.live_generic_ticket_used, w("tku:tk-1", "ticket-used", ""));
        assertEquals(R.string.live_generic_ticket_gift, w("tkg:tk-1", "ticket-gift", ""));
        // Something a newer app sends that this one doesn't know yet: the plain wording, never the sender's text.
        assertEquals(R.string.live_generic, w("zz:1", "brand-new", "anything at all"));
    }
}
