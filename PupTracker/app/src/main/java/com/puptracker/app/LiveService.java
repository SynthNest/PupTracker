package com.puptracker.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * Live notifications: keeps this phone listening for the paired partner on the local Wi-Fi while the
 * app is closed. Android requires a visible notification for that; nothing is sent anywhere else.
 * Runs only while the user has Live notifications on and the phone is paired.
 *
 * <p>Since 2.5.4 it also runs while a pairing from far away is open (an invite waiting for the partner, or joining
 * theirs): the person usually switches to their messenger to send the invite, and Android freezes a closed app within
 * seconds, so the phones would meet but the frozen one couldn't answer. It stops by itself once the pairing ends.
 */
public class LiveService extends Service {
    private static final String TAG = "PupLive";
    static final int NOTIFICATION_ID = 7100;
    private static final long PAIRING_CHECK_MS = 15_000;

    private static final int NONE = 0, LIVE = 1, PAIRING = 2;
    private static volatile LiveService running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable check = this::refresh;
    private int mode = NONE;
    private boolean listening;
    private boolean shownReachable = true;
    private String shownGps = "";
    private android.os.PowerManager.WakeLock wakeLock;

    private static boolean liveWanted(Context c) { return LiveAlerts.isOn(c) && SyncHub.lanSync(c).isPaired(); }

    private static int wanted(Context c) {
        if (liveWanted(c)) return LIVE;
        return SyncHub.lanSync(c).farPairingActive() ? PAIRING : NONE;
    }

    /** Start or stop the service to match the setting (and background checks, see MailCheckJob). Safe to call often. */
    static void sync(Context c) {
        MailCheckJob.sync(c);
        Intent i = new Intent(c, LiveService.class);
        boolean want = wanted(c) != NONE;
        try {
            if (!want) c.stopService(i);
            else if (running != null) running.refreshSoon(); // already in the foreground: just update it
            else if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (RuntimeException e) {
            // Android 12+ refuses to start it while the app is in the background; it starts next time the app opens.
            Log.w(TAG, "live service not started: " + e.getClass().getSimpleName());
        }
    }

    /** Something changed (a pairing ended, say): look again, from any thread. Does nothing when it isn't running. */
    static void refreshIfRunning() {
        LiveService s = running;
        if (s != null) s.refreshSoon();
    }

    private void refreshSoon() { handler.post(check); }

    /**
     * Its notification was swiped away (allowed since Android 14, though the service keeps running): show it again, so
     * Live can't look off while it's on, or seem gone while it still runs (2.24.4). Not running: start it if it should run.
     */
    static void showAgain(Context c) {
        LiveService s = running;
        if (s != null) s.handler.post(s::repost);
        else sync(c);
    }

    private void repost() {
        if (running != this || mode == NONE || wanted(this) == NONE) { refresh(); return; }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        try { if (nm != null) nm.notify(NOTIFICATION_ID, notification(mode)); } catch (RuntimeException e) { Log.w(TAG, "can't show again: " + e.getClass().getSimpleName()); }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int want = wanted(this);
        try {
            LiveAlerts.ensureChannels(this);
            Notification n = notification(want == NONE ? LIVE : want);
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTIFICATION_ID, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "can't run in the foreground: " + e.getClass().getSimpleName());
            stopSelf();
            return START_NOT_STICKY;
        }
        running = this;
        mode = want == NONE ? LIVE : want;
        refresh();
        return mode == LIVE ? START_STICKY : START_NOT_STICKY; // a pairing isn't picked up again after a restart
    }

    /** Match what's wanted now: Live, a pairing, or nothing (then stop). */
    private void refresh() {
        handler.removeCallbacks(check);
        if (running != this) return;
        int want = wanted(this);
        if (want == NONE) { letSleep(); stopSelf(); return; }
        boolean reachable = want != LIVE || SyncHub.lanSync(this).reachableNow();
        if (want != mode || reachable != shownReachable || !LocationShare.status(this).equals(shownGps)) {
            mode = want;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            try { if (nm != null) nm.notify(NOTIFICATION_ID, notification(want)); } catch (RuntimeException ignored) { }
        }
        if (want == LIVE && !listening) { listening = true; SyncHub.lanSync(this).setBackgroundListening(true); }
        if (want == PAIRING) {
            stayAwake();
            handler.postDelayed(check, PAIRING_CHECK_MS); // the invite may run out, or finish
        } else {
            letSleep();
        }
    }

    /**
     * A locked phone's processor sleeps, and then the pairing misses its half-minute meetings with the partner (or
     * answers too late), even though the app isn't frozen (2.5.5). So while pairing, keep it awake: renewed at every
     * check, and it lapses by itself a minute after the last one, should anything go wrong.
     */
    private void stayAwake() {
        try {
            if (wakeLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PupTracker:pairing");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire(PAIRING_CHECK_MS + 45_000);
        } catch (RuntimeException e) {
            Log.w(TAG, "can't keep awake: " + e.getClass().getSimpleName());
        }
    }

    private void letSleep() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (RuntimeException ignored) { }
    }

    /** Live: "Connected" or "Out of sync" (2.8.1; it used to list the partners' names). */
    private Notification notification(int want) {
        boolean pairing = want == PAIRING;
        shownReachable = pairing || SyncHub.lanSync(this).reachableNow();
        shownGps = LocationShare.status(this);
        // Location sharing (2.11): "Connected · 📍 GPS on", or "GPS: Live" while someone is looking.
        String gps = shownGps.isEmpty() || pairing ? "" : " · " + getString("live".equals(shownGps) ? R.string.live_gps_live : R.string.live_gps_on);
        return LiveAlerts.builder(this, LiveAlerts.CH_LIVE)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(getString(pairing ? R.string.pair_wait_title : R.string.live_on_title))
                .setContentText(pairing ? getString(R.string.pair_wait_text) : getString(shownReachable ? R.string.live_connected : R.string.live_out_of_sync) + gps)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(LiveAlerts.openApp(this, 2))
                .setDeleteIntent(android.app.PendingIntent.getBroadcast(this, 3, new Intent(this, LiveDismissReceiver.class),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(check);
        letSleep();
        if (running == this) running = null;
        if (listening) SyncHub.lanSync(this).setBackgroundListening(false);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
