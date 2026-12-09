package com.puptracker.app;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.text.format.DateFormat;
import android.text.format.DateUtils;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/**
 * "Up next" (2.5.11): your next tasks and today's routine steps. ✓ twice finishes one (points and all, by the app's
 * rules); a task that needs proof has 📷 instead, which opens its hand-in in the app; ⏳ is waiting to be checked.
 */
public class TasksWidget extends AppWidgetProvider {
    static final int ROWS = 4;
    private static final int[] ROW = {R.id.w_row0, R.id.w_row1, R.id.w_row2, R.id.w_row3};
    private static final int[] TITLE = {R.id.w_title0, R.id.w_title1, R.id.w_title2, R.id.w_title3};
    private static final int[] META = {R.id.w_meta0, R.id.w_meta1, R.id.w_meta2, R.id.w_meta3};
    private static final int[] BTN = {R.id.w_btn0, R.id.w_btn1, R.id.w_btn2, R.id.w_btn3};

    @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { update(c, m, ids); }

    @Override public void onDeleted(Context c, int[] ids) {
        SharedPreferences.Editor e = Widgets.prefs(c).edit();
        for (int id : ids) e.remove("arm_" + id).remove("armAt_" + id);
        e.apply();
    }

    /** The second tap on ✓ within a few seconds says yes. The first one only asks. */
    static synchronized boolean confirm(Context c, int widgetId, String task) {
        SharedPreferences p = Widgets.prefs(c);
        long now = System.currentTimeMillis();
        boolean yes = task.equals(p.getString("arm_" + widgetId, "")) && now - p.getLong("armAt_" + widgetId, 0) < WidgetTapReceiver.CONFIRM_MS;
        if (yes) p.edit().remove("arm_" + widgetId).remove("armAt_" + widgetId).apply();
        else p.edit().putString("arm_" + widgetId, task).putLong("armAt_" + widgetId, now).apply();
        return yes;
    }

    /** The question ran out: show ✓ again. */
    static synchronized void disarm(Context c, int widgetId, String task) {
        SharedPreferences p = Widgets.prefs(c);
        if (task.equals(p.getString("arm_" + widgetId, "")) && System.currentTimeMillis() - p.getLong("armAt_" + widgetId, 0) >= WidgetTapReceiver.CONFIRM_MS) {
            p.edit().remove("arm_" + widgetId).remove("armAt_" + widgetId).apply();
            update(c, AppWidgetManager.getInstance(c), new int[]{widgetId});
        }
    }

    private static String armed(Context c, int widgetId) {
        SharedPreferences p = Widgets.prefs(c);
        return System.currentTimeMillis() - p.getLong("armAt_" + widgetId, 0) < WidgetTapReceiver.CONFIRM_MS ? p.getString("arm_" + widgetId, "") : "";
    }

    static String dueLabel(Context c, long due, long now) {
        if (due <= 0) return "";
        String time = DateFormat.getTimeFormat(c).format(new java.util.Date(due));
        if (DateUtils.isToday(due)) return (due < now ? "Late · " : "Today ") + time;
        if (due < now) return "Late";
        if (DateUtils.isToday(due - DateUtils.DAY_IN_MILLIS)) return "Tomorrow " + time;
        return DateUtils.formatDateTime(c, due, DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_ABBREV_WEEKDAY | DateUtils.FORMAT_SHOW_TIME);
    }

    static void update(Context c, AppWidgetManager m, int[] ids) {
        if (ids == null || ids.length == 0) return;
        JSONObject d = Widgets.data(c);
        boolean ready = d.has("v");
        JSONArray tasks = d.optJSONArray("tasks");
        if (tasks == null) tasks = new JSONArray();
        Set<String> finishing = new HashSet<>();
        for (JSONObject o : Widgets.queued(c, "complete")) finishing.add(o.optString("taskId"));
        String result = Widgets.result(c, "task", 90_000);
        long now = System.currentTimeMillis();
        for (int id : ids) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_tasks);
            v.setOnClickPendingIntent(R.id.w_head, Widgets.openApp(c, null, "tasks-" + id));
            String arm = armed(c, id);
            int row = 0, left = 0;
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject t = tasks.optJSONObject(i);
                if (t == null || finishing.contains(t.optString("id"))) continue;
                if (t.optLong("opens", 0) > now) continue; // a repeating task's next copy waits for its day (2.10.1)
                if (row >= ROWS) { left++; continue; }
                String tid = t.optString("id");
                v.setViewVisibility(ROW[row], View.VISIBLE);
                String routine = t.optString("routine", "");
                v.setTextViewText(TITLE[row], (routine.isEmpty() ? "" : "🔁 ") + t.optString("title", "Task"));
                StringBuilder meta = new StringBuilder(dueLabel(c, t.optLong("due", 0), now));
                int pts = t.optInt("points", 0);
                if (pts != 0) meta.append(meta.length() > 0 ? " · " : "").append(pts > 0 ? "+" : "").append(pts).append(" pts");
                if (!routine.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append(routine);
                String who = t.optString("who", "");
                if (!who.isEmpty()) meta.append(meta.length() > 0 ? " · " : "").append("with ").append(who);
                v.setTextViewText(META[row], meta.toString());
                v.setTextColor(META[row], meta.indexOf("Late") == 0 ? 0xFFFFC0C6 : 0xFFC4B4D1);
                if (t.optInt("waiting", 0) == 1) {
                    v.setTextViewText(BTN[row], "⏳");
                    v.setOnClickPendingIntent(BTN[row], Widgets.openApp(c, null, "wait-" + id + "-" + row));
                } else if (t.optInt("proof", 0) == 1) {
                    v.setTextViewText(BTN[row], "📷");
                    v.setOnClickPendingIntent(BTN[row], Widgets.openApp(c, tid, "handin-" + id + "-" + row));
                } else {
                    v.setTextViewText(BTN[row], tid.equals(arm) ? "Sure? ✓" : "✓");
                    v.setOnClickPendingIntent(BTN[row], Widgets.broadcast(c, Widgets.ACTION_DONE, id, "done/" + row, new Intent().putExtra(Widgets.EXTRA_TASK, tid)));
                }
                v.setOnClickPendingIntent(ROW[row], Widgets.openApp(c, null, "row-" + id + "-" + row));
                row++;
            }
            for (int r = row; r < ROWS; r++) v.setViewVisibility(ROW[r], View.GONE);
            left += Math.max(0, d.optInt("more", 0));
            boolean empty = row == 0;
            v.setViewVisibility(R.id.w_empty, empty ? View.VISIBLE : View.GONE);
            if (empty) v.setTextViewText(R.id.w_empty, ready ? "Nothing to do right now. Good pup! 🐾" : "Open Pup Tracker once to set up this widget.");
            v.setTextViewText(R.id.w_head, "🐾 Up next" + (left > 0 ? "  ·  " + left + " more" : ""));
            String status = !finishing.isEmpty() ? "Finishing…" : !arm.isEmpty() ? "Tap ✓ again to finish it" : result;
            v.setViewVisibility(R.id.w_status, status.isEmpty() ? View.GONE : View.VISIBLE);
            v.setTextViewText(R.id.w_status, status);
            m.updateAppWidget(id, v);
        }
    }
}
