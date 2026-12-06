package com.puptracker.app;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Handles the "Done" and "Snooze" buttons on a reminder. "Done" is queued and applied by the web app
 * (which owns the points ledger) the next time it is in the foreground, which is immediately if it
 * already is.
 */
public class ReminderActionReceiver extends BroadcastReceiver {
    static final String ACTION_DONE = "com.puptracker.app.action.DONE";
    static final String ACTION_SNOOZE = "com.puptracker.app.action.SNOOZE";

    @Override public void onReceive(Context context, Intent intent) {
        String taskId = intent.getStringExtra("taskId");
        if (taskId == null || !ReminderScheduler.ID.matcher(taskId).matches()) return;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(ReminderScheduler.notificationId(taskId));
        if (ACTION_DONE.equals(intent.getAction())) {
            ReminderScheduler.queueAction(context, "complete", taskId);
            MainActivity.notifyIfRunning("resume");
        } else if (ACTION_SNOOZE.equals(intent.getAction())) {
            ReminderScheduler.snooze(context, taskId, intent.getStringExtra("title"), intent.getStringExtra("text"), intent.getBooleanExtra("proof", false));
        }
    }
}
