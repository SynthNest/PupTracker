package com.puptracker.app;

import android.content.Context;

import com.puptracker.app.sync.LanSync;

import org.json.JSONObject;

/**
 * Owns the one LanSync for the whole process, so it can keep listening for the partner after the
 * screen is gone (Live notifications). Incoming syncs go to the open app when there is one, and
 * otherwise to {@link LiveAlerts}, which keeps them for later and shows notifications.
 */
final class SyncHub implements LanSync.Listener {
    private static LanSync instance;
    private final Context app;

    private SyncHub(Context c) { app = c.getApplicationContext(); }

    static synchronized LanSync lanSync(Context c) {
        if (instance == null) instance = new LanSync(c, new SyncHub(c), BuildConfig.DEBUG);
        return instance;
    }

    @Override public void onSyncEvent(String type, JSONObject data) {
        // Our own sync's reply: whatever it announces will be shown by the open app.
        if ("syncResult".equals(type) && data.optBoolean("ok")) LiveAlerts.markSeen(app, data.optString("payload", ""));
        // Remote pairing needs the person to compare a number: bring them back if they're in another app.
        if ("remotePairVerify".equals(type) && MainActivity.resumedActivity() == null) LiveAlerts.pairingCheck(app);
        // A pairing ended (paired, cancelled, ran out): the service that kept the app awake for it can stop.
        if ("pairResult".equals(type)) LiveService.refreshIfRunning();
        // A relay line came up or went down, or the network changed: the Live notification says Connected or Out of sync.
        if ("lineChanged".equals(type) || "networkChanged".equals(type)) LiveService.refreshIfRunning();
        MainActivity a = MainActivity.currentActivity();
        if (a != null) a.sendEvent(type, data);
        else if (WidgetRunner.running()) WidgetRunner.sendEvent(type, data); // a widget tap's page without a screen
    }

    /** A partner's phone asks where this phone is (2.11): only answered if this person shares with them. */
    @Override public String onLocationAsk(String peer, String json) { return LocationShare.ask(app, peer, json); }

    @Override public String mergeFromPartner(String peer, String payloadJson) throws Exception {
        MainActivity a = MainActivity.resumedActivity();
        if (a != null) {
            LiveAlerts.markSeen(app, payloadJson); // the open app announces these itself
            return a.mergeInPage(peer, payloadJson);
        }
        String reply = LiveAlerts.receiveInBackground(app, peer, payloadJson);
        // Proof handed in while the app is closed: fetch the photos/recordings now, so they're ready to review.
        java.util.List<String> ids = pendingProofIds(payloadJson);
        // (Only while listening: a background check closes its lines again within seconds; the open app fetches them.)
        if (!ids.isEmpty() && LiveAlerts.isOn(app)) lanSync(app).fetchMedia(peer, ids);
        return reply;
    }

    /** Photo and recording ids of hand-ins still waiting for review in a sync payload. */
    static java.util.List<String> pendingProofIds(String payloadJson) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        try {
            JSONObject data = new JSONObject(payloadJson).optJSONObject("data");
            org.json.JSONArray subs = data == null ? null : data.optJSONArray("submissions");
            if (subs == null) return ids;
            for (int i = 0; i < subs.length() && i < 200; i++) {
                JSONObject s = subs.optJSONObject(i);
                if (s == null || !"pending".equals(s.optString("status"))) continue;
                org.json.JSONArray photos = s.optJSONArray("photos");
                if (photos != null) for (int j = 0; j < photos.length() && j < 10; j++) ids.add(photos.optString(j, ""));
                if (!s.optString("audio", "").isEmpty()) ids.add(s.optString("audio"));
            }
        } catch (org.json.JSONException ignored) { }
        return ids;
    }
}
