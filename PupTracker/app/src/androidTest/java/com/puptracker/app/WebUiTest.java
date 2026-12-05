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
        eval("AndroidBridge.unpair(); localStorage.clear(); localStorage.setItem('pup_asked_notifications','1'); location.reload(); true");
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

    @Test public void tabsSwitchAndBackReturnsToTasks() {
        for (String tab : new String[]{"rewards", "connect", "agreements", "history", "together", "settings"}) {
            click("#tab-" + tab);
            js("return !document.getElementById('" + tab + "').hidden && document.getElementById('tasks').hidden;");
        }
        js("return PupApp.handleBack() === true && !document.getElementById('tasks').hidden;");
        js("return PupApp.handleBack() === false;");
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
        click("#tab-together");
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

    @Test public void syncStatusIsAvailableAndUnpaired() {
        js("const s = JSON.parse(AndroidBridge.getSyncStatus()); return s.paired === false && Array.isArray(s.addresses);");
        js("return AndroidBridge.syncNow('{}') === false;"); // not paired: nothing is sent
    }
}
