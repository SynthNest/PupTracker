package com.puptracker.app;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Live notifications: keeps this phone listening for the paired partner on the local Wi-Fi while the
 * app is closed. Android requires a visible notification for that; nothing is sent anywhere else.
 * Runs only while the user has Live notifications on and the phone is paired.
 */
public class LiveService extends Service {
    private static final String TAG = "PupLive";
    static final int NOTIFICATION_ID = 7100;

    /** Start or stop the service to match the setting. Safe to call often. */
    static void sync(Context c) {
        Intent i = new Intent(c, LiveService.class);
        boolean want = LiveAlerts.isOn(c) && SyncHub.lanSync(c).isPaired();
        try {
            if (!want) c.stopService(i);
            else if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (RuntimeException e) {
            // Android 12+ refuses to start it while the app is in the background; it starts next time the app opens.
            Log.w(TAG, "live service not started: " + e.getClass().getSimpleName());
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            LiveAlerts.ensureChannels(this);
            Notification n = notification();
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTIFICATION_ID, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "can't run in the foreground: " + e.getClass().getSimpleName());
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!LiveAlerts.isOn(this) || !SyncHub.lanSync(this).isPaired()) { stopSelf(); return START_NOT_STICKY; }
        SyncHub.lanSync(this).setBackgroundListening(true);
        return START_STICKY;
    }

    private Notification notification() {
        String partner = LiveAlerts.prefs(this).getString("partnerName", "");
        return LiveAlerts.builder(this, LiveAlerts.CH_LIVE)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(getString(R.string.live_on_title))
                .setContentText(getString(R.string.live_on_text, partner.isEmpty() ? getString(R.string.your_partner) : partner))
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(LiveAlerts.openApp(this, 2))
                .build();
    }

    @Override public void onDestroy() {
        SyncHub.lanSync(this).setBackgroundListening(false);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
