package com.puptracker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The "Live notifications are on" notification was swiped away (Android 14 and later allow that even for a running
 * foreground service). Live is still on, so it's shown again at once (2.24.4). Not exported: only our own notification
 * can send this.
 */
public class LiveDismissReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        LiveService.showAgain(context.getApplicationContext());
    }
}
