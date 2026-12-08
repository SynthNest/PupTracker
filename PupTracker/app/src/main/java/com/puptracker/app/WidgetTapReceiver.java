package com.puptracker.app;

import android.appwidget.AppWidgetManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Taps on the home-screen widgets (2.5.11). Not exported: only the widgets' own PendingIntents reach it, so no other
 * app can click, finish tasks or check in for you. A tap is queued (Widgets.queue), the widget answers at once
 * (sound, buzz, "×3"), and WidgetRunner has the app apply it by its own rules.
 */
public class WidgetTapReceiver extends BroadcastReceiver {
    static final long CONFIRM_MS = 5000;
    private static final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final Context c = context.getApplicationContext();
        int widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        JSONObject a = new JSONObject();
        try {
            switch (intent.getAction()) {
                case Widgets.ACTION_CLICK: {
                    String peer = intent.getStringExtra("peer");
                    if (peer == null || !Widgets.ID.matcher(peer).matches() || !ClickerWidget.canClick(c, peer)) { Widgets.updateAll(c); return; }
                    a.put("type", "click").put("peer", peer);
                    Widgets.clickSound(c);
                    Widgets.buzz(c);
                    break;
                }
                case Widgets.ACTION_DONE: {
                    String task = intent.getStringExtra(Widgets.EXTRA_TASK);
                    if (task == null || !Widgets.ID.matcher(task).matches()) return;
                    // Two taps: a stray touch on the home screen shouldn't finish a task (or take points with it).
                    if (!TasksWidget.confirm(c, widgetId, task)) {
                        TasksWidget.update(c, AppWidgetManager.getInstance(c), new int[]{widgetId});
                        main.postDelayed(() -> TasksWidget.disarm(c, widgetId, task), CONFIRM_MS + 200);
                        return;
                    }
                    a.put("type", "complete").put("taskId", task);
                    Widgets.buzz(c);
                    break;
                }
                case Widgets.ACTION_CHECKIN: {
                    String color = intent.getStringExtra(Widgets.EXTRA_COLOR);
                    if (!"green".equals(color) && !"yellow".equals(color) && !"red".equals(color)) return;
                    a.put("type", "checkin").put("color", color);
                    Widgets.buzz(c);
                    break;
                }
                default:
                    return;
            }
        } catch (JSONException e) {
            return;
        }
        Widgets.queue(c, a);
        Widgets.updateAll(c);
        // Return at once: Android hands a receiver its taps one by one, so holding this one would hold up the next tap.
        WidgetRunner.tapped(c);
    }
}
