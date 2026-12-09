package com.puptracker.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.puptracker.app.sync.LanSync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;

/**
 * Applies widget taps (2.5.11). With the app open (even in the background) its page takes them. With the app closed,
 * the same page runs for a few seconds without a screen: it applies the taps by the app's own rules, saves, syncs and
 * goes away again. Only the bundled page can load, exactly as in MainActivity, and it gets a smaller bridge.
 */
final class WidgetRunner {
    static final long GATHER_MS = 900;     // quick taps (×2, ×3…) go out together, as in the app
    static final long IDLE_MS = 20_000;    // the page without a screen stays this long after the last tap

    private static final Handler main = new Handler(Looper.getMainLooper());
    @SuppressLint("StaticFieldLeak") private static Context app; // the application context: lives as long as the process
    @SuppressLint("StaticFieldLeak") private static WebView page; // destroyed again 20 s after the last tap (stop)
    private static final Runnable deliver = WidgetRunner::deliver;
    private static final Runnable stop = WidgetRunner::stop;

    private WidgetRunner() { }

    /** A widget tap was queued: hand it over in a moment (taps close together go as one). */
    static void tapped(Context c) {
        app = c.getApplicationContext();
        // Internet sync: open the lines to the relay computer now, so the letter can go as soon as the page is ready.
        final LanSync sync = SyncHub.lanSync(app);
        new Thread(() -> sync.holdLines(IDLE_MS), "widget-lines").start();
        main.removeCallbacks(deliver);
        main.postDelayed(deliver, GATHER_MS);
    }

    /**
     * A group chat this phone runs got something from a member while the app was closed (2.9): run the page for a
     * moment so it merges it, passes it on to the others and syncs, as for a widget tap.
     */
    static void wake(Context c) {
        app = c.getApplicationContext();
        final LanSync sync = SyncHub.lanSync(app);
        new Thread(() -> sync.holdLines(IDLE_MS), "relay-lines").start();
        main.post(WidgetRunner::deliverInbox);
    }

    private static void deliverInbox() {
        MainActivity a = MainActivity.currentActivity();
        if (a != null && a.pageReady()) { a.sendEvent("inbox", new JSONObject()); return; }
        if (page == null) start(); // its page takes the inbox as it starts
        else send("inbox", new JSONObject());
        main.removeCallbacks(stop);
        main.postDelayed(stop, IDLE_MS);
    }

    private static void deliver() {
        MainActivity a = MainActivity.currentActivity();
        if (a != null && a.pageReady()) { a.sendEvent("widget", new JSONObject()); return; }
        if (page == null) start(); // its page takes the taps as it starts
        else send("widget", new JSONObject());
        main.removeCallbacks(stop);
        main.postDelayed(stop, IDLE_MS);
    }

    /** A sync event for the page without a screen, if it's running (see SyncHub). */
    static void sendEvent(final String type, final JSONObject data) {
        main.post(() -> send(type, data));
    }

    private static void send(String type, JSONObject data) {
        if (page == null) return;
        page.evaluateJavascript("window.PupApp && PupApp.onNative(" + JSONObject.quote(type) + "," + data.toString() + ")", null);
    }

    /** The app opened: it takes over (two pages must never work on the saved data at once). Main thread only. */
    static void stop() {
        main.removeCallbacks(stop);
        if (page == null) return;
        page.removeJavascriptInterface("AndroidBridge");
        page.destroy();
        page = null;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static void start() {
        WebView w = new WebView(app);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setGeolocationEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setBlockNetworkLoads(true);
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !request.getUrl().toString().startsWith(MainActivity.ASSET_ROOT);
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith(MainActivity.ASSET_ROOT) || url.startsWith("data:") || url.startsWith("blob:")) return null;
                return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null, new ByteArrayInputStream(new byte[0]));
            }
        });
        w.addJavascriptInterface(new HeadlessBridge(app), "AndroidBridge");
        page = w;
        w.loadUrl(MainActivity.ASSET_ROOT + "index.html");
    }

    static boolean running() { return page != null; }

    /** What the page without a screen may do: read and save its data, sync, and talk to the widgets. Nothing else. */
    static final class HeadlessBridge {
        private final Context c;
        private final LanSync lanSync;

        HeadlessBridge(Context c) { this.c = c; this.lanSync = SyncHub.lanSync(c); }

        @JavascriptInterface public boolean isHeadless() { return true; }

        @JavascriptInterface public String getInfo() {
            JSONObject o = new JSONObject();
            try {
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("release", Build.VERSION.RELEASE);
                o.put("version", BuildConfig.VERSION_NAME);
                o.put("timeZone", java.util.TimeZone.getDefault().getID());
            } catch (JSONException ignored) { }
            return o.toString();
        }

        @JavascriptInterface public void setReminders(String json) { MainActivity.applyReminders(c, json); }
        @JavascriptInterface public String takePendingActions() { return ReminderScheduler.takeActions(c); }

        @JavascriptInterface public void setSnapshot(String peer, String json) {
            if (json == null || json.length() > com.puptracker.app.sync.SyncProtocol.MAX_FRAME / 2) return;
            new Thread(() -> LiveAlerts.setSnapshot(c, peer, json), "live-snapshot").start();
        }

        @JavascriptInterface public String takeInbox() {
            java.util.List<String> ids = lanSync.peers();
            return LiveAlerts.takeInbox(c, ids.size() == 1 ? ids.get(0) : null);
        }

        @JavascriptInterface public String getSyncStatus() { return lanSync.status(); }
        @JavascriptInterface public boolean syncNow(String peer, String payloadJson) { return lanSync.syncNow(peer, payloadJson); }

        @JavascriptInterface public void setWidgetData(String json) {
            if (json != null && json.length() <= 100_000) Widgets.setData(c, json);
        }
        @JavascriptInterface public String takeWidgetActions() { return Widgets.take(c); }
        @JavascriptInterface public void widgetResult(String kind, String text) { Widgets.setResult(c, kind, text); }
    }
}
