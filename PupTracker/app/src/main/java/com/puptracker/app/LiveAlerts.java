package com.puptracker.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Live notifications: what happens to a partner's sync while the app is closed.
 * <ul>
 *   <li>The partner's data is kept in an inbox file and merged by the web app when it next opens.</li>
 *   <li>The partner gets our last saved copy of the shared data back (the "snapshot"), so their sync
 *       completes normally.</li>
 *   <li>Each alert the partner's app attached (a click, note, request, red check-in...) becomes one
 *       notification. Alert ids are remembered, so nothing is shown twice, including alerts the open app
 *       already showed itself.</li>
 * </ul>
 */
final class LiveAlerts {
    private static final String TAG = "PupLive";
    static final String PREFS = "pup_live";
    private static final String SEEN = "pup_live_seen";
    static final String CH_PARTNER = "partner";
    /**
     * 2.13.4: a new id, because a channel's sound can't be changed once it exists. The old "clicks" channel stored the
     * clicker by resource number, which changed in 2.5.11, so phones that had it played their default sound instead.
     */
    static final String CH_CLICKS = "clicks-2";
    private static final String CH_CLICKS_OLD = "clicks";
    static final String CH_QUIET = "partner_quiet";
    static final String CH_LIVE = "live";
    private static final String INBOX = "live-inbox.json";       // before 2.0: one partner
    private static final String SNAPSHOT = "live-snapshot.json";
    private static final Pattern PEER = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern ALERT_ID = Pattern.compile("^[A-Za-z0-9:_-]{1,160}$");
    private static final Pattern HHMM = Pattern.compile("^([01]\\d|2[0-3]):([0-5]\\d)$");
    private static final long SEEN_TTL_MS = 3L * 24 * 3600 * 1000;
    private static final int CLICK_NOTIFICATION = 7201;
    private static final Object FILES = new Object();

    private LiveAlerts() { }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static boolean isOn(Context c) { return prefs(c).getBoolean("on", false); }

    /** Background checks while Live notifications are off (MailCheckJob, 2.5.9). */
    static boolean checksOn(Context c) { return prefs(c).getBoolean("check", false); }

    /** Whether partners' syncs can be taken while the app is closed (Live notifications, or background checks). */
    static boolean takesInBackground(Context c) { return isOn(c) || checksOn(c); }

