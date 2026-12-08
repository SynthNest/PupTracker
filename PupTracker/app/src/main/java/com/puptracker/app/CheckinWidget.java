package com.puptracker.app;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Green, yellow or red in one tap (2.5.11). Red, as in the app, is never more than one tap away and pauses everything. */
public class CheckinWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { update(c, m, ids); }

    static void update(Context c, AppWidgetManager m, int[] ids) {
        if (ids == null || ids.length == 0) return;
        boolean ready = Widgets.data(c).has("v");
        String result = Widgets.result(c, "checkin", 10 * 60_000);
        String sending = "";
        for (org.json.JSONObject o : Widgets.queued(c, "checkin")) sending = o.optString("color");
        for (int id : ids) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_checkin);
            int[] btn = {R.id.w_green, R.id.w_yellow, R.id.w_red};
            String[] color = {"green", "yellow", "red"};
            for (int i = 0; i < 3; i++) {
                v.setOnClickPendingIntent(btn[i], ready
                        ? Widgets.broadcast(c, Widgets.ACTION_CHECKIN, id, color[i], new Intent().putExtra(Widgets.EXTRA_COLOR, color[i]))
                        : Widgets.openApp(c, null, "checkin-" + id));
            }
            v.setTextViewText(R.id.w_status, !ready ? "Open Pup Tracker once to set up."
                    : !sending.isEmpty() ? "Sending " + sending + "…"
                    : !result.isEmpty() ? result : "How are you? One tap checks in.");
            m.updateAppWidget(id, v);
        }
    }
}
