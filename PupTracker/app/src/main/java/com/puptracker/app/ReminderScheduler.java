package com.puptracker.app;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Owns every alarm the app schedules. The web app sends the complete desired reminder set after each
 * change; this class cancels anything no longer wanted, (re)schedules the rest and persists the set so
 * {@link BootReceiver} can restore it after a reboot or app update.
 *
 * Alarm identity is the intent data URI (puptracker://reminder/&lt;taskId&gt;), so a task's alarm is
 * always replaced, never duplicated, and different tasks can never collide.
 */
public final class ReminderScheduler {
    static final String PREFS = "pup_reminders";
    private static final String KEY_SET = "set";
    private static final String KEY_SNOOZES = "snoozes";
    private static final String KEY_SHOWN = "shown";
    private static final String KEY_PENDING = "pending_actions";
    static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    static final int MAX_REMINDERS = 200;
    static final long MAX_AHEAD_MS = 400L * 24 * 3600 * 1000;
    static final long SNOOZE_MS = 15 * 60 * 1000;

    private ReminderScheduler() {}

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONArray readArray(SharedPreferences p, String key) {
        try { return new JSONArray(p.getString(key, "[]")); } catch (JSONException e) { return new JSONArray(); }
    }

    /** Validate one reminder from the web layer; returns null when unusable. */
    static JSONObject clean(JSONObject r, long now) {
        if (r == null) return null;
        String id = r.optString("id", "");
        long at = r.optLong("at", 0);
        if (!ID.matcher(id).matches() || at <= now || at > now + MAX_AHEAD_MS) return null;
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("at", at);
            o.put("title", trim(r.optString("title", "Pup Tracker"), 80));
            o.put("text", trim(r.optString("text", "You have a task due"), 160));
            return o;
        } catch (JSONException e) { return null; }
    }

    static String trim(String s, int max) {
        s = s == null ? "" : s.replaceAll("[\\p{Cntrl}]", " ").trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** Replace the whole reminder set. activeTaskIds = tasks still open (others lose notifications/snoozes). */
    public static synchronized void replaceAll(Context c, JSONArray incoming, Set<String> activeTaskIds) {
        long now = System.currentTimeMillis();
        SharedPreferences p = prefs(c);
        JSONArray old = readArray(p, KEY_SET);
        JSONArray next = new JSONArray();
        Set<String> nextIds = new HashSet<>();
        for (int i = 0; i < incoming.length() && next.length() < MAX_REMINDERS; i++) {
            JSONObject r = clean(incoming.optJSONObject(i), now);
            if (r == null || !nextIds.add(r.optString("id"))) continue;
            next.put(r);
        }
        for (int i = 0; i < old.length(); i++) {
            String id = old.optJSONObject(i) == null ? "" : old.optJSONObject(i).optString("id");
            if (!nextIds.contains(id)) cancelAlarm(c, "reminder", id);
        }
        for (int i = 0; i < next.length(); i++) schedule(c, "reminder", next.optJSONObject(i));
        p.edit().putString(KEY_SET, next.toString()).apply();

        if (activeTaskIds != null) {
            // Task completed or removed: drop its visible notification and any snooze.
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            JSONArray shown = readArray(p, KEY_SHOWN), keepShown = new JSONArray();
            for (int i = 0; i < shown.length(); i++) {
                String id = shown.optString(i);
                if (activeTaskIds.contains(id)) keepShown.put(id); else if (nm != null) nm.cancel(notificationId(id));
            }
            JSONArray snoozes = readArray(p, KEY_SNOOZES), keepSnoozes = new JSONArray();
            for (int i = 0; i < snoozes.length(); i++) {
                JSONObject s = snoozes.optJSONObject(i);
                if (s == null) continue;
                if (activeTaskIds.contains(s.optString("id")) && s.optLong("at") > now) keepSnoozes.put(s);
                else cancelAlarm(c, "snooze", s.optString("id"));
            }
            p.edit().putString(KEY_SHOWN, keepShown.toString()).putString(KEY_SNOOZES, keepSnoozes.toString()).apply();
        }
    }

    /** After boot / app update: alarms were wiped by the system, so schedule the stored ones again. */
    public static synchronized void rescheduleAll(Context c) {
        long now = System.currentTimeMillis();
        SharedPreferences p = prefs(c);
        for (String key : new String[]{KEY_SET, KEY_SNOOZES}) {
            JSONArray arr = readArray(p, key), keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = clean(arr.optJSONObject(i), now);
                if (r == null) continue;
                keep.put(r);
                schedule(c, KEY_SET.equals(key) ? "reminder" : "snooze", r);
            }
            p.edit().putString(key, keep.toString()).apply();
        }
    }

    public static synchronized void snooze(Context c, String id, String title, String text) {
        if (!ID.matcher(id).matches()) return;
        try {
            JSONObject r = new JSONObject();
            r.put("id", id); r.put("at", System.currentTimeMillis() + SNOOZE_MS);
            r.put("title", trim(title, 80)); r.put("text", trim(text, 160));
            SharedPreferences p = prefs(c);
            JSONArray snoozes = readArray(p, KEY_SNOOZES), keep = new JSONArray();
            for (int i = 0; i < snoozes.length(); i++) {
                JSONObject s = snoozes.optJSONObject(i);
                if (s != null && !id.equals(s.optString("id"))) keep.put(s);
            }
            keep.put(r);
            p.edit().putString(KEY_SNOOZES, keep.toString()).apply();
            schedule(c, "snooze", r);
        } catch (JSONException ignored) { }
    }

    /** Called when a reminder fires: it is no longer pending, and it is now visible. */
    static synchronized void markFired(Context c, String kind, String id) {
        SharedPreferences p = prefs(c);
        String key = "snooze".equals(kind) ? KEY_SNOOZES : KEY_SET;
        JSONArray arr = readArray(p, key), keep = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r != null && !id.equals(r.optString("id"))) keep.put(r);
        }
        JSONArray shown = readArray(p, KEY_SHOWN);
        boolean present = false;
        for (int i = 0; i < shown.length(); i++) if (id.equals(shown.optString(i))) present = true;
        if (!present && shown.length() < 500) shown.put(id);
        p.edit().putString(key, keep.toString()).putString(KEY_SHOWN, shown.toString()).apply();
    }

    static synchronized void queueAction(Context c, String type, String id) {
        try {
            SharedPreferences p = prefs(c);
            JSONArray arr = readArray(p, KEY_PENDING);
            if (arr.length() >= 100) return;
            JSONObject a = new JSONObject();
            a.put("type", type); a.put("taskId", id); a.put("at", System.currentTimeMillis());
            arr.put(a);
            p.edit().putString(KEY_PENDING, arr.toString()).apply();
        } catch (JSONException ignored) { }
    }

    static synchronized String takeActions(Context c) {
        SharedPreferences p = prefs(c);
        String s = readArray(p, KEY_PENDING).toString();
        p.edit().remove(KEY_PENDING).apply();
        return s;
    }

    static int notificationId(String taskId) { return ("task:" + taskId).hashCode(); }

    static Uri uri(String kind, String id) { return Uri.parse("puptracker://" + kind + "/" + id); }

    private static PendingIntent pending(Context c, String kind, JSONObject r, int extraFlags) {
        Intent i = new Intent(c, ReminderReceiver.class)
                .setData(uri(kind, r.optString("id")))
                .putExtra("kind", kind)
                .putExtra("taskId", r.optString("id"))
                .putExtra("title", r.optString("title"))
                .putExtra("text", r.optString("text"));
        return PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_IMMUTABLE | extraFlags);
    }

    private static void schedule(Context c, String kind, JSONObject r) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        // Inexact but Doze-friendly: Android may batch it by a few minutes. Exact alarms would need the
        // SCHEDULE_EXACT_ALARM special permission, which a routine reminder does not justify.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.optLong("at"), pending(c, kind, r, PendingIntent.FLAG_UPDATE_CURRENT));
    }

    private static void cancelAlarm(Context c, String kind, String id) {
        Intent i = new Intent(c, ReminderReceiver.class).setData(uri(kind, id));
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_NO_CREATE);
        if (pi == null) return;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(pi);
        pi.cancel();
    }
}
