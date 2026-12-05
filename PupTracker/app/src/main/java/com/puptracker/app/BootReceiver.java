package com.puptracker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Android clears all alarms on reboot and when the app is updated. Restore the reminders the app
 * last scheduled (reminders whose time has already passed are dropped, not fired late).
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            ReminderScheduler.rescheduleAll(context);
        }
    }
}
