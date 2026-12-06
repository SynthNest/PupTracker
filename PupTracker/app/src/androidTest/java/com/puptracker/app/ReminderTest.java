package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Collections;
import java.util.HashSet;

/** Alarm replacement, notification content and reboot restoration. */
@RunWith(AndroidJUnit4.class)
public class ReminderTest {
    private final Context c = ApplicationProvider.getApplicationContext();

    @Before public void setUp() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().getUiAutomation()
                    .grantRuntimePermission(c.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        clear();
    }

    @After public void clear() {
        ReminderScheduler.replaceAll(c, new JSONArray(), new HashSet<>());
        ReminderScheduler.prefs(c).edit().clear().commit();
        ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancelAll();
    }

    private static JSONObject reminder(String id, long at) throws Exception {
        return new JSONObject().put("id", id).put("at", at).put("title", "Pup Tracker").put("text", "You have a task due");
    }

    private PendingIntent existing(String kind, String id) {
        Intent i = new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri(kind, id));
        return PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_NO_CREATE);
    }

    @Test public void replacingTheSetCancelsRemovedAlarmsOnly() throws Exception {
        long t = System.currentTimeMillis() + 3_600_000;
        ReminderScheduler.replaceAll(c, new JSONArray().put(reminder("t-a", t)).put(reminder("t-b", t + 1000)), null);
        assertNotNull(existing("reminder", "t-a"));
        assertNotNull(existing("reminder", "t-b"));
        ReminderScheduler.replaceAll(c, new JSONArray().put(reminder("t-b", t + 5000)), null);
        assertNull("removed task's alarm cancelled", existing("reminder", "t-a"));
        assertNotNull(existing("reminder", "t-b"));
        String stored = ReminderScheduler.prefs(c).getString("set", "");
        assertTrue(stored.contains(String.valueOf(t + 5000)));
        assertFalse(stored.contains("t-a"));
    }

    @Test public void invalidRemindersAreIgnored() throws Exception {
        long now = System.currentTimeMillis();
        JSONArray in = new JSONArray()
                .put(reminder("../evil", now + 60_000))
                .put(reminder("t-past", now - 60_000))
                .put(reminder("t-far", now + 500L * 24 * 3600 * 1000))
                .put(reminder("t-ok", now + 60_000))
                .put(reminder("t-ok", now + 90_000));
        ReminderScheduler.replaceAll(c, in, null);
        JSONArray stored = new JSONArray(ReminderScheduler.prefs(c).getString("set", "[]"));
        assertEquals(1, stored.length());
        assertEquals("t-ok", stored.getJSONObject(0).getString("id"));
    }

    @Test public void bootRestoresFutureRemindersAndDropsPastOnes() throws Exception {
        long now = System.currentTimeMillis();
        JSONArray set = new JSONArray().put(reminder("t-future", now + 3_600_000)).put(reminder("t-gone", now - 1000));
        ReminderScheduler.prefs(c).edit().putString("set", set.toString()).commit();
        assertNull(existing("reminder", "t-future"));
        new BootReceiver().onReceive(c, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNotNull(existing("reminder", "t-future"));
        assertNull(existing("reminder", "t-gone"));
        assertFalse(ReminderScheduler.prefs(c).getString("set", "").contains("t-gone"));
    }

    @Test public void firedReminderShowsAPrivateNotificationWithActions() throws Exception {
        Intent fire = new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri("reminder", "t-n"))
                .putExtra("kind", "reminder").putExtra("taskId", "t-n").putExtra("title", "Pup Tracker").putExtra("text", "You have a task due");
        new ReminderReceiver().onReceive(c, fire);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        StatusBarNotification found = null;
        // notify() is asynchronous: give the notification service a moment to post it.
        for (int attempt = 0; attempt < 50 && found == null; attempt++) {
            for (StatusBarNotification s : nm.getActiveNotifications()) if (s.getId() == ReminderScheduler.notificationId("t-n")) found = s;
            if (found == null) android.os.SystemClock.sleep(100);
        }
        assertNotNull("notification shown", found);
        Notification n = found.getNotification();
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility);
        assertNotNull(n.publicVersion);
        assertEquals(2, n.actions.length);
        if (Build.VERSION.SDK_INT >= 26) assertEquals(ReminderReceiver.CHANNEL_ID, n.getChannelId());
    }

    private StatusBarNotification waitFor(int id) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        for (int attempt = 0; attempt < 50; attempt++) {
            for (StatusBarNotification s : nm.getActiveNotifications()) if (s.getId() == id) return s;
            android.os.SystemClock.sleep(100);
        }
        return null;
    }

    @Test public void countdownStepsShareTheTasksNotificationAndMissedHasNoButtons() throws Exception {
        // "In 30 min" then "in 10 min" for task t-cd: one notification (the task's), updated, and Done ticks the task.
        for (String step : new String[]{"t-cd_30", "t-cd_10"}) {
            new ReminderReceiver().onReceive(c, new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri("reminder", step))
                    .putExtra("kind", "reminder").putExtra("taskId", step).putExtra("task", "t-cd").putExtra("title", "Pup Tracker").putExtra("text", "Due " + step));
        }
        android.os.SystemClock.sleep(500);
        StatusBarNotification n = waitFor(ReminderScheduler.notificationId("t-cd"));
        assertNotNull(n);
        assertNull("no separate notification per step", waitForQuick(ReminderScheduler.notificationId("t-cd_30")));
        assertEquals("Due t-cd_10", n.getNotification().extras.getString(Notification.EXTRA_TEXT));
        assertEquals(2, n.getNotification().actions.length);
        assertTrue(ReminderScheduler.prefs(c).getString("shown", "").contains("\"t-cd\""));
        // The missed notice replaces it, without Done or Snooze.
        new ReminderReceiver().onReceive(c, new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri("reminder", "t-cd_miss"))
                .putExtra("kind", "reminder").putExtra("taskId", "t-cd_miss").putExtra("task", "t-cd").putExtra("reminderKind", "missed").putExtra("title", "Pup Tracker").putExtra("text", "A task was missed"));
        android.os.SystemClock.sleep(500);
        StatusBarNotification m = waitFor(ReminderScheduler.notificationId("t-cd"));
        assertNotNull(m);
        assertEquals("A task was missed", m.getNotification().extras.getString(Notification.EXTRA_TEXT));
        assertTrue(m.getNotification().actions == null || m.getNotification().actions.length == 0);
        // The task's id and kind survive storage.
        JSONObject r = ReminderScheduler.clean(new JSONObject().put("id", "t-x_60").put("task", "t-x").put("kind", "missed").put("at", System.currentTimeMillis() + 60000), System.currentTimeMillis());
        assertEquals("t-x", r.getString("task"));
        assertEquals("missed", r.getString("kind"));
    }

    private StatusBarNotification waitForQuick(int id) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        for (StatusBarNotification s : nm.getActiveNotifications()) if (s.getId() == id) return s;
        return null;
    }

    @Test public void aTaskThatNeedsProofHasNoDoneButton() throws Exception {
        new ReminderReceiver().onReceive(c, new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri("reminder", "t-pf"))
                .putExtra("kind", "reminder").putExtra("taskId", "t-pf").putExtra("task", "t-pf").putExtra("proof", true)
                .putExtra("title", "Pup Tracker").putExtra("text", "Due now"));
        StatusBarNotification n = waitFor(ReminderScheduler.notificationId("t-pf"));
        assertNotNull(n);
        assertEquals("only Snooze", 1, n.getNotification().actions.length);
        JSONObject r = ReminderScheduler.clean(new JSONObject().put("id", "t-pf").put("proof", true).put("at", System.currentTimeMillis() + 60000), System.currentTimeMillis());
        assertTrue(r.getBoolean("proof"));
    }

    @Test public void checkinReminderHasOnlyTheLaterAction() throws Exception {
        Intent fire = new Intent(c, ReminderReceiver.class).setData(ReminderScheduler.uri("reminder", "checkin-20261204"))
                .putExtra("kind", "reminder").putExtra("taskId", "checkin-20261204").putExtra("title", "Pup Tracker").putExtra("text", "Time for a quick check-in");
        new ReminderReceiver().onReceive(c, fire);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        StatusBarNotification found = null;
        for (int attempt = 0; attempt < 50 && found == null; attempt++) {
            for (StatusBarNotification s : nm.getActiveNotifications()) if (s.getId() == ReminderScheduler.notificationId("checkin-20261204")) found = s;
            if (found == null) android.os.SystemClock.sleep(100);
        }
        assertNotNull("notification shown", found);
        assertEquals(1, found.getNotification().actions.length);
    }

    @Test public void doneActionQueuesCompletionAndCompletedTaskLosesNotification() throws Exception {
        new ReminderReceiver().onReceive(c, new Intent(c, ReminderReceiver.class)
                .putExtra("kind", "reminder").putExtra("taskId", "t-d").putExtra("title", "x").putExtra("text", "y"));
        Intent done = new Intent(c, ReminderActionReceiver.class).setAction(ReminderActionReceiver.ACTION_DONE).putExtra("taskId", "t-d");
        new ReminderActionReceiver().onReceive(c, done);
        JSONArray actions = new JSONArray(ReminderScheduler.takeActions(c));
        assertEquals(1, actions.length());
        assertEquals("t-d", actions.getJSONObject(0).getString("taskId"));
        assertEquals("[]", ReminderScheduler.takeActions(c));
    }

    @Test public void wallClockShiftKeepsLocalTimeAcrossZonesAndDst() {
        java.util.TimeZone ny = java.util.TimeZone.getTimeZone("America/New_York");
        java.util.TimeZone la = java.util.TimeZone.getTimeZone("America/Los_Angeles");
        java.util.TimeZone berlin = java.util.TimeZone.getTimeZone("Europe/Berlin");
        long nyEight = 1772802000000L;   // 2026-03-06 08:00 in New York (EST, UTC-5) = 13:00 UTC
        assertEquals(1772812800000L, ReminderScheduler.shiftWallClock(nyEight, ny, la));     // 08:00 in LA = 16:00 UTC
        assertEquals(1772780400000L, ReminderScheduler.shiftWallClock(nyEight, ny, berlin)); // 08:00 in Berlin = 07:00 UTC
        long nyEightSummer = 1773835200000L; // 2026-03-18 08:00 EDT (UTC-4); Berlin is still on winter time (UTC+1)
        assertEquals(1773817200000L, ReminderScheduler.shiftWallClock(nyEightSummer, ny, berlin));
        assertEquals(nyEight, ReminderScheduler.shiftWallClock(nyEight, ny, ny));
    }

    @Test public void timeZoneChangeMovesRemindersToTheSameLocalTime() throws Exception {
        java.util.TimeZone current = java.util.TimeZone.getDefault();
        String other = current.getID().equals("Pacific/Auckland") ? "America/Los_Angeles" : "Pacific/Auckland";
        long at = System.currentTimeMillis() + 3L * 24 * 3600 * 1000;
        // Reminders computed while the phone was in another zone...
        ReminderScheduler.prefs(c).edit().putString("set", new JSONArray().put(reminder("t-tz", at)).toString())
                .putString("tz", other).commit();
        new BootReceiver().onReceive(c, new Intent(Intent.ACTION_TIMEZONE_CHANGED));
        long expected = ReminderScheduler.shiftWallClock(at, java.util.TimeZone.getTimeZone(other), current);
        JSONArray stored = new JSONArray(ReminderScheduler.prefs(c).getString("set", "[]"));
        assertEquals(1, stored.length());
        assertEquals(expected, stored.getJSONObject(0).getLong("at"));
        assertEquals(current.getID(), ReminderScheduler.prefs(c).getString("tz", ""));
        assertNotNull(existing("reminder", "t-tz"));
        // ...and a second broadcast in the same zone changes nothing.
        new BootReceiver().onReceive(c, new Intent(Intent.ACTION_TIMEZONE_CHANGED));
        assertEquals(expected, new JSONArray(ReminderScheduler.prefs(c).getString("set", "[]")).getJSONObject(0).getLong("at"));
    }

    @Test public void exactAlarmsAreUsedWhereAllowedWithoutSpecialPermissionBeforeAndroid12() {
        if (Build.VERSION.SDK_INT < 31) assertTrue(ReminderScheduler.canUseExactAlarms(c));
        // On 12+ it depends on the user's "Alarms & reminders" choice; scheduling must work either way.
        long t = System.currentTimeMillis() + 3_600_000;
        try { ReminderScheduler.replaceAll(c, new JSONArray().put(reminder("t-x", t)), null); }
        catch (Exception e) { throw new AssertionError(e); }
        assertNotNull(existing("reminder", "t-x"));
    }

    @Test public void snoozeSchedulesAndIsCancelledWhenTaskCompletes() throws Exception {
        ReminderScheduler.snooze(c, "t-s", "Pup Tracker", "later", false);
        assertNotNull(existing("snooze", "t-s"));
        ReminderScheduler.replaceAll(c, new JSONArray(), new HashSet<>(Collections.singleton("t-other")));
        assertNull(existing("snooze", "t-s"));
    }
}
