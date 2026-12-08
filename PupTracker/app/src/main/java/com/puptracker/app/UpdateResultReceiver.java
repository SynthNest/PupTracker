package com.puptracker.app;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Android's answer to an update install (2.5.12). Not exported: only the PendingIntent Updater hands to the package
 * installer reaches it. "Needs the person" opens Android's own "update this app?" screen.
 */
public final class UpdateResultReceiver extends BroadcastReceiver {
    @SuppressLint("UnsafeIntentLaunch") // the intent comes from the system package installer, through our own PendingIntent
    @Override public void onReceive(Context c, Intent intent) {
        if (!Updater.ACTION_RESULT.equals(intent.getAction())) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class) : legacyIntent(intent);
            if (confirm == null) { Updater.emit(c, "failed", message("install")); return; }
            MainActivity a = MainActivity.currentActivity();
            try {
                if (a != null) a.startActivity(confirm);
                else c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                Updater.emit(c, "failed", message("install"));
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) return; // this app is being replaced; the new one says hello
        // Declined ("Cancel" on Android's screen) or failed.
        Updater.emit(c, "failed", message(status == PackageInstaller.STATUS_FAILURE_ABORTED ? "declined" : "install"));
    }

    @SuppressWarnings("deprecation")
    private static Intent legacyIntent(Intent i) { return i.getParcelableExtra(Intent.EXTRA_INTENT); }

    private static JSONObject message(String m) {
        JSONObject o = new JSONObject();
        try { o.put("message", m); } catch (JSONException ignored) { }
        return o;
    }
}
