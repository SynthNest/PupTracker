package com.puptracker.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * Home-screen widgets (2.5.11): the clicker, the task list and the check-in buttons. Shared plumbing.
 *
 * <p>The app's data lives in its web page, so the widgets don't change anything themselves. The page hands them a
 * small summary whenever it saves (setData: who can be clicked, the open tasks, …), and a tap on a widget is queued
 * here (queue) and applied by the page with the app's own rules (points, agreements, proof), in the open app or, when
 * it's closed, in a page without a screen (WidgetRunner). Then it syncs as usual.
 */
final class Widgets {
    static final String PREFS = "pup_widgets";
    static final String ACTION_CLICK = "com.puptracker.app.widget.CLICK";
    static final String ACTION_DONE = "com.puptracker.app.widget.DONE";
    static final String ACTION_CHECKIN = "com.puptracker.app.widget.CHECKIN";
    static final String EXTRA_TASK = "task", EXTRA_COLOR = "color", EXTRA_HAND_IN = "widgetHandIn";
    static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final int MAX_QUEUE = 200;

    private Widgets() { }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** The page's summary for the widgets (see app.js widgetData). */
    static void setData(Context c, String json) {
        try { new JSONObject(json); } catch (JSONException e) { return; }
        prefs(c).edit().putString("data", json).apply();
        updateAll(c);
    }

    static JSONObject data(Context c) {
        try { return new JSONObject(prefs(c).getString("data", "{}")); }
        catch (JSONException e) { return new JSONObject(); }
    }

    /** A tap to apply: { type: click|complete|checkin, … , at }. */
    static synchronized void queue(Context c, JSONObject action) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("queue", "[]"));
            if (a.length() >= MAX_QUEUE) return;
            action.put("at", System.currentTimeMillis());
            a.put(action);
            prefs(c).edit().putString("queue", a.toString()).commit(); // the page may read it a moment later
        } catch (JSONException ignored) { }
    }

    static synchronized String take(Context c) {
        String s = prefs(c).getString("queue", "[]");
        prefs(c).edit().remove("queue").commit();
        return s;
    }

    /** The queued taps of one type (say the clicks the page hasn't sent yet). */
    static synchronized java.util.List<JSONObject> queued(Context c, String type) {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("queue", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && type.equals(o.optString("type"))) out.add(o);
            }
        } catch (JSONException ignored) { }
        return out;
    }

    /** What the page did with the last taps, shown on the widget ("🔔 Clicked Sam ×3"). */
    static void setResult(Context c, String kind, String text) {
        if (kind == null || !kind.matches("^[a-z]{1,12}$")) return;
        prefs(c).edit().putString("result_" + kind, ReminderScheduler.trim(text == null ? "" : text, 80))
                .putLong("resultAt_" + kind, System.currentTimeMillis()).apply();
        updateAll(c);
    }

    static String result(Context c, String kind, long maxAgeMs) {
        SharedPreferences p = prefs(c);
        if (System.currentTimeMillis() - p.getLong("resultAt_" + kind, 0) > maxAgeMs) return "";
        return p.getString("result_" + kind, "");
    }

    static void updateAll(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        if (m == null) return;
        ClickerWidget.update(c, m, m.getAppWidgetIds(new ComponentName(c, ClickerWidget.class)));
        TasksWidget.update(c, m, m.getAppWidgetIds(new ComponentName(c, TasksWidget.class)));
        CheckinWidget.update(c, m, m.getAppWidgetIds(new ComponentName(c, CheckinWidget.class)));
    }

    static boolean any(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        if (m == null) return false;
        return m.getAppWidgetIds(new ComponentName(c, ClickerWidget.class)).length > 0
                || m.getAppWidgetIds(new ComponentName(c, TasksWidget.class)).length > 0
                || m.getAppWidgetIds(new ComponentName(c, CheckinWidget.class)).length > 0;
    }

    /**
     * A tap on a widget, as a broadcast to WidgetTapReceiver. That receiver isn't exported, so no other app can send it
     * taps (the widget providers themselves must be, for the launcher). `part` keeps each button's intent apart.
     */
    static PendingIntent broadcast(Context c, String action, int widgetId, String part, Intent extras) {
        Intent i = new Intent(c, WidgetTapReceiver.class).setAction(action)
                .setData(Uri.parse("puptracker-widget://" + widgetId + "/" + part))
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        if (extras != null) i.putExtras(extras);
        return PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Open the app (on a task's hand-in, if handIn is a task id). */
    static PendingIntent openApp(Context c, String handIn, String part) {
        Intent i = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .setData(Uri.parse("puptracker-widget://open/" + part));
        if (handIn != null) i.putExtra(EXTRA_HAND_IN, handIn);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @SuppressWarnings("deprecation")
    static void buzz(Context c) {
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(35);
        } catch (RuntimeException ignored) { }
    }

    private static android.media.SoundPool pool;
    private static int clickId;
    private static boolean loaded;
    private static float waitingVol = -1;

    /** The clicker sound, as the app plays it when you click your partner (unless sounds are off). Quick taps each play. */
    static synchronized void clickSound(Context c) {
        JSONObject d = data(c);
        if ("off".equals(d.optString("sound", "clicker"))) return;
        float vol = (float) Math.max(0, Math.min(1, d.optDouble("volume", 0.5)));
        try {
            if (pool == null) {
                pool = new android.media.SoundPool.Builder().setMaxStreams(4).setAudioAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
                pool.setOnLoadCompleteListener((p, id, status) -> {
                    synchronized (Widgets.class) {
                        loaded = status == 0;
                        if (loaded && waitingVol >= 0) p.play(id, waitingVol, waitingVol, 1, 0, 1f);
                        waitingVol = -1;
                    }
                });
                clickId = pool.load(c.getApplicationContext(), R.raw.clicker, 1);
            }
            if (loaded) pool.play(clickId, vol, vol, 1, 0, 1f);
            else waitingVol = vol; // the first tap plays as soon as the sound is ready
        } catch (RuntimeException ignored) { }
    }
}
