package com.puptracker.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import com.puptracker.app.sync.LanSync;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Hosts the bundled web app in a locked-down WebView and exposes a small, validated bridge.
 * Only pages from file:///android_asset/ are ever loaded; every other navigation or request is
 * blocked, so the bridge is never reachable from remote content.
 */
public class MainActivity extends Activity {
    static final String ASSET_ROOT = "file:///android_asset/";
    private static final int REQ_NOTIFICATIONS = 41;
    private static final int REQ_SAVE = 51;
    private static final int REQ_OPEN = 52;
    private static final int REQ_PHOTO = 53;
    private static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    private static final Pattern FILE_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,80}\\.json$");

    private static volatile WeakReference<MainActivity> current = new WeakReference<>(null);

    private WebView webView;
    private LanSync lanSync;

    /** The visible app, for routing sync events (null when none). */
    static MainActivity currentActivity() { return current.get(); }

    /** The app in front with its page loaded: partner syncs merge here; otherwise Live notifications handle them. */
    static MainActivity resumedActivity() {
        MainActivity a = current.get();
        return a != null && a.resumed && a.pageTrusted && a.webView != null ? a : null;
    }

    /** For instrumentation tests only. */
    WebView webViewForTest() { return webView; }
    private volatile boolean pageTrusted;
    private volatile boolean resumed;
    private String pendingSave;

    /** Lets receivers nudge the visible app (e.g. "Done" tapped on a notification). */
    static void notifyIfRunning(String event) {
        MainActivity a = current.get();
        if (a != null && a.resumed) a.runOnUiThread(() -> a.sendEvent(event, new JSONObject()));
    }

    // JavaScript is required for the bundled app; only file:///android_asset/ content can ever load.
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        ReminderReceiver.ensureChannel(this);
        lanSync = SyncHub.lanSync(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF17111F);
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF17111F);
        root.addView(webView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        applyInsets(root);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);            // android_asset still works; arbitrary files do not
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setGeolocationEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setBlockNetworkLoads(true);           // local-only app: no network from the page at all
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !request.getUrl().toString().startsWith(ASSET_ROOT);
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith(ASSET_ROOT) || url.startsWith("data:") || url.startsWith("blob:")) return null;
                return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null, new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageTrusted = url != null && url.startsWith(ASSET_ROOT);
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.loadUrl(ASSET_ROOT + "index.html");
    }

    /** Android 15 (target SDK 35) is always edge-to-edge: keep content clear of the system bars and keyboard. */
    @SuppressWarnings("deprecation")
    private void applyInsets(final View root) {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return WindowInsets.CONSUMED;
            });
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        current = new WeakReference<>(this);
        lanSync.onForeground();
        LiveAlerts.clearPosted(this);
        LiveService.sync(this);
        sendEvent("resume", new JSONObject());
    }

    @Override protected void onPause() {
        resumed = false;
        lanSync.onBackground();
        super.onPause();
    }

    @Override protected void onDestroy() {
        // The LanSync itself lives on (SyncHub) so Live notifications can keep listening.
        pageTrusted = false;
        if (webView != null) { webView.removeJavascriptInterface("AndroidBridge"); webView.destroy(); webView = null; }
        if (current.get() == this) current = new WeakReference<>(null);
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (webView == null) { super.onBackPressed(); return; }
        // Let the page close a dialog or return to the Tasks tab first.
        webView.evaluateJavascript("(window.PupApp && PupApp.handleBack()) ? 'yes' : 'no'", value -> {
            if (!"\"yes\"".equals(value)) finish();
        });
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            JSONObject d = new JSONObject();
            try { d.put("granted", grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED); } catch (JSONException ignored) { }
            sendEvent("notificationPermission", d);
        }
    }

    @SuppressWarnings("deprecation")
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = data == null ? null : data.getData();
        JSONObject d = new JSONObject();
        try {
            if (requestCode == REQ_SAVE) {
                String content = pendingSave;
                pendingSave = null;
                boolean ok = false;
                if (resultCode == RESULT_OK && uri != null && content != null) {
                    try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                        if (out != null) { out.write(content.getBytes(StandardCharsets.UTF_8)); ok = true; }
                    } catch (Exception ignored) { }
                }
                d.put("ok", ok);
                sendEvent("fileSaved", d);
            } else if (requestCode == REQ_PHOTO) {
                if (resultCode != RESULT_OK || uri == null) return; // cancelled: nothing to report
                new Thread(() -> {
                    JSONObject r = new JSONObject();
                    try {
                        try {
                            r.put("dataUrl", PhotoCrop.toDataUrl(getContentResolver(), uri));
                            r.put("ok", true);
                        } catch (Exception | OutOfMemoryError e) {
                            r.put("ok", false);
                            r.put("error", "That picture couldn't be read. Try another one.");
                        }
                    } catch (JSONException ignored) { }
                    sendEvent("photoPicked", r);
                }, "photo-crop").start();
            } else if (requestCode == REQ_OPEN) {
                if (resultCode != RESULT_OK || uri == null) { d.put("ok", false); sendEvent("fileOpened", d); return; }
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new java.io.IOException("unreadable");
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[16384];
                    int n;
                    while ((n = in.read(chunk)) > 0) {
                        buf.write(chunk, 0, n);
                        if (buf.size() > MAX_FILE_BYTES) throw new java.io.IOException("too large");
                    }
                    d.put("ok", true);
                    d.put("content", buf.toString("UTF-8"));
                } catch (Exception e) {
                    d.put("ok", false);
                    d.put("error", "That file couldn't be read" + ("too large".equals(e.getMessage()) ? " (it is larger than 10 MB)." : "."));
                }
                sendEvent("fileOpened", d);
            }
        } catch (JSONException ignored) { }
    }

    /** Deliver an event to the page: PupApp.onNative(type, data). */
    void sendEvent(String type, JSONObject data) {
        if (webView == null) return;
        final String js = "window.PupApp && PupApp.onNative(" + JSONObject.quote(type) + "," + data.toString() + ")";
        runOnUiThread(() -> { if (webView != null && pageTrusted) webView.evaluateJavascript(js, null); });
    }

    // ----------------------------------------------------------------- LanSync.Listener

    /** Runs the web app's merge on the UI thread and waits for the merged payload. */
    String mergeInPage(String payloadJson) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();
        final String js = "window.PupApp ? PupApp.handleSyncRequest(" + JSONObject.quote(payloadJson) + ") : null";
        runOnUiThread(() -> {
            if (webView == null || !pageTrusted) { done.countDown(); return; }
            webView.evaluateJavascript(js, value -> {
                try {
                    Object v = new JSONTokener(value).nextValue();
                    if (v instanceof String) result.set((String) v);
                } catch (JSONException ignored) { }
                done.countDown();
            });
        });
        if (!done.await(20, TimeUnit.SECONDS)) throw new java.io.IOException("merge timed out");
        String r = result.get();
        if (r == null || r.startsWith("{\"error\"")) throw new java.io.IOException("merge rejected");
        return r;
    }

    // ----------------------------------------------------------------- notification helpers

    String notificationStatus() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return "denied";
        if (Build.VERSION.SDK_INT < 24) return "granted"; // no per-app switch can be read before Android 7
        android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled() ? "granted" : "denied";
    }

    void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } else {
            JSONObject d = new JSONObject();
            try { d.put("granted", "granted".equals(notificationStatus())); } catch (JSONException ignored) { }
            sendEvent("notificationPermission", d);
        }
    }

    // ----------------------------------------------------------------- JavaScript bridge

    /** Every method validates its input; nothing here trusts the page beyond what the page could do itself. */
    final class Bridge {
        private boolean trusted() { return pageTrusted; }

        @JavascriptInterface public String getInfo() {
            if (!trusted()) return "{}";
            JSONObject o = new JSONObject();
            try {
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("release", Build.VERSION.RELEASE);
                o.put("version", BuildConfig.VERSION_NAME);
                o.put("notifications", notificationStatus());
                o.put("exactAlarms", Build.VERSION.SDK_INT < 31 ? "not-needed" : ReminderScheduler.canUseExactAlarms(MainActivity.this) ? "granted" : "denied");
                o.put("timeZone", java.util.TimeZone.getDefault().getID());
            } catch (JSONException ignored) { }
            return o.toString();
        }

        @JavascriptInterface public void requestNotifications() {
            if (trusted()) runOnUiThread(MainActivity.this::askNotificationPermission);
        }

        @JavascriptInterface public void openNotificationSettings() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i;
                if (Build.VERSION.SDK_INT >= 26) i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                else i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                try { startActivity(i); } catch (ActivityNotFoundException ignored) { }
            });
        }

        /** Android 12+: open the system "Alarms & reminders" page for this app. */
        @JavascriptInterface public void openExactAlarmSettings() {
            if (!trusted() || Build.VERSION.SDK_INT < 31) return;
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + getPackageName()))); }
                catch (ActivityNotFoundException ignored) { }
            });
        }

        /** json = { reminders: [{id, at, title, text}], activeTaskIds: [...] } — replaces all alarms. */
        @JavascriptInterface public void setReminders(String json) {
            if (!trusted() || json == null || json.length() > 1_000_000) return;
            try {
                Object parsed = new JSONTokener(json).nextValue();
                JSONArray reminders;
                Set<String> active = null;
                if (parsed instanceof JSONArray) reminders = (JSONArray) parsed;
                else if (parsed instanceof JSONObject) {
                    JSONObject o = (JSONObject) parsed;
                    reminders = o.optJSONArray("reminders");
                    if (reminders == null) reminders = new JSONArray();
                    JSONArray ids = o.optJSONArray("activeTaskIds");
                    if (ids != null) { active = new HashSet<>(); for (int i = 0; i < ids.length() && i < 10000; i++) active.add(ids.optString(i)); }
                } else return;
                ReminderScheduler.replaceAll(MainActivity.this, reminders, active);
            } catch (JSONException ignored) { }
        }

        @JavascriptInterface public String takePendingActions() {
            return trusted() ? ReminderScheduler.takeActions(MainActivity.this) : "[]";
        }

        @JavascriptInterface public void saveFile(String name, String content) {
            if (!trusted() || name == null || content == null || !FILE_NAME.matcher(name).matches() || content.length() > MAX_FILE_BYTES) return;
            runOnUiThread(() -> {
                pendingSave = content;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json").putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_SAVE); } catch (ActivityNotFoundException e) { pendingSave = null; }
            });
        }

        /** Opens the system photo picker (no storage permission needed); the result arrives as "photoPicked". */
        @JavascriptInterface public void pickPhoto() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i = Build.VERSION.SDK_INT >= 33 ? new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                        : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                try { startActivityForResult(i, REQ_PHOTO); }
                catch (ActivityNotFoundException e) {
                    try { startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), REQ_PHOTO); }
                    catch (ActivityNotFoundException ignored) { }
                }
            });
        }

        // ------------------------------------------------------------- Live notifications

        /** json = { on, privacy, sound, quietEnabled, quietStart, quietEnd, partnerName } */
        @JavascriptInterface public void setLive(String json) {
            if (!trusted() || json == null || json.length() > 4000) return;
            LiveAlerts.configure(MainActivity.this, json);
            runOnUiThread(() -> LiveService.sync(MainActivity.this));
        }

        /** Our shared data as a sync payload, used to answer the partner while the app is closed. */
        @JavascriptInterface public void setSnapshot(String json) {
            if (!trusted() || json == null || json.length() > com.puptracker.app.sync.SyncProtocol.MAX_FRAME / 2) return;
            final String copy = json;
            new Thread(() -> LiveAlerts.setSnapshot(MainActivity.this, copy), "live-snapshot").start();
        }

        @JavascriptInterface public String takeInbox() { return trusted() ? LiveAlerts.takeInbox(MainActivity.this) : ""; }

        @JavascriptInterface public boolean isLiveListening() { return trusted() && lanSync.isListening(); }

        /** Battery settings, so Android doesn't put the listening service to sleep. */
        @JavascriptInterface public void openBatterySettings() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                try { startActivity(i); } catch (ActivityNotFoundException ignored) { }
            });
        }

        @JavascriptInterface public void openFile() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
                try { startActivityForResult(i, REQ_OPEN); } catch (ActivityNotFoundException ignored) { }
            });
        }

        // --- local Wi-Fi pairing & sync ---

        @JavascriptInterface public String getSyncStatus() { return trusted() ? lanSync.status() : "{}"; }

        @JavascriptInterface public String startPairing(String infoJson) {
            return trusted() ? lanSync.startPairing(infoJson) : "{\"error\":\"blocked\"}";
        }

        @JavascriptInterface public void cancelPairing() { if (trusted()) lanSync.cancelPairing(); }

        @JavascriptInterface public void joinPairing(String host, int port, String code, String infoJson) {
            if (trusted()) lanSync.joinPairing(host, port, code, infoJson);
        }

        @JavascriptInterface public void setPeerAddress(String host, int port) { if (trusted()) lanSync.setPeerAddress(host, port); }

        @JavascriptInterface public boolean syncNow(String payloadJson) { return trusted() && lanSync.syncNow(payloadJson); }

        @JavascriptInterface public void unpair() { if (trusted()) lanSync.unpair(); }
    }
}
