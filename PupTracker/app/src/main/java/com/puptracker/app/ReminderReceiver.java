package com.puptracker.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;

/** Shows a reminder notification when an alarm fires. */
public class ReminderReceiver extends BroadcastReceiver {
    static final String CHANNEL_ID = "pup_task_reminders";

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, c.getString(R.string.channel_name), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(c.getString(R.string.channel_description));
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(ch);
    }

    static boolean canNotify(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled())) return false;
        return Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("deprecation")
    static Notification.Builder builder(Context c) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL_ID) : new Notification.Builder(c);
    }

    @Override public void onReceive(Context context, Intent intent) {
        String taskId = intent.getStringExtra("taskId");
        String kind = intent.getStringExtra("kind");
        if (taskId == null || !ReminderScheduler.ID.matcher(taskId).matches()) return;
        // The reminder id may be a countdown step ("<task>_30"); the task id is what Done, Snooze and the notification use.
        String task = intent.getStringExtra("task");
        if (task == null || !ReminderScheduler.ID.matcher(task).matches()) task = taskId;
        boolean missed = "missed".equals(intent.getStringExtra("reminderKind"));
        boolean info = "info".equals(intent.getStringExtra("reminderKind"));
        boolean proof = intent.getBooleanExtra("proof", false);
        ReminderScheduler.markFired(context, kind, taskId, task);
        if (!canNotify(context)) return; // permission denied: the app keeps working without reminders
        ensureChannel(context);

        String title = ReminderScheduler.trim(intent.getStringExtra("title"), 80);
        String text = ReminderScheduler.trim(intent.getStringExtra("text"), 160);
        if (title.isEmpty()) title = context.getString(R.string.app_name);
        if (text.isEmpty()) text = context.getString(R.string.generic_reminder);

        Intent open = new Intent(context, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // What the lock screen shows when the user hides sensitive notification content.
        Notification publicVersion = builder(context)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.generic_reminder))
                .build();

        Notification.Builder nb = builder(context)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setAutoCancel(true)
                .setContentIntent(content);
        // A daily check-in can't be ticked off from the notification: it opens the app instead.
        // A missed task is locked, so its notice has no buttons. A task that needs proof is handed in in the app.
        if (info) {
            // Nothing to tick or snooze: tapping opens the app.
        } else if (!missed) {
            if (!isCheckin(task) && !proof) nb.addAction(action(context, ReminderActionReceiver.ACTION_DONE, task, title, text, proof, R.string.action_done));
            nb.addAction(action(context, ReminderActionReceiver.ACTION_SNOOZE, task, title, text, proof, R.string.action_snooze));
        } else nb.setCategory(Notification.CATEGORY_STATUS);
        Notification n = nb.build();
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        try { nm.notify(ReminderScheduler.notificationId(task), n); } catch (SecurityException ignored) { }
    }

    /** Daily check-in reminders use ids like "checkin-20261204" (see core.js checkinReminderId). */
    static boolean isCheckin(String id) { return id != null && id.startsWith("checkin-"); }

    private static Notification.Action action(Context c, String act, String taskId, String title, String text, boolean proof, int label) {
        Intent i = new Intent(c, ReminderActionReceiver.class).setAction(act)
                .setData(ReminderScheduler.uri(act.endsWith("DONE") ? "done" : "snoozeaction", taskId))
                .putExtra("taskId", taskId).putExtra("title", title).putExtra("text", text).putExtra("proof", proof);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_stat_paw), c.getString(label), pi).build();
    }
}
