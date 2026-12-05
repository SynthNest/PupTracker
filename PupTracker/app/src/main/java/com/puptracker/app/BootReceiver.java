package com.puptracker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// Reboot receiver reserved for restoring persisted reminders in a later sync phase.
// Current prototype schedules reminders from the task editor while the app is in use.
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) { }
}
