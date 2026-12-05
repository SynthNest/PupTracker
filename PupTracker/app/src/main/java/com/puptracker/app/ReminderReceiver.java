package com.puptracker.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class ReminderReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String title = intent.getStringExtra("title");
        if (title == null || title.trim().isEmpty()) title = "A task is due";
        Intent open = new Intent(context, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(context, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(context, "pup_task_reminders")
            : new Notification.Builder(context);
        Notification notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Pup Tracker 🐾")
            .setContentText(title + " is due")
            .setAutoCancel(true)
            .setContentIntent(content)
            .build();
        ((NotificationManager)context.getSystemService(Context.NOTIFICATION_SERVICE))
            .notify(intent.getStringExtra("taskId") == null ? (int)System.currentTimeMillis() : intent.getStringExtra("taskId").hashCode(), notification);
    }
}
