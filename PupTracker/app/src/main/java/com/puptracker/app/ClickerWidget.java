package com.puptracker.app;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The 🐾 clicker on the home screen (2.5.11): one tap clicks the pup it's set to, as fast as you like. Tapping the name
 * picks someone else (WidgetPickActivity); the choice stays with this widget. Only people this phone may click
 * (the owner's pups, equals) are offered, and the app checks again before anything is sent.
 */
public class ClickerWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { update(c, m, ids); }

    @Override public void onDeleted(Context c, int[] ids) {
        SharedPreferences.Editor e = Widgets.prefs(c).edit();
        for (int id : ids) e.remove("target_" + id);
        e.apply();
    }

    static JSONArray targets(Context c) {
        JSONArray a = Widgets.data(c).optJSONArray("targets");
        return a == null ? new JSONArray() : a;
    }

    static boolean canClick(Context c, String peer) {
        JSONArray a = targets(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && peer.equals(o.optString("id"))) return true;
        }
        return false;
    }

    /** Who this widget clicks: the one picked for it, or else the first who can be clicked. */
    static JSONObject target(Context c, int widgetId) {
        JSONArray a = targets(c);
        String want = Widgets.prefs(c).getString("target_" + widgetId, "");
        JSONObject first = null;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            if (first == null) first = o;
            if (want.equals(o.optString("id"))) return o;
        }
        return first;
    }

    static void pick(Context c, int widgetId, String peer) {
        Widgets.prefs(c).edit().putString("target_" + widgetId, peer).apply();
    }

    static void update(Context c, AppWidgetManager m, int[] ids) {
        if (ids == null || ids.length == 0) return;
        JSONObject d = Widgets.data(c);
        boolean ready = d.has("v");
        int many = targets(c).length();
        String result = Widgets.result(c, "click", 90_000);
        java.util.List<JSONObject> waiting = Widgets.queued(c, "click");
        for (int id : ids) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_clicker);
            JSONObject t = target(c, id);
            if (t == null) {
                PendingIntent open = Widgets.openApp(c, null, "clicker-" + id);
                v.setTextViewText(R.id.w_name, ready ? "Nobody to click" : "Pup Tracker");
                v.setTextViewText(R.id.w_status, ready ? "The owner clicks their pup. Pair, or pick the owner role." : "Open the app once to set up.");
                v.setOnClickPendingIntent(R.id.w_paw, open);
                v.setOnClickPendingIntent(R.id.w_name, open);
            } else {
                String peer = t.optString("id");
                int n = 0;
                for (JSONObject o : waiting) if (peer.equals(o.optString("peer"))) n++;
                v.setTextViewText(R.id.w_name, t.optString("name", "Your pup") + (many > 1 ? " ▾" : ""));
                v.setTextViewText(R.id.w_status, n > 0 ? "🔔 ×" + n : !result.isEmpty() ? result : "Tap the paw to click");
                v.setOnClickPendingIntent(R.id.w_paw, Widgets.broadcast(c, Widgets.ACTION_CLICK, id, "paw/" + peer, new Intent().putExtra("peer", peer)));
                Intent pick = new Intent(c, WidgetPickActivity.class)
                        .setData(Uri.parse("puptracker-widget://" + id + "/pick"))
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                v.setOnClickPendingIntent(R.id.w_name, PendingIntent.getActivity(c, 0, pick, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
            m.updateAppWidget(id, v);
        }
    }
}
