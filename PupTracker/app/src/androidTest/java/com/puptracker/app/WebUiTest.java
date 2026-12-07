package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End-to-end tests of the bundled web UI inside the real WebView. The page's Content Security Policy
 * forbids eval (which Espresso-Web relies on), so the tests drive the page through
 * WebView.evaluateJavascript, the same channel the app itself uses.
 */
@RunWith(AndroidJUnit4.class)
public class WebUiTest {
    private ActivityScenario<MainActivity> scenario;

    @Before public void launchClean() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().getUiAutomation()
                    .grantRuntimePermission("com.puptracker.app", Manifest.permission.POST_NOTIFICATIONS);
        }
        scenario = ActivityScenario.launch(MainActivity.class);
        waitForApp();
        // Fresh demo data for each test, and skip the first-run permission prompt.
        // Also drop any pairing left on the device (e.g. from manual testing) so every test starts unpaired.
        LiveAlerts.configure(ApplicationProvider.getApplicationContext(), "{\"on\":false}");
        eval("JSON.parse(AndroidBridge.getSyncStatus()).peers.forEach(p => AndroidBridge.unpair(p.deviceId)); localStorage.clear(); localStorage.setItem('pup_asked_notifications','1'); location.reload(); true");
        SystemClock.sleep(800);
        waitForApp();
    }

    @After public void close() { if (scenario != null) scenario.close(); }

    // ------------------------------------------------------------------ helpers

    /** Evaluate a JS expression in the page and return its JSON-decoded value as a string. */
    private String eval(String expression) {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> out = new AtomicReference<>();
        scenario.onActivity(a -> a.webViewForTest().evaluateJavascript(expression, v -> { out.set(v); done.countDown(); }));
        try { assertTrue("JS timed out: " + expression, done.await(10, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
        try {
            Object v = new JSONTokener(out.get()).nextValue();
            return v == JSONObject.NULL ? "null" : String.valueOf(v);
        } catch (Exception e) { return out.get(); }
    }

    private void waitForApp() {
        for (int i = 0; i < 60; i++) {
            if ("true".equals(eval("!!(window.PupApp && document.querySelector('#greeting'))"))) return;
            SystemClock.sleep(200);
        }
        throw new AssertionError("web app did not start");
    }

    /** Run a function body that must return true. */
    private void js(String body) {
        String r = eval("(function(){ try { " + body + " } catch (e) { return 'error: ' + e.message; } })()");
        assertEquals("JS check failed: " + body, "true", r);
    }

    private static String q(String s) { return JSONObject.quote(s); }

    private void click(String css) {
        js("const el = document.querySelector(" + q(css) + "); if (!el) return 'missing " + css.replace("'", "") + "'; el.click(); return true;");
    }

    private void type(String css, String text) {
        js("const el = document.querySelector(" + q(css) + "); el.focus(); el.value = " + q(text) + ";" +
           "el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); return true;");
    }

    private void expectText(String css, String part) {
        js("const t = document.querySelector(" + q(css) + ").textContent; return t.includes(" + q(part) + ") || ('text was: ' + t);");
    }

    // ------------------------------------------------------------------ tests

    @Test public void appLaunchesWithDashboardAndDemoTasks() {
        expectText("#greeting", "Welcome, Pup!");
        js("return document.querySelectorAll('#task-list .task').length === 3;");
        js("return location.href === 'file:///android_asset/index.html';");
        js("return !!window.AndroidBridge && JSON.parse(AndroidBridge.getInfo()).sdk > 0;");
    }

    /** A tap on the emoji or words inside a pairing card works the first time (it used to need several taps). */
    @Test public void pairingCardsWorkWhenTheTapLandsOnTheirText() {
        click("#tab-settings");
        js("return !!document.querySelector('#far-start strong');");
        js("document.querySelector('#far-start strong').click(); return true;");
        js("return !!document.getElementById('invite-create');");
        js("document.getElementById('pair-back').click(); return !!document.getElementById('far-start');");
        js("document.querySelector('#far-start span').click(); return !!document.getElementById('invite-create');");
    }

    @Test public void tabsSwitchAndBackReturnsToTasks() {
        for (String tab : new String[]{"rewards", "connect", "agreements", "history", "profile", "settings"}) {
            click("#tab-" + tab);
            js("return !document.getElementById('" + tab + "').hidden && document.getElementById('tasks').hidden;");
        }
        // Check-in and Profile: your look and role on Profile; pairing, pausing and the rest in Settings.
        expectText("#tab-connect", "Check-in");
        expectText("#tab-profile", "Profile");
        js("return !!document.querySelector('#profile #display-name') && !!document.querySelector('#profile #avatar-picker') && !!document.querySelector('#profile #role-group');");
        js("return !!document.querySelector('#settings #pair-card') && !!document.querySelector('#settings #pause-toggle') && !document.querySelector('#settings #display-name');");
        js("return PupApp.handleBack() === true && !document.getElementById('tasks').hidden;");
        js("return PupApp.handleBack() === false;");
    }

    @Test public void bottomBarMoreMenuOpensClosesAndShowsWhereYouAre() {
        js("const r = document.querySelector('#bottom-nav').getBoundingClientRect(); return r.bottom >= window.innerHeight - 2 && r.height > 40;");
        click("#tab-more");
        js("return !document.querySelector('#more-menu').hidden && document.querySelector('#tab-more').getAttribute('aria-expanded') === 'true';");
        // Back closes the menu first.
        js("return PupApp.handleBack() === true && document.querySelector('#more-menu').hidden;");
        click("#tab-more");
        click("#tab-settings");
        js("return document.querySelector('#more-menu').hidden && !document.getElementById('settings').hidden && document.querySelector('#tab-more').classList.contains('active');");
        expectText("#more-label", "Settings");
        click("#tab-rewards");
        expectText("#more-label", "More");
        js("return document.querySelector('#tab-rewards').getAttribute('aria-current') === 'page';");
    }

    @Test public void aClickFromThePartnerShowsAndSelfClickIsFreeAlone() {
        // A partner's phone, built with the app's own core, clicks this phone twice with a note.
        eval("(function(){ const me = JSON.parse(localStorage.getItem('pup_state_v2')).deviceId;" +
             "const other = PupCore.createState({ deviceId: 'd-partner', empty: true }); other.profile.name = 'Alex';" +
             "other.partner = { deviceId: me, name: 'Pup', role: 'participant', pairedAt: 1 };" +
             "window.__res = PupCore.sendNote(other, { clicks: 2, text: 'Good pup', emoji: '🐾' }, { now: Date.now(), by: 'd-partner' });" +
             "window.__reply = PupApp.handleSyncRequest(JSON.stringify(PupCore.syncPayload(other, Date.now()))); })(); true");
        js("return window.__res.ok && !window.__reply.startsWith('{\"error');");
        expectText("#toast", "Alex clicked you ×2: Good pup");
        js("return JSON.parse(window.__reply).alerts !== undefined;");
        // On your own, a self-click is free.
        click("#click-self");
        expectText("#toast", "🔔 Click!");
        js("return JSON.parse(localStorage.getItem('pup_state_v2')).ledger.length === 0;");
    }

    @Test public void liveNotificationsKeepThePartnersDataAndNotifyOnce() throws Exception {
        Context ctx = ApplicationProvider.getApplicationContext();
        android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancelAll();
        ctx.getSharedPreferences("pup_live_seen", Context.MODE_PRIVATE).edit().clear().commit();
        LiveAlerts.configure(ctx, "{\"on\":true,\"privacy\":\"detailed\",\"partnerName\":\"Alex\"}");
        LiveAlerts.setSnapshot(ctx, "d-partner", "{\"format\":\"pup-tracker-sync-v3\",\"mine\":true}");
        String payload = "{\"format\":\"pup-tracker-sync-v3\",\"from\":\"d-partner\",\"alerts\":[" +
                "{\"id\":\"n:n-1\",\"at\":1,\"kind\":\"click\",\"title\":\"🔔 Alex clicked you ×2\",\"text\":\"Good pup\"}," +
                "{\"id\":\"rq:q-1\",\"at\":1,\"kind\":\"note\",\"title\":\"💖 Note from Alex\",\"text\":\"Proud of you\"}]}";
        // While the app is closed, the partner gets our snapshot back and their data waits in the inbox.
        assertEquals("{\"format\":\"pup-tracker-sync-v3\",\"mine\":true}", LiveAlerts.receiveInBackground(ctx, "d-partner", payload));
        // Data claiming to be from someone else is refused: it could otherwise land in another relationship.
        try { LiveAlerts.receiveInBackground(ctx, "d-other", payload); throw new AssertionError("accepted from the wrong partner"); }
        catch (java.io.IOException expected) { /* refused */ }
        // Posting is asynchronous: give the system a moment to list both.
        for (int i = 0; i < 30 && partnerNotifications(nm) < 2; i++) SystemClock.sleep(100);
        assertEquals(2, partnerNotifications(nm));
        boolean sawClick = false;
        for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) {
            CharSequence t = n.getNotification().extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
            if (t != null && t.toString().contains("clicked you")) sawClick = true;
        }
        assertTrue(sawClick);
        // The same alerts again are not shown twice.
        nm.cancelAll();
        LiveAlerts.receiveInBackground(ctx, "d-partner", payload);
        SystemClock.sleep(1000);
        assertEquals(0, partnerNotifications(nm));
        org.json.JSONArray inbox = new org.json.JSONArray(LiveAlerts.takeInbox(ctx, null));
        assertEquals(1, inbox.length());
        assertEquals("d-partner", inbox.getJSONObject(0).getString("peer"));
        assertEquals(payload, inbox.getJSONObject(0).getString("payload"));
        assertEquals("[]", LiveAlerts.takeInbox(ctx, null));
        // Turned off: nothing is accepted in the background.
        LiveAlerts.configure(ctx, "{\"on\":false}");
        try { LiveAlerts.receiveInBackground(ctx, "d-partner", payload); throw new AssertionError("accepted while off"); }
        catch (java.io.IOException expected) { /* refused */ }
    }

    private static int partnerNotifications(android.app.NotificationManager nm) {
        int n = 0;
        for (android.service.notification.StatusBarNotification s : nm.getActiveNotifications()) if (s.getId() >= 7200 && s.getId() < 8400) n++;
        return n;
    }

    @Test public void addTaskValidatesThenAdds() {
        click("#add-task-open");
        js("return document.getElementById('task-dialog').open;");
        type("#task-title", "   ");
        click("#save-task");
        expectText("#err-title", "Give the task a name");
        js("return document.getElementById('task-dialog').open;");
        type("#task-title", "<b>Water</b> the plants");
        click("#save-task");
        js("return !document.getElementById('task-dialog').open;");
        expectText("#task-list", "<b>Water</b> the plants"); // shown as text, not markup
        js("return !document.querySelector('#task-list b');");
    }

    @Test public void completeAwardsPointsOnceAndPersistsAcrossRestart() {
        click("#task-list .task-check");
        expectText("#balance-chip", "10 pts");
        click("#done-list .task-check"); // reopen
        expectText("#balance-chip", "0 pts");
        click("#task-list .task-check");
        expectText("#balance-chip", "10 pts");
        scenario.close();
        scenario = ActivityScenario.launch(MainActivity.class);
        waitForApp();
        expectText("#balance-chip", "10 pts");
        js("return document.querySelectorAll('#done-list .task').length === 1;");
    }

    @Test public void editAndDeleteTask() {
        click("#task-list [data-edit]");
        type("#task-title", "Renamed task");
        click("#save-task");
        expectText("#task-list", "Renamed task");
        js("const b = [...document.querySelectorAll('#task-list [data-delete]')].find(x => x.getAttribute('aria-label').includes('Renamed task')); b.click(); return true;");
        js("return document.getElementById('confirm-dialog').open;");
        click("#confirm-ok");
        js("return document.querySelectorAll('#task-list .task').length === 2 && !document.querySelector('#task-list').textContent.includes('Renamed task');");
    }

    @Test public void addingATaskSchedulesANativeReminder() {
        click("#add-task-open");
        type("#task-title", "Reminder check");
        js("const d = new Date(Date.now() + 3 * 3600e3); const p = n => String(n).padStart(2, '0');" +
           "document.getElementById('task-due').value = d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + 'T' + p(d.getHours()) + ':' + p(d.getMinutes()); return true;");
        click("#save-task");
        SystemClock.sleep(500);
        Context c = ApplicationProvider.getApplicationContext();
        SharedPreferences p = c.getSharedPreferences(ReminderScheduler.PREFS, Context.MODE_PRIVATE);
        String set = p.getString("set", "[]");
        String id = eval("JSON.parse(localStorage.getItem('pup_state_v2')).tasks.find(t => t.title === 'Reminder check').id");
        assertTrue("reminder for " + id + " stored: " + set, set.contains(id));
    }

    @Test public void rewardRedemptionNeedsEnoughPoints() {
        click("#tab-rewards");
        js("return [...document.querySelectorAll('[data-redeem]')].every(b => b.disabled);");
        click("#add-reward-open");
        type("#reward-title", "Tiny treat");
        type("#reward-cost", "5");
        click("#save-reward");
        click("#tab-tasks");
        click("#task-list .task-check"); // +10 points
        click("#tab-rewards");
        js("const b = [...document.querySelectorAll('[data-redeem]')].find(x => x.getAttribute('aria-label').includes('Tiny treat')); b.click(); return true;");
        click("#confirm-ok");
        expectText("#reward-balance", "5");
        expectText("#redeem-history", "Tiny treat");
    }

    @Test public void pauseStopsRemindersAndShowsBanner() {
        click("#tab-settings");
        click("#pause-toggle");
        js("return !document.getElementById('pause-banner').hidden && PupCore.computeReminders(JSON.parse(localStorage.getItem('pup_state_v2')), Date.now()).length === 0;");
        click("#pause-resume");
        js("return document.getElementById('pause-banner').hidden;");
    }

    @Test public void redQuickCheckinPausesImmediatelyWithoutADialog() {
        click("[data-quick=red]");
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2'));" +
           "return s.settings.paused === true && s.checkins.length === 1 && s.checkins[0].color === 'red'" +
           " && !document.getElementById('pause-banner').hidden && !document.querySelector('dialog[open]');");
        js("return document.querySelector('[data-quick=red]').getAttribute('aria-pressed') === 'true'" +
           " && !document.querySelector('[data-quick=green]').classList.contains('current');");
        click("#pause-resume");
        js("return JSON.parse(localStorage.getItem('pup_state_v2')).settings.paused === false;");
        // After a later green check-in, green is the highlighted one and red is not.
        click("[data-quick=green]");
        click("#checkin-color input[value=green]");
        click("#checkin-save");
        js("return document.querySelector('[data-quick=green]').classList.contains('current')" +
           " && document.querySelector('[data-quick=red]').getAttribute('aria-pressed') === 'false';");
    }

    @Test public void checkinNoteAndAgreementThroughTheUi() {
        click("[data-quick=yellow]");
        js("return !document.getElementById('connect').hidden && document.querySelector('#checkin-color input[value=yellow]').checked;");
        click("#needs-picker input[value=rest]");
        type("#checkin-note", "<b>tired</b>");
        click("#checkin-save");
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2'));" +
           "return s.checkins.length === 1 && s.checkins[0].needs.join() === 'rest' && s.checkins[0].note === '<b>tired</b>';");
        js("return !document.querySelector('#checkin-people b') && document.getElementById('checkin-people').textContent.includes('<b>tired</b>');");
        type("#note-text", "Proud of you");
        type("#note-points", "7");
        click("#note-send");
        expectText("#balance-chip", "7 pts");
        expectText("#note-list", "Proud of you");
        click("#tab-agreements");
        click("#add-agreement-open");
        click("#save-agreement");
        js("return document.getElementById('agreement-title').getAttribute('aria-invalid') === 'true';");
        type("#agreement-title", "Check in every evening");
        click("#save-agreement");
        js("return document.querySelectorAll('#agreement-groups .agreement').length === 1;");
        expectText("#agreement-groups", "In effect");
    }

    @Test public void receivedConsequenceCanBeAcceptedAndDeclinedAndRedSetsItAside() {
        // Seed a consequence both agreed to and two waiting for this phone's answer. The test phone isn't
        // really paired, so the app drops the partner on load; answering still works, giving does not.
        eval("(function(){ const s = JSON.parse(localStorage.getItem('pup_state_v2')); const me = s.deviceId, p = 'd-partner', now = Date.now();" +
             "s.partner = {deviceId: p, name: 'Sam', role: 'organizer', pairedAt: 1};" +
             "s.ledger.push({id: 'l-seed', type: 'adjust', points: 20, at: now - 5000, by: p, for: me, title: 'seed'});" +
             "s.agreements.push({id: 'g-c', kind: 'consequence', title: 'Early night', details: '', reviewOn: '', points: 5, createdAt: now - 4000, createdBy: p, updatedAt: now - 4000, updatedBy: p, deleted: false," +
             "  consents: {[p]: {v: now - 4000, yes: true, at: now - 4000}, [me]: {v: now - 4000, yes: true, at: now - 3000}}});" +
             "s.consequences = [{id: 'q-1', at: now - 2000, by: p, to: me, agreementId: 'g-c', title: 'Early night', details: '', points: 5, reason: '<i>late</i>', status: 'pending', updatedAt: now - 2000, updatedBy: p, deleted: false}," +
             "  {id: 'q-2', at: now - 1000, by: p, to: me, agreementId: 'g-c', title: 'Early night', details: '', points: 5, reason: '', status: 'pending', updatedAt: now - 1000, updatedBy: p, deleted: false}];" +
             "localStorage.setItem('pup_state_v2', JSON.stringify(s)); location.reload(); return true; })()");
        SystemClock.sleep(800);
        waitForApp();
        expectText("#balance-chip", "20 pts");
        click("#tab-agreements");
        js("return !document.getElementById('consequence-panel').hidden && !document.querySelector('#consequence-list i');");
        expectText("#consequence-list", "<i>late</i>");
        click("[data-consequence='q-1'][data-act=accept]");
        SystemClock.sleep(200);
        js("return document.getElementById('confirm-dialog').open;");
        click("#confirm-ok");
        SystemClock.sleep(200);
        expectText("#balance-chip", "15 pts");
        click("[data-consequence='q-1'][data-act=decline]");
        expectText("#balance-chip", "20 pts");
        expectText("#consequence-list", "Declined");
        js("return !document.querySelector('[data-give-consequence]');"); // not paired: nothing can be given
        click("[data-consequence='q-2'][data-act=accept]");
        SystemClock.sleep(200);
        click("#confirm-ok");
        SystemClock.sleep(200);
        expectText("#balance-chip", "15 pts");
        // Red sets aside everything open for this person, with no dialog, and gives the points back.
        click("[data-quick=red]");
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2')); return s.settings.paused === true && s.consequences.every((x) => x.status === 'declined');");
        expectText("#balance-chip", "20 pts");
    }

    @Test public void invalidBackupIsRejectedWithoutChanges() {
        js("window.__before = localStorage.getItem('pup_state_v2'); return true;");
        js("PupApp.onNative('fileOpened', {ok: true, content: 'not json'}); return true;");
        SystemClock.sleep(200);
        js("return document.getElementById('confirm-dialog').open && document.getElementById('confirm-title').textContent.includes(\"Couldn't import\");");
        click("#confirm-ok");
        js("return localStorage.getItem('pup_state_v2') === window.__before;");
    }

    @Test public void validBackupImportsAfterConfirmation() {
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2')); s.profile.name = 'Biscuit'; " +
           "window.__backup = JSON.stringify(PupCore.serializeBackup(s, Date.now())); return true;");
        js("PupApp.onNative('fileOpened', {ok: true, content: window.__backup}); return true;");
        SystemClock.sleep(200);
        click("#confirm-ok");
        expectText("#greeting", "Biscuit");
    }

    @Test public void pageCannotReachTheNetwork() {
        js("window.__net = 'pending'; fetch('https://example.com/').then(() => window.__net = 'reached').catch(() => window.__net = 'blocked'); return true;");
        for (int i = 0; i < 25; i++) {
            if ("blocked".equals(eval("window.__net"))) return;
            SystemClock.sleep(200);
        }
        throw new AssertionError("network request was not blocked: " + eval("window.__net"));
    }

    @Test public void clickerRecordingLoadsFromTheBundledAssets() {
        // The page's CSP and the asset-only WebView must both allow the bundled MP3.
        eval("window.__clk = 'pending'; const a = new Audio('sounds/clicker.mp3');" +
             "a.onloadedmetadata = () => { window.__clk = 'ok:' + a.duration; }; a.onerror = () => { window.__clk = 'error'; }; a.load(); true");
        for (int i = 0; i < 25; i++) {
            String v = eval("window.__clk");
            if (v.startsWith("ok:") && Double.parseDouble(v.substring(3)) > 0.1) return;
            if ("error".equals(v)) break;
            SystemClock.sleep(200);
        }
        throw new AssertionError("clicker.mp3 did not load: " + eval("window.__clk"));
    }

    @Test public void photoIsCroppedToASmallUprightSquare() throws Exception {
        // A tall picture, as a phone photo would be: the crop must be square, 160 px, and small enough to sync.
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.graphics.Bitmap tall = android.graphics.Bitmap.createBitmap(900, 1600, android.graphics.Bitmap.Config.ARGB_8888);
        tall.eraseColor(0xFF3366CC);
        java.io.File file = new java.io.File(ctx.getCacheDir(), "photo-test.png");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) { tall.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out); }
        String url = PhotoCrop.toDataUrl(ctx.getContentResolver(), android.net.Uri.fromFile(file));
        assertTrue(file.delete());
        assertTrue(url.startsWith("data:image/jpeg;base64,"));
        assertTrue("too large: " + url.length(), url.length() <= PhotoCrop.MAX_DATA_URL);
        byte[] jpeg = android.util.Base64.decode(url.substring(url.indexOf(',') + 1), android.util.Base64.DEFAULT);
        android.graphics.Bitmap back = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        assertEquals(160, back.getWidth());
        assertEquals(160, back.getHeight());
        assertEquals(16, PhotoCrop.sampleSize(4000, 3000)); // short side 3000 / 16 = 187, still at least 160
        assertEquals(1, PhotoCrop.sampleSize(200, 200));

        // The picked photo shows as the avatar on the home and settings screens, and can be removed.
        eval("PupApp.onNative('photoPicked', {ok: true, dataUrl: " + JSONObject.quote(url) + "}); true");
        SystemClock.sleep(400);
        js("const img = document.querySelector('#hero-avatar img.avatar-photo');" +
           "return !!img && img.complete && img.naturalWidth === 160 && !!document.querySelector('#settings-avatar img') && !document.querySelector('#photo-remove').hidden;");
        js("return JSON.parse(localStorage.getItem('pup_state_v2')).profile.photo.length > 100;");
        // A photo that isn't small image data is refused.
        eval("PupApp.onNative('photoPicked', {ok: true, dataUrl: 'https://example.com/x.jpg'}); true");
        js("return JSON.parse(localStorage.getItem('pup_state_v2')).profile.photo.startsWith('data:image/jpeg');");
        eval("document.querySelector('#tab-profile').click(); document.querySelector('#photo-remove').click(); true");
        SystemClock.sleep(300);
        eval("document.querySelector('#confirm-ok').click(); true");
        SystemClock.sleep(300);
        js("return !document.querySelector('#hero-avatar img') && document.querySelector('#photo-remove').hidden;");
    }

    @Test public void aMissedTaskLocksCostsTheAgreedPointsAndCanBeForgiven() {
        // On your own: agree with yourself that a missed task costs 2 points, then let a task's deadline pass.
        eval("(function(){ const s = JSON.parse(localStorage.getItem('pup_state_v2')); const me = s.deviceId, now = Date.now();" +
             "PupCore.saveAgreement(s, null, {kind: 'missed', title: 'Keep me honest', points: 2}, {now: now - 600000, by: me});" +
             "PupCore.addTask(s, {title: 'Stretch', due: PupCore.formatLocal(new Date(now - 180000)), points: 4, repeat: {freq: 'none'}}, {now: now - 500000, by: me});" +
             "s.ledger.push({id: 'l-seed', type: 'adjust', points: 5, at: now - 400000, by: me, title: 'seed'});" +
             "localStorage.setItem('pup_state_v2', JSON.stringify(s)); location.reload(); return true; })()");
        SystemClock.sleep(800);
        waitForApp();
        js("return !document.getElementById('missed-section').hidden;");
        expectText("#missed-list", "Stretch");
        expectText("#missed-list", "−2 pts");
        expectText("#balance-chip", "3 pts");
        js("return ![...document.querySelectorAll('#task-list .task-title')].some(x => x.textContent.includes('Stretch'));");
        click("[data-forgive]");
        SystemClock.sleep(200);
        click("#confirm-ok");
        SystemClock.sleep(300);
        expectText("#balance-chip", "5 pts");
        expectText("#task-list", "Stretch");
        js("return document.getElementById('missed-section').hidden;");
        // The countdown is the default reminder setting.
        js("return document.querySelector('#lead-select').value === 'countdown';");
    }

    @Test public void aTaskThatNeedsProofIsHandedInWithAPhotoAndARecording() throws Exception {
        // Real files in the app's private proof folder, as the camera and the recorder would leave them.
        Context c = ApplicationProvider.getApplicationContext();
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(40, 30, android.graphics.Bitmap.Config.ARGB_8888);
        bmp.eraseColor(0xFF88CC99);
        java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, jpeg);
        com.puptracker.app.sync.ProofFiles files = com.puptracker.app.sync.LanSync.proofFiles(c);
        files.write("ph-uitest000001", jpeg.toByteArray());
        byte[] m4a = new byte[64]; m4a[4] = 'f'; m4a[5] = 't'; m4a[6] = 'y'; m4a[7] = 'p';
        files.write("au-uitest000001", m4a);
        // The bridge hands photos to the page as data: URLs and says what's missing.
        js("return AndroidBridge.mediaUrl('ph-uitest000001').startsWith('data:image/jpeg;base64,') && AndroidBridge.mediaUrl('../x') === '';");
        js("return AndroidBridge.missingMedia(JSON.stringify(['ph-uitest000001', 'ph-notherexxx01'])) === '[\"ph-notherexxx01\"]';");

        eval("(function(){ const s = JSON.parse(localStorage.getItem('pup_state_v2')); const me = s.deviceId, now = Date.now();" +
             "PupCore.addTask(s, {title: 'Tidy the desk', due: PupCore.formatLocal(new Date(now + 3600000)), points: 6, repeat: {freq: 'none'}, proof: {photos: 1, voice: true}}, {now: now - 1000, by: me});" +
             "localStorage.setItem('pup_state_v2', JSON.stringify(s)); location.reload(); return true; })()");
        SystemClock.sleep(800);
        waitForApp();
        expectText("#task-list", "a photo + a voice recording");
        js("return !!document.querySelector('#task-list [data-handin]') ;");
        // Ticking isn't possible; the 📸 button opens the hand-in, which waits for everything asked for.
        click("#task-list button[data-handin]");
        SystemClock.sleep(300);
        js("return document.querySelector('#handin-dialog').open && document.querySelector('#handin-submit').disabled;");
        expectText("#handin-needs", "a photo + a voice recording");
        eval("PupApp.onNative('proofPhoto', {ok: true, id: 'ph-uitest000001'}); true");
        SystemClock.sleep(200);
        js("const i = document.querySelector('#handin-photos img'); return !!i && i.src.startsWith('data:image/jpeg') && document.querySelector('#handin-submit').disabled;");
        eval("PupApp.onNative('proofAudio', {ok: true, id: 'au-uitest000001', ms: 4000}); true");
        SystemClock.sleep(200);
        js("return !!document.querySelector('#handin-voice audio') && !document.querySelector('#handin-submit').disabled;");
        type("#handin-note", "Done!");
        click("#handin-submit");
        SystemClock.sleep(400);
        // On your own, handing it in completes the task.
        js("return !document.querySelector('#handin-dialog').open;");
        expectText("#done-list", "Tidy the desk");
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2')); const x = s.submissions[0];" +
           "return s.submissions.length === 1 && x.status === 'approved' && x.photos[0] === 'ph-uitest000001' && x.audio === 'au-uitest000001' && x.note === 'Done!';");
        // The files stay (they're referenced); a stray old one would be pruned.
        assertTrue(files.has("ph-uitest000001"));
        assertTrue(files.has("au-uitest000001"));
    }

    @Test public void theCameraCanOnlyWriteTheOneCaptureFile() throws Exception {
        Context c = ApplicationProvider.getApplicationContext();
        android.content.ContentResolver cr = c.getContentResolver();
        try (android.os.ParcelFileDescriptor fd = cr.openFileDescriptor(CaptureProvider.shotUri(c), "w")) {
            assertTrue(fd != null);
        }
        boolean refused = false;
        try { cr.openFileDescriptor(android.net.Uri.parse("content://" + c.getPackageName() + ".capture/../shared_prefs/x.xml"), "r"); }
        catch (java.io.FileNotFoundException | SecurityException e) { refused = true; }
        assertTrue("only shot.jpg is served", refused);
        CaptureProvider.shotFile(c).delete();
    }

    @Test public void aPhoneThatIsNotReallyPairedGoesBackToJustMe() {
        // Saved data says this phone is a locked pup, but Android has no pairing: the app drops the
        // partner and the lock on load, and the role picker is back to "Just me" and usable.
        eval("(function(){ const s = JSON.parse(localStorage.getItem('pup_state_v2')); const me = s.deviceId;" +
             "s.profile.role = 'participant'; s.partner = {deviceId: 'd-partner', name: 'Sam', role: 'organizer', pairedAt: 1, lock: {owner: 'd-partner', pup: me, at: 1}};" +
             "localStorage.setItem('pup_state_v2', JSON.stringify(s)); location.reload(); return true; })()");
        SystemClock.sleep(800);
        waitForApp();
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2')); return s.partner === null && s.profile.role === 'solo';");
        eval("document.querySelector('#tab-more').click(); document.querySelector('#tab-profile').click(); true");
        SystemClock.sleep(300);
        js("const r = document.querySelector('#role-group input[value=solo]'); return r.checked && !r.disabled && document.querySelector('#role-lock').hidden;");
    }

    @Test public void ownersGetOwnerLooksARingAndABadge() {
        eval("document.querySelector('#tab-profile').click(); const r = document.querySelector('#role-group input[value=organizer]');" +
             "r.checked = true; r.dispatchEvent(new Event('change', {bubbles: true})); true");
        SystemClock.sleep(300);
        // The untouched starting pup avatar becomes a crown, drawn with a ring instead of a collar.
        js("const h = document.querySelector('#hero-avatar'); return h.textContent.includes('👑') && h.dataset.frame === 'ring' && !h.querySelector('.collar');");
        // Owner looks are listed first on an owner's phone.
        js("return document.querySelector('#avatar-picker input').value === '👑' && document.querySelector('#collar-label').textContent === 'Ring color';");
        eval("const b = document.querySelector('#badge-picker input[value=\"🗝️\"]'); b.checked = true; b.dispatchEvent(new Event('change', {bubbles: true}));" +
             "const s = document.querySelector('#collar-select'); s.value = 'black'; s.dispatchEvent(new Event('change')); true");
        SystemClock.sleep(300);
        js("const h = document.querySelector('#hero-avatar'); return h.querySelector('.avatar-badge').textContent === '🗝️' && h.dataset.collar === 'black';");
        js("const p = JSON.parse(localStorage.getItem('pup_state_v2')).profile; return p.badge === '🗝️' && p.collar === 'black' && p.avatar === '👑';");
    }

    @Test public void routinesGoalsAndLettersWorkThroughTheUi() throws Exception {
        // A routine due later today: its steps show on its card, and the phone gets one reminder for the routine.
        click("#add-routine-open");
        type("#routine-title", "Evening");
        js("document.querySelector('#routine-by').value = '23:58'; const rows = document.querySelectorAll('#routine-steps .step-title');" +
           "rows[0].value = 'Brush teeth'; rows[1].value = 'Affirmation'; document.querySelectorAll('#routine-steps .step-proof')[1].value = 'v'; return true;");
        click("#save-routine");
        SystemClock.sleep(400);
        js("return document.querySelectorAll('#routine-list .task').length === 2 && document.querySelectorAll('#task-list .task').length === 3;");
        Context c = ApplicationProvider.getApplicationContext();
        SharedPreferences p = c.getSharedPreferences(ReminderScheduler.PREFS, Context.MODE_PRIVATE);
        org.json.JSONArray set = new org.json.JSONArray(p.getString("set", "[]"));
        boolean group = false;
        for (int i = 0; i < set.length(); i++) {
            JSONObject r = set.getJSONObject(i);
            if (r.getString("task").startsWith("rt-")) { group = true; assertTrue("no Done button for a routine", r.optBoolean("proof")); }
        }
        // (Only when the time is still ahead today.)
        if (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) < 23) assertTrue("routine reminder in " + set, group);
        eval("document.querySelector('#routine-list .task-check').click(); true");
        SystemClock.sleep(400);
        expectText("#routine-list", "1/2 today");

        // A training goal: marking a stage gives its points.
        click("#tab-history");
        click("#add-goal-open");
        type("#goal-title", "Sit");
        type("#goal-stages", "Sit once" + (char) 10 + "Sit for a minute");
        type("#goal-points", "7");
        click("#save-goal");
        click("[data-mark-stage]");
        expectText("#goal-list", "1 of 2 stages");
        js("const s = JSON.parse(localStorage.getItem('pup_state_v2')); return s.ledger.some(e => e.type === 'adjust' && e.points === 7);");

        // A sealed letter: hidden until its time, with a reminder (without buttons) for when it opens.
        click("#tab-connect");
        click("#add-letter-open");
        type("#letter-body", "See you soon");
        click("#save-letter");
        SystemClock.sleep(400);
        js("const t = document.querySelector('#letter-list').textContent; return t.includes('sealed until') && !t.includes('See you soon') || t;");
        set = new org.json.JSONArray(p.getString("set", "[]"));
        boolean letter = false;
        for (int i = 0; i < set.length(); i++) {
            JSONObject r = set.getJSONObject(i);
            if (r.getString("id").startsWith("lt-")) { letter = true; assertEquals("info", r.optString("kind")); }
        }
        assertTrue("letter reminder in " + set, letter);
    }

    @Test public void syncStatusIsAvailableAndUnpaired() {
        js("const s = JSON.parse(AndroidBridge.getSyncStatus()); return s.paired === false && Array.isArray(s.addresses);");
        js("return AndroidBridge.syncNow('nobody', '{}') === false;"); // not paired: nothing is sent
    }
}
