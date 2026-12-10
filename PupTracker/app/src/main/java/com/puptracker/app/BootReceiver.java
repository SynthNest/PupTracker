package com.puptracker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Restores and corrects reminders when the system invalidates them:
 * <ul>
 *   <li>reboot and app update (Android clears all alarms; reminders already in the past are dropped, not fired late),</li>
 *   <li>time-zone change (reminders keep their local wall-clock time, e.g. still 08:00 after travelling),</li>
 *   <li>exact-alarm access granted (Android 12+; switch the stored reminders to exact alarms).</li>
 * </ul>
 * After an app update it also tells the relays the new version (2.13.1), so PupRelay updates itself right away.
 */
public class BootReceiver extends BroadcastReceiver {
    static final String ACTION_EXACT_ALARM_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED";

    @Override public void onReceive(Context context, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(a) || ACTION_EXACT_ALARM_CHANGED.equals(a)) {
            ReminderScheduler.rescheduleAll(context);
            // Live notifications: start listening again after a reboot or update (allowed for these broadcasts).
            if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) LiveService.sync(context);
            MainActivity.notifyIfRunning("remindersChanged");
        }
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            // Just updated (2.13.1): tell the relays now, so they update themselves too. Off the main thread, and
            // goAsync keeps the app alive for those few seconds.
            final PendingResult done = goAsync();
            final Context app = context.getApplicationContext();
            new Thread(() -> { try { Updater.tellRelays(app); } finally { done.finish(); } }, "pup-updated").start();
        }
    }
}
