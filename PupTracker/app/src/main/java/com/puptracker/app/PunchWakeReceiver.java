package com.puptracker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import com.puptracker.app.sync.LanSync;

/**
 * Internet sync in the background (Live notifications on): both phones try to reach each other at the same moments on
 * the clock. A locked phone's processor sleeps and would miss them, so an alarm fires just before each one and this
 * keeps the phone awake for that one attempt (about 15 seconds), then lets it sleep again.
 */
public class PunchWakeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!LanSync.ACTION_PUNCH_WAKE.equals(intent.getAction())) return;
        long hold = SyncHub.lanSync(c).wakeHoldFor(intent.getLongExtra("slot", 0));
        if (hold <= 0) return;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PupTracker:sync");
        wl.setReferenceCounted(false);
        wl.acquire(hold); // released by the timeout
    }
}