    /** From the web app: { on, check, privacy, sound, quietEnabled, quietStart, quietEnd, partnerName }. */
    static void configure(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            String qs = o.optString("quietStart", "22:00"), qe = o.optString("quietEnd", "07:00");
            prefs(c).edit()
                    .putBoolean("on", o.optBoolean("on", false))
                    .putBoolean("check", o.optBoolean("check", false))
                    .putBoolean("detailed", "detailed".equals(o.optString("privacy")))
                    .putBoolean("soundOff", "off".equals(o.optString("sound")))
                    .putBoolean("quietEnabled", o.optBoolean("quietEnabled", false))
                    .putString("quietStart", HHMM.matcher(qs).matches() ? qs : "22:00")
                    .putString("quietEnd", HHMM.matcher(qe).matches() ? qe : "07:00")
                    .putString("partnerName", ReminderScheduler.trim(o.optString("partnerName", ""), 32))
                    .apply();
            if (!o.optBoolean("on", false) && !o.optBoolean("check", false)) dropSnapshots(c, null);
        } catch (JSONException ignored) { }
    }

    private static String snapshotName(String peer) { return "live-snapshot-" + peer + ".json"; }
    private static String inboxName(String peer) { return "live-inbox-" + peer + ".json"; }

    /** Our last saved copy of what we share with one partner, handed back when they sync while the app is closed. */
    static void setSnapshot(Context c, String peer, String json) {
        if (!takesInBackground(c) || peer == null || !PEER.matcher(peer).matches()) return;
        synchronized (FILES) { writeFile(c, snapshotName(peer), json); }
    }

    /** Snapshots of partners no longer in the list (all of them when keep is null). */
    static void dropSnapshots(Context c, java.util.Collection<String> keep) {
        synchronized (FILES) {
            new File(c.getFilesDir(), SNAPSHOT).delete();
            File[] fs = c.getFilesDir().listFiles();
            if (fs == null) return;
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("live-snapshot-") || !n.endsWith(".json")) continue;
                String peer = n.substring("live-snapshot-".length(), n.length() - ".json".length());
                if (keep == null || !keep.contains(peer)) f.delete();
            }
        }
    }

    /**
     * Data partners sent while the app was closed: [{ peer, payload }] (newest per partner), and the inbox is emptied.
     * A pre-2.0 inbox belongs to the only partner there was.
     */
    static String takeInbox(Context c, String onlyPeer) {
        JSONArray out = new JSONArray();
        synchronized (FILES) {
            File legacy = new File(c.getFilesDir(), INBOX);
            String old = readFile(legacy);
            if (old != null && onlyPeer != null) addInbox(out, onlyPeer, old);
            legacy.delete();
            File[] fs = c.getFilesDir().listFiles();
            if (fs != null) for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("live-inbox-") || !n.endsWith(".json")) continue;
                String peer = n.substring("live-inbox-".length(), n.length() - ".json".length());
                String s = readFile(f);
                f.delete();
                if (s != null && PEER.matcher(peer).matches()) addInbox(out, peer, s);
            }
        }
        return out.toString();
    }

    private static void addInbox(JSONArray out, String peer, String payload) {
        try { out.put(new JSONObject().put("peer", peer).put("payload", payload)); } catch (JSONException ignored) { }
    }

    static String receiveInBackground(Context c, String peer, String payloadJson) throws IOException {
        if (!takesInBackground(c)) throw new IOException("not listening");
        if (peer == null || !PEER.matcher(peer).matches()) throw new IOException("bad partner");
        String snapshot;
        synchronized (FILES) { snapshot = readFile(new File(c.getFilesDir(), snapshotName(peer))); }
        if (snapshot == null) throw new IOException("no snapshot yet");
        JSONObject p;
        try { p = new JSONObject(payloadJson); } catch (JSONException e) { throw new IOException("bad payload"); }
        if (!p.optString("format").startsWith("pup-tracker-sync-")) throw new IOException("bad payload");
        // A partner's data is kept only under that partner: it can never land in someone else's relationship.
        if (!peer.equals(p.optString("from"))) throw new IOException("payload from someone else");
        // Each payload carries the partner's whole shared state, so the newest one is all we need to keep.
        synchronized (FILES) { writeFile(c, inboxName(peer), payloadJson); }
        handleAlerts(c, p.optJSONArray("alerts"), true, peer, senderName(p, peer));
        return snapshot;
    }

    /** The sender's own name, as their payload carries it ("" if missing). */
    static String senderName(JSONObject payload, String peer) {
        JSONObject data = payload.optJSONObject("data");
        JSONObject members = data == null ? null : data.optJSONObject("members");
        JSONObject m = members == null ? null : members.optJSONObject(peer);
        return m == null ? "" : ReminderScheduler.trim(m.optString("name", ""), 32);
    }

    /** Remember the alerts in a payload without showing them (the open app announces them itself). */
    static void markSeen(Context c, String payloadJson) {
        if (payloadJson == null || payloadJson.isEmpty()) return;
        try { handleAlerts(c, new JSONObject(payloadJson).optJSONArray("alerts"), false, "", ""); }
        catch (JSONException ignored) { }
    }

    private static void handleAlerts(Context c, JSONArray alerts, boolean show, String peer, String sender) {
        if (alerts == null) return;
        SharedPreferences seen = c.getSharedPreferences(SEEN, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = seen.edit();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ?> e : seen.getAll().entrySet()) {
            Object v = e.getValue();
            if (!(v instanceof Long) || now - (Long) v > SEEN_TTL_MS) ed.remove(e.getKey());
        }
        boolean relay = false;
        for (int i = 0; i < alerts.length() && i < 40; i++) {
            JSONObject a = alerts.optJSONObject(i);
            if (a == null) continue;
            String id = a.optString("id", "");
            if (!ALERT_ID.matcher(id).matches() || seen.contains(id)) continue;
            ed.putLong(id, now);
            String kind = a.optString("kind", "");
            // A member changed something in a group chat this phone runs (2.9): nothing to show, but pass it on now.
            if ("relay".equals(kind)) { relay = true; continue; }
            // Who it's really from: a group message passed on by the group's hub names its writer.
            String from = ReminderScheduler.trim(a.optString("name", ""), 32);
            if (show) post(c, id, kind, ReminderScheduler.trim(a.optString("title", ""), 80), ReminderScheduler.trim(a.optString("text", ""), 160), peer, from.isEmpty() ? sender : from);
        }
        ed.apply();
        if (relay && show) WidgetRunner.wake(c);
    }

    // ----------------------------------------------------------------- notifications

    static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH_PARTNER) == null) {
            NotificationChannel ch = new NotificationChannel(CH_PARTNER, c.getString(R.string.channel_partner), NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(c.getString(R.string.channel_partner_description));
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_CLICKS_OLD) != null) nm.deleteNotificationChannel(CH_CLICKS_OLD);
        if (nm.getNotificationChannel(CH_CLICKS) == null) {
            NotificationChannel ch = new NotificationChannel(CH_CLICKS, c.getString(R.string.channel_clicks), NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(c.getString(R.string.channel_clicks_description));
            ch.setSound(clickerUri(c), new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0, 45, 90, 45});
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_QUIET) == null) {
            NotificationChannel ch = new NotificationChannel(CH_QUIET, c.getString(R.string.channel_quiet), NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(c.getString(R.string.channel_quiet_description));
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_LIVE) == null) {
            NotificationChannel ch = new NotificationChannel(CH_LIVE, c.getString(R.string.channel_live), NotificationManager.IMPORTANCE_MIN);
            ch.setDescription(c.getString(R.string.channel_live_description));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    /** By name, not number: a resource's number can change between versions, its name doesn't (res/raw/keep.xml keeps it). */
    static Uri clickerUri(Context c) { return Uri.parse("android.resource://" + c.getPackageName() + "/raw/clicker"); }

    static boolean canNotify(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled())) return false;
        return Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Remote pairing is waiting for the person to compare the check number. */
    static void pairingCheck(Context c) {
        if (!ReminderReceiver.canNotify(c)) return;
        ensureChannels(c);
        Notification.Builder b = builder(c, CH_PARTNER)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(c.getString(R.string.pair_check_title))
                .setContentText(c.getString(R.string.pair_check_text))
                .setAutoCancel(true)
                .setContentIntent(openApp(c, 3));
        if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(com.puptracker.app.sync.RemotePair.CONFIRM_TIMEOUT_MS);
        Notification n = b.build();
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        try { if (nm != null) nm.notify(7200, n); } catch (SecurityException ignored) { }
    }

    static PendingIntent openApp(Context c, int requestCode) { return openApp(c, requestCode, null, null); }

    static final String EXTRA_OPEN_PEER = "openPeer", EXTRA_OPEN_ALERT = "openAlert";

    /**
     * Opens the app; with a partner and an alert id (2.8.1), on that partner and where the alert can be read (the page
     * decides where from the id: kind notes and check-ins on Check-in, tasks on Tasks, and so on).
     */
    static PendingIntent openApp(Context c, int requestCode, String peer, String alertId) {
        Intent open = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (peer != null && PEER.matcher(peer).matches()) open.putExtra(EXTRA_OPEN_PEER, peer);
        if (alertId != null && ALERT_ID.matcher(alertId).matches()) open.putExtra(EXTRA_OPEN_ALERT, alertId);
        return PendingIntent.getActivity(c, requestCode, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** What a tapped notification asked the page to open: { peer, alert }, or null. Valid values only. */
    static JSONObject openTarget(Intent i) {
        if (i == null) return null;
        String peer = i.getStringExtra(EXTRA_OPEN_PEER), alert = i.getStringExtra(EXTRA_OPEN_ALERT);
        if (peer == null && alert == null) return null;
        try {
            JSONObject o = new JSONObject();
            if (peer != null && PEER.matcher(peer).matches()) o.put("peer", peer);
            if (alert != null && ALERT_ID.matcher(alert).matches()) o.put("alert", alert);
            return o.length() == 0 ? null : o;
        } catch (JSONException e) { return null; }
    }

    @SuppressWarnings("deprecation")
    static Notification.Builder builder(Context c, String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, channel) : new Notification.Builder(c);
    }

    /**
     * The wording of a Private notification (2.13.5): what happened and who, picked here from the alert's kind and id
     * (whose shape the sender's app fixes: "ra:<request>:approved"...), never from what the sender wrote, so the lock
     * screen can't show more than that. The sender's title is only used to choose between two fixed wordings.
     */
    static int privateText(String id, String kind, String title) {
        String t = title == null ? "" : title;
        String status = id.lastIndexOf(':') > id.indexOf(':') ? id.substring(id.lastIndexOf(':') + 1) : "";
        switch (kind == null ? "" : kind) {
            case "click": return R.string.live_generic_clicked;
            case "chat": return R.string.live_generic_chat;
            case "reaction": return R.string.live_generic_reaction;
            case "request": return R.string.live_generic_request;
            case "consequence": return R.string.live_generic_consequence;
            case "deduction": return R.string.live_generic_deduction;
            case "proof": return R.string.live_generic_proof;
            case "agreement": return R.string.live_generic_agreement;
            case "missed": return t.contains("A task was missed") ? R.string.live_generic_missed_mine : R.string.live_generic_missed_theirs;
            case "checkin": return t.startsWith("🔴") ? R.string.live_generic_red : t.startsWith("🟡") ? R.string.live_generic_yellow : R.string.live_generic_checkin;
            case "proof-answer": return "approved".equals(status) ? R.string.live_generic_proof_yes : R.string.live_generic_proof_back;
            case "answer":
                if (id.startsWith("ra:")) return "approved".equals(status) ? R.string.live_generic_request_yes : R.string.live_generic_request_no;
                if (id.startsWith("qa:")) return "accepted".equals(status) ? R.string.live_generic_consequence_accepted
                        : "done".equals(status) ? R.string.live_generic_consequence_done : R.string.live_generic_consequence_declined;
                return R.string.live_generic;
            case "task": return id.startsWith("rt:") ? R.string.live_generic_routine : R.string.live_generic_task;
            // 2.13.6
            case "gift": return R.string.live_generic_gift;
            case "done": return "yours".equals(status) ? R.string.live_generic_done_yours : R.string.live_generic_done_mine;
            case "routine-done": return R.string.live_generic_routine_done;
            case "forgive": return R.string.live_generic_forgive;
            case "reward-used": return R.string.live_generic_reward_used;
            case "self-click": return R.string.live_generic_self_click;
            case "task-edit": return R.string.live_generic_task_edit;
            case "task-removed": return R.string.live_generic_task_removed;
            case "reward-new": return R.string.live_generic_reward_new;
            case "goal-new": return R.string.live_generic_goal_new;
            case "agreement-answer": return "no".equals(status) ? R.string.live_generic_withdrew : R.string.live_generic_agreed;
            case "pause": return "off".equals(status) ? R.string.live_generic_resumed : R.string.live_generic_paused;
            // 2.14: saved rewards
            case "ticket-used": return R.string.live_generic_ticket_used;
            case "ticket-returned": return R.string.live_generic_ticket_returned;
            case "ticket-gift": return R.string.live_generic_ticket_gift;
            case "ticket-saved": return R.string.live_generic_ticket_saved;
            default: break;
        }
        if (id.startsWith("n:")) return R.string.live_generic_note;
        if (id.startsWith("gi:")) return R.string.live_generic_group;
        if (id.startsWith("gb:")) return R.string.live_generic_board;
        if (id.startsWith("gj:")) return R.string.live_generic_joined;
        if (id.startsWith("yd:")) return R.string.live_generic_yellow_answer;
        if (id.startsWith("rb:")) return R.string.live_generic_streak;
        if (id.startsWith("gs:")) return t.startsWith("🏆 Goal reached") ? R.string.live_generic_goal_reached : R.string.live_generic_goal;
        if (id.startsWith("lt:")) return R.string.live_generic_letter;
        if (id.startsWith("lo:")) return R.string.live_generic_letter_opened;
        return R.string.live_generic;
    }

    @SuppressWarnings("deprecation")
    private static void post(Context c, String id, String kind, String title, String text, String peer, String sender) {
        if (!canNotify(c)) return;
        ensureChannels(c);
        SharedPreferences p = prefs(c);
        boolean click = "click".equals(kind);
        boolean urgent = "checkin".equals(kind);  // yellow and red check-ins always make a sound
        boolean quiet = !urgent && inQuietHours(p);
        String channel = quiet ? CH_QUIET : click ? CH_CLICKS : CH_PARTNER;
        String app = c.getString(R.string.app_name);
        String partner = sender != null && !sender.isEmpty() ? sender : p.getString("partnerName", "");
        // Even the private wording says who it's from (2.8.1); only what they wrote stays hidden.
        String who = partner.isEmpty() ? c.getString(R.string.your_partner) : partner;
        String genericText = c.getString(privateText(id, kind, title), who);
        if (genericText.startsWith(c.getString(R.string.your_partner))) genericText = Character.toUpperCase(genericText.charAt(0)) + genericText.substring(1);
        boolean detailed = p.getBoolean("detailed", false);
        String shownTitle = detailed && !title.isEmpty() ? title : app;
        String shownText = detailed ? (text.isEmpty() ? (click ? genericText : "") : text) : genericText;

        // One partner's clicks replace each other (a burst of clicks is one notification); everything else stacks.
        int nid = click ? CLICK_NOTIFICATION + 1 + ((peer == null ? 0 : peer.hashCode()) & 0x3f) : 7300 + (id.hashCode() & 0x3ff);
        Notification publicVersion = builder(c, channel).setSmallIcon(R.drawable.ic_stat_paw)
                .setContentTitle(app).setContentText(genericText).build();
        Notification.Builder nb = builder(c, channel)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setColor(0xFFE6A4EF)
                .setContentTitle(shownTitle)
                .setContentText(shownText)
                .setStyle(new Notification.BigTextStyle().bigText(shownText))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setAutoCancel(true)
                // Their own group, so Android doesn't stack them under the Live notification, whose tap only opens the app.
                .setGroup("partner-alerts")
                .setContentIntent(openApp(c, nid, peer, id));
        if (Build.VERSION.SDK_INT < 26) {
            nb.setPriority(quiet ? Notification.PRIORITY_LOW : Notification.PRIORITY_HIGH);
            if (!quiet) {
                if (click && !p.getBoolean("soundOff", false)) nb.setSound(clickerUri(c)); else if (!click) nb.setDefaults(Notification.DEFAULT_SOUND);
                nb.setVibrate(new long[]{0, 45, 90, 45});
            }
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        try {
            nm.notify(nid, nb.build());
            Set<String> posted = new HashSet<>(p.getStringSet("posted", new HashSet<>()));
            posted.add(String.valueOf(nid));
            p.edit().putStringSet("posted", posted).apply();
        } catch (SecurityException e) { Log.w(TAG, "notify blocked"); }
    }

    /** When the app opens, the partner notifications it would repeat are cleared. */
    static void clearPosted(Context c) {
        SharedPreferences p = prefs(c);
        Set<String> posted = p.getStringSet("posted", null);
        if (posted == null || posted.isEmpty()) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        for (String s : posted) { try { nm.cancel(Integer.parseInt(s)); } catch (NumberFormatException ignored) { } }
        p.edit().remove("posted").apply();
    }

    static boolean inQuietHours(SharedPreferences p) {
        if (!p.getBoolean("quietEnabled", false)) return false;
        int start = minutes(p.getString("quietStart", "22:00")), end = minutes(p.getString("quietEnd", "07:00"));
        Calendar cal = Calendar.getInstance();
        int now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return start == end ? false : start < end ? now >= start && now < end : now >= start || now < end;
    }

    private static int minutes(String hhmm) {
        try { return Integer.parseInt(hhmm.substring(0, 2)) * 60 + Integer.parseInt(hhmm.substring(3, 5)); }
        catch (Exception e) { return 0; }
    }

    // ----------------------------------------------------------------- files

    private static void writeFile(Context c, String name, String content) {
        File dir = c.getFilesDir(), tmp = new File(dir, name + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) { tmp.delete(); return; }
        if (!tmp.renameTo(new File(dir, name))) tmp.delete();
    }

    private static String readFile(File f) {
        if (!f.exists()) return null;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString("UTF-8");
        } catch (IOException e) { return null; }
    }
}
