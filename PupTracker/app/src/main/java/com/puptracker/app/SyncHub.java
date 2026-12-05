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
        MainActivity a = MainActivity.currentActivity();
        if (a != null) a.sendEvent(type, data);
    }

    @Override public String mergeFromPartner(String payloadJson) throws Exception {
        MainActivity a = MainActivity.resumedActivity();
        if (a != null) {
            LiveAlerts.markSeen(app, payloadJson); // the open app announces these itself
            return a.mergeInPage(payloadJson);
        }
        return LiveAlerts.receiveInBackground(app, payloadJson);
    }
}
