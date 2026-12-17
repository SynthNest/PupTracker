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
public class AppActivity extends Activity {
    static final String ASSET_ROOT = "file:///android_asset/";
    private static final int REQ_NOTIFICATIONS = 41;
    private static final int REQ_SAVE = 51;
    private static final int REQ_OPEN = 52;
    private static final int REQ_GPX = 56;
    private static final int REQ_PHOTO = 53;
    private static final int REQ_PROOF_CAMERA = 54;
    private static final int REQ_PROOF_PICK = 55;
    private static final int REQ_CHAT_CAMERA = 56; // a picture for a chat message (2.25.0)
    private static final int REQ_CHAT_PICK = 57;
    private static final int REQ_MIC = 42;
    private static final int REQ_LOCATION = 43;
    private static final int REQ_STEPS = 57;
    private static final int REQ_ALL_FILES = 58;
    private static final int REQ_STORAGE = 59;
    private static final int MAX_RECORDING_MS = 3 * 60 * 1000;
    private static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    /** The only links openDirections opens: Google Maps walking directions between coordinates (2.19.0). */
    static final java.util.regex.Pattern DIRECTIONS = java.util.regex.Pattern.compile(
            "^https://www\\.google\\.com/maps/dir/\\?api=1(&(origin|destination|waypoints)=[-0-9.%C|]{1,2000}){2,3}&travelmode=walking$");
    private static final Pattern FILE_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,80}\\.json$");

    private static volatile WeakReference<AppActivity> current = new WeakReference<>(null);

    private WebView webView;
    private android.view.View rootView;
    private LanSync lanSync;

    /** The visible app, for routing sync events (null when none). */
    static AppActivity currentActivity() { return current.get(); }

    /** The app in front with its page loaded: partner syncs merge here; otherwise Live notifications handle them. */
    static AppActivity resumedActivity() {
        AppActivity a = current.get();
        return a != null && a.resumed && a.pageTrusted && a.webView != null ? a : null;
    }

    /** For instrumentation tests only. */
    WebView webViewForTest() { return webView; }
    private volatile boolean pageTrusted;
    private volatile boolean resumed;
    private String pendingSave;
    private volatile String sharedText; // text shared to the app (a connection code or invite), until the page takes it
    private android.media.MediaRecorder recorder;
    private String recordingId;
    private long recordingStarted;
    private final java.security.SecureRandom random = new java.security.SecureRandom();

    /** Lets receivers nudge the visible app (e.g. "Done" tapped on a notification). */
    static void notifyIfRunning(String event) {
        AppActivity a = current.get();
        if (a != null && a.resumed) a.runOnUiThread(() -> a.sendEvent(event, new JSONObject()));
    }

    // JavaScript is required for the bundled app; only file:///android_asset/ content can ever load.
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        ReminderReceiver.ensureChannel(this);
        // A widget tap may have the page running without a screen (WidgetRunner): this page takes over.
        WidgetRunner.stop();
        lanSync = SyncHub.lanSync(this);
        takeShare(getIntent());
        takeOpenRequest(getIntent());

        FrameLayout root = new FrameLayout(this);
        KeyboardWebView page = new KeyboardWebView(this);
        if (Build.VERSION.SDK_INT >= 25) page.setImageListener(this::takeKeyboardImage); // GIFs and stickers in chats
        webView = page;
        root.addView(webView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        rootView = root;
        Look.apply(this, root, webView); // the last background and text size chosen in Profile → Look (2.17)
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
        // Only our own page can ever load (see shouldOverrideUrlLoading), and its scripts may call the bridge
        // before onPageStarted has run on this thread, so it is trusted from the start.
        pageTrusted = true;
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

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        takeShare(intent);
        takeOpenRequest(intent);
    }

    private volatile String openRequest; // a task to hand in, from the task widget's 📷 (2.5.11)

    private void takeOpenRequest(Intent intent) {
        if (intent == null) return;
        String id = intent.getStringExtra(Widgets.EXTRA_HAND_IN);
        if (id != null && Widgets.ID.matcher(id).matches()) openRequest = id;
        intent.removeExtra(Widgets.EXTRA_HAND_IN); // handled once, not again after a rotation
        org.json.JSONObject target = LiveAlerts.openTarget(intent);
        if (target != null) openTarget = target.toString();
        intent.removeExtra(LiveAlerts.EXTRA_OPEN_PEER);
        intent.removeExtra(LiveAlerts.EXTRA_OPEN_ALERT);
    }

    private volatile String openTarget; // a tapped partner notification: { peer, alert } (2.8.1)

    /** Whether the page is loaded and may be told things (a widget tap, say), in front or not. */
    boolean pageReady() { return webView != null && pageTrusted; }

    /**
     * "Share → Pup Tracker" from a messenger, or a tapped invite link (puptracker://join?i=…, 2.5.3): keep the text for
     * the page, which only acts on Pup Tracker codes and always asks before joining.
     */
    private void takeShare(Intent intent) {
        if (intent == null) return;
        if (takeGpx(intent)) return;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            Uri u = intent.getData();
            if (u == null || !"puptracker".equals(u.getScheme()) || !"join".equals(u.getHost())) return;
            String text = u.toString();
            sharedText = text.length() > 8000 ? text.substring(0, 8000) : text;
            intent.setData(null); // handled once, not again after a rotation
            return;
        }
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        CharSequence t = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (t == null) return;
        String text = t.toString();
        sharedText = text.length() > 8000 ? text.substring(0, 8000) : text;
        intent.removeExtra(Intent.EXTRA_TEXT); // handled once, not again after a rotation
    }

    private android.content.SharedPreferences filePrefs() { return getSharedPreferences("pup_files", MODE_PRIVATE); }

    /** The next GPX import opens in the folder this one came from (2.21.1). */
    private void rememberGpxFolder(Uri uri) {
        try {
            if (!android.provider.DocumentsContract.isDocumentUri(this, uri)) return;
            String folder = GpxFolder.of(uri.getAuthority(), android.provider.DocumentsContract.getDocumentId(uri));
            if (!folder.isEmpty()) filePrefs().edit().putString("gpx_folder", folder).apply();
        } catch (RuntimeException ignored) { } // an odd provider: keep the old folder
    }

    // --- the GPX files on this phone (2.23.0)
    private volatile java.util.List<java.io.File> gpxFound = java.util.Collections.emptyList(); // the newest list, by number
    private volatile int gpxScan;

    private void sendGpxAccess() {
        JSONObject d = new JSONObject();
        try { d.put("ok", GpxFiles.allowed(this)); } catch (JSONException ignored) { }
        sendEvent("gpxAccess", d);
    }

    /** Look for GPX files (on a worker thread) and send "gpxFiles" { files: [{ id, name, title, folder, size, at }…] }. */
    private void scanGpx() {
        final int scan;
        synchronized (this) { scan = ++gpxScan; }
        new Thread(() -> {
            JSONArray list = new JSONArray();
            java.util.List<java.io.File> roots = GpxFiles.roots(this);
            java.util.List<java.io.File> found = GpxFiles.find(roots, System.currentTimeMillis() + GpxFiles.MAX_MS);
            try {
                for (int i = 0; i < found.size(); i++) {
                    java.io.File f = found.get(i);
                    list.put(new JSONObject().put("id", scan + "-" + i).put("name", f.getName()).put("title", GpxFiles.title(f))
                            .put("folder", GpxFiles.folder(f, roots)).put("size", f.length()).put("at", f.lastModified()));
                }
                JSONObject d = new JSONObject().put("files", list);
                runOnUiThread(() -> {
                    if (scan != gpxScan) return; // a newer look is on its way
                    gpxFound = found;
                    sendEvent("gpxFiles", d);
                });
            } catch (JSONException ignored) { }
        }, "gpx-scan").start();
    }

    private volatile String sharedGpx; // a GPX file shared or opened with the app (2.19.0), read on a worker thread

    /** "Share → Pup Tracker" / "Open with" for a GPX route: read it (at most 10 MB) for the page, which only parses it. */
    private boolean takeGpx(Intent intent) {
        String type = intent.getType();
        boolean gpx = type != null && (type.equals("application/gpx+xml") || type.equals("application/gpx"));
        if (!gpx) return false;
        Uri u = Intent.ACTION_SEND.equals(intent.getAction()) ? (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM) : intent.getData();
        intent.removeExtra(Intent.EXTRA_STREAM);
        intent.setData(null); // handled once, not again after a rotation
        if (u == null) return true;
        final Uri uri = u;
        new Thread(() -> {
            String text = readText(uri);
            if (text == null) return;
            sharedGpx = text;
            runOnUiThread(() -> { if (pageReady()) sendEvent("gpxShared", new JSONObject()); });
        }, "gpx-read").start();
        return true;
    }

    /** A small text file the person chose (at most MAX_FILE_BYTES), or null. */
    private String readText(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_FILE_BYTES) return null;
            }
            return buf.toString("UTF-8");
        } catch (Exception e) { return null; }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        current = new WeakReference<>(this);
        lanSync.onForeground();
        LiveAlerts.clearPosted(this);
        LiveService.sync(this);
        if (stepSession()) listenSteps(true);
        sendEvent("resume", new JSONObject());
    }

    // --- steps and reading aloud (2.20.0)
    private boolean listeningSteps;
    private Speaker speaker;

    private boolean stepSession() { return StepCounter.get(this).session().contains("\"taskId\""); }

    private void listenSteps(boolean on) {
        if (on == listeningSteps) return;
        listeningSteps = on;
        if (on) StepCounter.get(this).listen(); else StepCounter.get(this).stop();
    }

    private Speaker speaker() {
        if (speaker == null) {
            speaker = new Speaker(this, false);
            speaker.setListener(state -> {
                JSONObject d = new JSONObject();
                try { d.put("state", state); } catch (JSONException ignored) { }
                sendEvent("speech", d);
            });
        }
        return speaker;
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // Android only lets the app look at the clipboard while it has focus: tell the page it can (copied invites).
        if (hasFocus) sendEvent("focus", new JSONObject());
    }

    private long lastClipAt; // the newest copied text already looked at, so it's never offered twice

    /**
     * A Pup Tracker invite someone copied (say from a messenger) in the last 20 minutes, or "". Only looks at text copied
     * since it last looked, so the clipboard isn't read over and over; never offers this phone's own invite.
     */
    synchronized String copiedInvite() {
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        android.content.ClipDescription d = cm.getPrimaryClipDescription();
        if (d == null || !(d.hasMimeType("text/plain") || d.hasMimeType("text/html"))) return "";
        if (Build.VERSION.SDK_INT >= 26) {
            long at = d.getTimestamp();
            if (at <= lastClipAt || System.currentTimeMillis() - at > 20 * 60_000L) return "";
            lastClipAt = at;
        }
        android.content.ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "";
        CharSequence t = clip.getItemAt(0).getText();
        if (t == null || t.length() > 8000) return "";
        String text = t.toString();
        // A reply to this phone's open invite (2.5.6): signed with the invite's secret, so it's safe to use as is.
        if (text.contains(com.puptracker.app.sync.RemotePair.REPLY_PREFIX)) return lanSync.isReplyToMyInvite(text) ? text : "";
        if (!text.contains(com.puptracker.app.sync.RemotePair.INVITE_PREFIX)) return "";
        com.puptracker.app.sync.RemotePair.Invite inv = com.puptracker.app.sync.RemotePair.decodeInvite(text);
        if (inv == null || inv.expired(System.currentTimeMillis()) || lanSync.isOwnInvite(text)) return "";
        if (Build.VERSION.SDK_INT < 26) {
            if (text.equals(lastClipText)) return "";
            lastClipText = text;
        }
        return text;
    }
    private String lastClipText;

    @Override protected void onPause() {
        resumed = false;
        listenSteps(false);
        if (speaker != null) speaker.stop(); // leaving the app stops reading aloud
        // Never keep the microphone on behind the user's back: leaving the app ends the recording.
        if (recorder != null) finishRecording(true);
        lanSync.onBackground();
        super.onPause();
    }

    @Override protected void onDestroy() {
        // The LanSync itself lives on (SyncHub) so Live notifications can keep listening.
        pageTrusted = false;
        if (speaker != null) { speaker.shutdown(); speaker = null; }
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
        } else if (requestCode == REQ_LOCATION) {
            JSONObject d = new JSONObject();
            try { d.put("state", LocationShare.permission(this)); } catch (JSONException ignored) { }
            sendEvent("locationPermission", d);
        } else if (requestCode == REQ_STEPS) {
            JSONObject d = new JSONObject();
            try { d.put("status", StepCounter.get(this).status()); } catch (JSONException ignored) { }
            if (stepSession()) listenSteps(true);
            sendEvent("stepPermission", d);
        } else if (requestCode == REQ_STORAGE) {
            sendGpxAccess();
        } else if (requestCode == REQ_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) beginRecording();
            else recordingEvent("denied", "The app needs the microphone to record. You can allow it in Android's app settings.");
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
            } else if (requestCode == REQ_PROOF_CAMERA || requestCode == REQ_PROOF_PICK) {
                if (resultCode != RESULT_OK) return; // cancelled
                final Uri src = requestCode == REQ_PROOF_CAMERA ? Uri.fromFile(CaptureProvider.shotFile(this)) : uri;
                if (src == null) return;
                final boolean fromCamera = requestCode == REQ_PROOF_CAMERA;
                new Thread(() -> {
                    JSONObject r = new JSONObject();
                    try {
                        try {
                            byte[] jpeg = PhotoCrop.toProofJpeg(getContentResolver(), src);
                            String id = com.puptracker.app.sync.ProofFiles.newId("ph", random);
                            LanSync.proofFiles(this).write(id, jpeg);
                            r.put("ok", true);
                            r.put("id", id);
                        } catch (Exception | OutOfMemoryError e) {
                            r.put("ok", false);
                            r.put("error", "That picture couldn't be used. Try again.");
                        } finally {
                            if (fromCamera) CaptureProvider.shotFile(this).delete();
                        }
                    } catch (JSONException ignored) { }
                    sendEvent("proofPhoto", r);
                }, "proof-photo").start();
            } else if (requestCode == REQ_CHAT_CAMERA || requestCode == REQ_CHAT_PICK) {
                if (resultCode != RESULT_OK) return; // cancelled
                final boolean fromCamera = requestCode == REQ_CHAT_CAMERA;
                final Uri src = fromCamera ? Uri.fromFile(CaptureProvider.shotFile(this)) : uri;
                if (src == null) return;
                new Thread(() -> {
                    try { storeChatImage(src, fromCamera ? "camera" : "gallery", false); }
                    finally { if (fromCamera) CaptureProvider.shotFile(this).delete(); }
                }, "chat-photo").start();
            } else if (requestCode == REQ_ALL_FILES) {
                sendGpxAccess(); // back from Android's "All files access" page, whatever was chosen there
            } else if (requestCode == REQ_GPX) {
                if (resultCode != RESULT_OK || uri == null) { d.put("ok", false); sendEvent("gpxOpened", d); return; }
                rememberGpxFolder(uri);
                new Thread(() -> {
                    String text = readText(uri);
                    JSONObject r = new JSONObject();
                    try {
                        r.put("ok", text != null);
                        if (text != null) r.put("content", text); else r.put("error", "That file couldn't be read (or it's larger than 10 MB).");
                    } catch (JSONException ignored) { }
                    runOnUiThread(() -> sendEvent("gpxOpened", r));
                }, "gpx-read").start();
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
    String mergeInPage(String peer, String payloadJson) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();
        final String js = "window.PupApp ? PupApp.handleSyncRequest(" + JSONObject.quote(payloadJson) + "," + JSONObject.quote(peer) + ") : null";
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

    // ----------------------------------------------------------------- proof recordings

    // ----------------------------------------------------------------- chat pictures (2.25.0)

    /** A GIF or sticker from the keyboard: read it while Android lets us, then store it like a picked one. */
    @android.annotation.TargetApi(25)
    private void takeKeyboardImage(final android.view.inputmethod.InputContentInfo info, int flags) {
        final boolean grant = (flags & android.view.inputmethod.InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0;
        if (grant) {
            try { info.requestPermission(); }
            catch (Exception e) { chatImageEvent(null, "The keyboard didn't let the app read that picture.", "keyboard"); return; }
        }
        new Thread(() -> {
            try { storeChatImage(info.getContentUri(), "keyboard", true); }
            finally { if (grant) { try { info.releasePermission(); } catch (Exception ignored) { } } }
        }, "keyboard-image").start();
    }

    /**
     * Keep a chat picture: a GIF as it is (and a keyboard's PNG/WebP sticker, which needs its see-through parts);
     * anything else becomes a fresh JPEG like a proof photo. Reports "chatImage". On a background thread.
     */
    private void storeChatImage(Uri src, String source, boolean keepStickers) {
        com.puptracker.app.sync.ProofFiles files = LanSync.proofFiles(this);
        String id = null, error = null, kind = "photo";
        try {
            byte[] head = readStart(src, com.puptracker.app.sync.ProofFiles.MAX_IMAGE_BYTES + 1);
            String type = com.puptracker.app.sync.ProofFiles.imageType(head);
            boolean asIs = "image/gif".equals(type) || (keepStickers && ("image/png".equals(type) || "image/webp".equals(type)));
            if (asIs && head.length <= com.puptracker.app.sync.ProofFiles.MAX_IMAGE_BYTES) {
                id = com.puptracker.app.sync.ProofFiles.newId("im", random);
                files.write(id, head);
                kind = "image/gif".equals(type) ? "gif" : "sticker";
            } else if ("image/gif".equals(type)) {
                error = "That GIF is too big to send (over 6 MB).";
            } else {
                byte[] jpeg = PhotoCrop.toProofJpeg(getContentResolver(), src);
                id = com.puptracker.app.sync.ProofFiles.newId("ph", random);
                files.write(id, jpeg);
            }
        } catch (Exception | OutOfMemoryError e) {
            id = null;
            error = "That picture couldn't be used. Try another one.";
        }
        chatImageEvent(id, error, source, kind);
    }

    /** Up to max bytes of a picture (max + 1 read means it's too big). */
    private byte[] readStart(Uri src, int max) throws java.io.IOException {
        try (InputStream in = getContentResolver().openInputStream(src)) {
            if (in == null) throw new java.io.IOException("unreadable");
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[64 << 10];
            int n;
            while (buf.size() < max && (n = in.read(b, 0, Math.min(b.length, max - buf.size()))) > 0) buf.write(b, 0, n);
            return buf.toByteArray();
        }
    }

    private void chatImageEvent(String id, String error, String source) { chatImageEvent(id, error, source, "photo"); }

    private void chatImageEvent(String id, String error, String source, String kind) {
        JSONObject r = new JSONObject();
        try {
            r.put("ok", id != null);
            r.put("kind", kind);
            if (id != null) r.put("id", id);
            if (error != null) r.put("error", error);
            r.put("source", source);
        } catch (JSONException ignored) { }
        sendEvent("chatImage", r);
    }

    private void recordingEvent(String state, String error) {
        JSONObject d = new JSONObject();
        try { d.put("state", state); if (error != null) d.put("error", error); } catch (JSONException ignored) { }
        sendEvent("recording", d);
    }

    @SuppressWarnings("deprecation")
    private void beginRecording() {
        if (recorder != null) return;
        String id = com.puptracker.app.sync.ProofFiles.newId("au", random);
        java.io.File out = LanSync.proofFiles(this).scratch(id);
        android.media.MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new android.media.MediaRecorder(this) : new android.media.MediaRecorder();
        try {
            r.setAudioSource(android.media.MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(44100);
            r.setAudioEncodingBitRate(64000);
            r.setMaxDuration(MAX_RECORDING_MS);
            r.setOutputFile(out.getAbsolutePath());
            r.setOnInfoListener((mr, what, extra) -> {
                if (what == android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) runOnUiThread(() -> finishRecording(true));
            });
            r.prepare();
            r.start();
        } catch (Exception e) {
            r.release();
            out.delete();
            recordingEvent("error", "Recording couldn't start. Is another app using the microphone?");
            return;
        }
        recorder = r;
        recordingId = id;
        recordingStarted = android.os.SystemClock.elapsedRealtime();
        JSONObject d = new JSONObject();
        try { d.put("state", "started"); d.put("maxMs", MAX_RECORDING_MS); } catch (JSONException ignored) { }
        sendEvent("recording", d);
    }

    /** Stop the microphone; keep the recording (reported as "proofAudio") or throw it away. */
    private void finishRecording(boolean keep) {
        android.media.MediaRecorder r = recorder;
        String id = recordingId;
        long ms = android.os.SystemClock.elapsedRealtime() - recordingStarted;
        recorder = null;
        recordingId = null;
        if (r == null) return;
        boolean ok = true;
        try { r.stop(); } catch (RuntimeException tooShort) { ok = false; }
        r.release();
        com.puptracker.app.sync.ProofFiles files = LanSync.proofFiles(this);
        JSONObject d = new JSONObject();
        try {
            if (keep && ok && files.adopt(id)) {
                d.put("ok", true); d.put("id", id); d.put("ms", ms);
            } else {
                files.delete(id);
                d.put("ok", false);
                if (keep) d.put("error", "That recording was too short. Try again.");
            }
        } catch (JSONException ignored) { }
        recordingEvent("stopped", null);
        sendEvent("proofAudio", d);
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

    static java.util.List<String> idList(String json) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (json == null || json.length() > 20000) return out;
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length() && i < 500; i++) {
                String id = a.optString(i, "");
                if (com.puptracker.app.sync.ProofFiles.validId(id)) out.add(id);
            }
        } catch (JSONException ignored) { }
        return out;
    }

    /** Every method validates its input; nothing here trusts the page beyond what the page could do itself. */
    /** json = { reminders: [{id, at, title, text}], activeTaskIds: [...] } — replaces all alarms. */
    static void applyReminders(android.content.Context c, String json) {
        if (json == null || json.length() > 1_000_000) return;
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
            ReminderScheduler.replaceAll(c, reminders, active);
        } catch (JSONException ignored) { }
    }

    final class Bridge {
        private boolean trusted() { return pageTrusted; }

        /** Profile → Look (2.17): bar colours and text size for the chosen background. */
        @JavascriptInterface public void setLook(String json) {
            if (!trusted() || json == null || json.length() > 500) return;
            if (Look.save(getApplicationContext(), json)) runOnUiThread(() -> { if (rootView != null) Look.apply(AppActivity.this, rootView, webView); });
        }
        @JavascriptInterface public String appIcon() { return trusted() ? Look.icon(getApplicationContext()) : ""; }
        @JavascriptInterface public boolean setAppIcon(String id) { return trusted() && Look.setIcon(getApplicationContext(), id); }

        @JavascriptInterface public String getInfo() {
            if (!trusted()) return "{}";
            JSONObject o = new JSONObject();
            try {
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("release", Build.VERSION.RELEASE);
                o.put("version", BuildConfig.VERSION_NAME);
                o.put("notifications", notificationStatus());
                o.put("exactAlarms", Build.VERSION.SDK_INT < 31 ? "not-needed" : ReminderScheduler.canUseExactAlarms(AppActivity.this) ? "granted" : "denied");
                o.put("timeZone", java.util.TimeZone.getDefault().getID());
            } catch (JSONException ignored) { }
            return o.toString();
        }

        @JavascriptInterface public void requestNotifications() {
            if (trusted()) runOnUiThread(AppActivity.this::askNotificationPermission);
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
            if (trusted()) applyReminders(AppActivity.this, json);
        }

        // --- home-screen widgets (2.5.11)
        @JavascriptInterface public boolean isHeadless() { return false; }

        // ------------------------------------------------------------- location sharing (2.11)

        /** The partners this person shares their location with (the page works it out from the agreements). */
        @JavascriptInterface public void setLocationShares(String jsonArray) { if (trusted()) LocationShare.setShares(AppActivity.this, jsonArray); }

        /** "none", "foreground" or "always", and whether location is on in Android's settings. */
        @JavascriptInterface public String locationState() {
            if (!trusted()) return "{}";
            try {
                JSONObject o = new JSONObject();
                o.put("permission", LocationShare.permission(AppActivity.this));
                o.put("on", LocationShare.locationOn(AppActivity.this));
                o.put("status", LocationShare.status(AppActivity.this));
                o.put("watching", new org.json.JSONArray(LocationShare.watching()));
                o.put("askAlways", Build.VERSION.SDK_INT >= 29);
                return o.toString();
            } catch (JSONException e) { return "{}"; }
        }

        /** Ask Android for location: "while" (while using the app) or "always" (also when it's closed). */
        @JavascriptInterface public void requestLocationPermission(String which) {
            if (!trusted()) return;
            runOnUiThread(() -> {
                if ("always".equals(which) && Build.VERSION.SDK_INT >= 29) requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_LOCATION);
                else requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            });
        }

        /** Android's page for this app's permissions (to switch location to "Allow all the time" by hand). */
        @JavascriptInterface public void openAppSettings() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (RuntimeException ignored) { }
            });
        }

        /** Android's location settings (location is switched off). */
        @JavascriptInterface public void openLocationSettings() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
                catch (RuntimeException ignored) { }
            });
        }

        /** Ask a partner's phone where it is; the answer comes as a "location" event. */
        @JavascriptInterface public boolean askLocation(String peer, String json) {
            return trusted() && SyncHub.lanSync(AppActivity.this).askLocation(peer, json);
        }

        /**
         * Show a spot in the person's maps app (Google Maps if it's there, else whatever handles map links): only the
         * coordinates and a name go to it, no key or account. Returns false when no app can show it.
         */
        @JavascriptInterface public boolean openMap(double lat, double lng, String label) {
            if (!trusted() || Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180) return false;
            String name = LocationShare.cleanName(label).replaceAll("[()]", "");
            Uri uri = Uri.parse("geo:0,0?q=" + lat + "," + lng + "(" + Uri.encode(name) + ")");
            final boolean[] ok = {false};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps");
                try { startActivity(i); ok[0] = true; }
                catch (android.content.ActivityNotFoundException e) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); ok[0] = true; }
                    catch (android.content.ActivityNotFoundException e2) { ok[0] = false; }
                } finally { done.countDown(); }
            });
            try { done.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return ok[0];
        }

        /** Whether the phone takes its time from the network (2.10.2): a clock set by hand is shown to partners. */
        @JavascriptInterface public boolean clockIsAutomatic() {
            if (!trusted()) return true;
            return android.provider.Settings.Global.getInt(getContentResolver(), android.provider.Settings.Global.AUTO_TIME, 1) != 0;
        }
        @JavascriptInterface public void setWidgetData(String json) {
            if (trusted() && json != null && json.length() <= 100_000) Widgets.setData(AppActivity.this, json);
        }
        @JavascriptInterface public String takeWidgetActions() { return trusted() ? Widgets.take(AppActivity.this) : "[]"; }
        @JavascriptInterface public void widgetResult(String kind, String text) { if (trusted()) Widgets.setResult(AppActivity.this, kind, text); }
        @JavascriptInterface public String takeOpenRequest() {
            if (!trusted()) return "";
            String id = openRequest;
            openRequest = null;
            return id == null ? "" : id;
        }
        /** Where a tapped partner notification should open: { peer, alert } as JSON, or "" (2.8.1). */
        @JavascriptInterface public String takeOpenTarget() {
            if (!trusted()) return "";
            String t = openTarget;
            openTarget = null;
            return t == null ? "" : t;
        }

        // --- app updates from the relay (2.5.12); answers come back as "update" events
        @JavascriptInterface public String updateStatus() { return trusted() ? Updater.status(AppActivity.this).toString() : "{}"; }
        @JavascriptInterface public void updateCheck() { if (trusted()) Updater.check(getApplicationContext(), lanSync); }
        @JavascriptInterface public void updateInstall() { if (trusted()) Updater.install(getApplicationContext(), lanSync); }
        /** Samsung: open Auto Blocker (or Security and privacy) for the person to switch off. "autoblocker" | "security" | "failed". */
        @JavascriptInterface public String updateOpenAutoBlocker() {
            if (!trusted()) return "failed";
            final String[] r = {"failed"};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> { try { r[0] = Updater.openAutoBlocker(AppActivity.this); } finally { done.countDown(); } });
            try { done.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return r[0];
        }

        @JavascriptInterface public String takePendingActions() {
            return trusted() ? ReminderScheduler.takeActions(AppActivity.this) : "[]";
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

        // ------------------------------------------------------------- task proof (photos, voice)

        /**
         * Proof photos are taken live with the camera (2.10.1: the owner's rule, no gallery picks, so an old photo
         * can't be handed in). source is kept for older pages; anything but "camera" is refused.
         * The finished photo arrives as "proofPhoto" { ok, id }.
         */
        @JavascriptInterface public void takeProofPhoto(String source) {
            if (!trusted()) return;
            final boolean camera = "camera".equals(source);
            runOnUiThread(() -> {
                if (!camera) {
                    JSONObject r = new JSONObject();
                    try { r.put("ok", false); r.put("error", "Proof photos must be taken with the camera."); } catch (JSONException ignored) { }
                    sendEvent("proofPhoto", r);
                } else {
                    CaptureProvider.shotFile(AppActivity.this).delete();
                    Uri out = CaptureProvider.shotUri(AppActivity.this);
                    Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, out)
                            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    i.setClipData(android.content.ClipData.newRawUri("", out));
                    try { startActivityForResult(i, REQ_PROOF_CAMERA); }
                    catch (ActivityNotFoundException e) {
                        JSONObject r = new JSONObject();
                        try { r.put("ok", false); r.put("error", "No camera app found. Proof photos need the camera."); } catch (JSONException ignored) { }
                        sendEvent("proofPhoto", r);
                    }
                }
            });
        }

        /**
         * A picture for a chat message (2.25.0): "camera" takes one, "gallery" opens the photo picker (no storage
         * permission). It arrives as "chatImage" { ok, id }. Photos are made into a fresh JPEG, so nothing else in the
         * file (where it was taken) goes along; a GIF stays as it is.
         */
        @JavascriptInterface public void takeChatPhoto(String source) {
            if (!trusted()) return;
            final boolean camera = "camera".equals(source);
            runOnUiThread(() -> {
                Intent i;
                int req;
                if (camera) {
                    CaptureProvider.shotFile(AppActivity.this).delete();
                    Uri out = CaptureProvider.shotUri(AppActivity.this);
                    i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, out)
                            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    i.setClipData(android.content.ClipData.newRawUri("", out));
                    req = REQ_CHAT_CAMERA;
                } else {
                    i = Build.VERSION.SDK_INT >= 33 ? new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                            : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                    req = REQ_CHAT_PICK;
                }
                try { startActivityForResult(i, req); }
                catch (ActivityNotFoundException e) {
                    if (!camera) {
                        try { startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), REQ_CHAT_PICK); return; }
                        catch (ActivityNotFoundException ignored) { }
                    }
                    chatImageEvent(null, camera ? "No camera app found." : "No photo picker found.", camera ? "camera" : "gallery");
                }
            });
        }

        /** The chat's message box has the focus (or lost it): only then may the keyboard send GIFs and stickers. */
        @JavascriptInterface public void chatTyping(boolean on) {
            if (!trusted()) return;
            runOnUiThread(() -> { if (webView instanceof KeyboardWebView) ((KeyboardWebView) webView).setTakesImages(on); });
        }

        /** Starts recording (asking for the microphone the first time). Progress arrives as "recording" events. */
        @JavascriptInterface public void startRecording() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                } else beginRecording();
            });
        }

        /** Stops and keeps the recording ("proofAudio" { ok, id, ms }). */
        @JavascriptInterface public void stopRecording() { if (trusted()) runOnUiThread(() -> finishRecording(true)); }

        @JavascriptInterface public void cancelRecording() { if (trusted()) runOnUiThread(() -> finishRecording(false)); }

        /** A stored proof file as a data: URL, or "" when this phone doesn't have it (yet). */
        @JavascriptInterface public String mediaUrl(String id) {
            if (!trusted() || !com.puptracker.app.sync.ProofFiles.validId(id)) return "";
            byte[] b = LanSync.proofFiles(AppActivity.this).read(id);
            if (b == null) return "";
            return "data:" + com.puptracker.app.sync.ProofFiles.mime(id, b) + ";base64," + android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
        }

        /** Of these ids, the ones this phone doesn't have. */
        @JavascriptInterface public String missingMedia(String idsJson) {
            JSONArray out = new JSONArray();
            if (!trusted()) return out.toString();
            com.puptracker.app.sync.ProofFiles files = LanSync.proofFiles(AppActivity.this);
            for (String id : idList(idsJson)) if (!files.has(id)) out.put(id);
            return out.toString();
        }

        /** Send a hand-in's files to the partner who checks it, as letters kept at the relay (2.24.7). */
        @JavascriptInterface public boolean sendProofFiles(String peer, String idsJson) {
            return trusted() && lanSync.sendProofFiles(peer, idList(idsJson));
        }

        /** Ask a partner's phone for these files; "mediaReady" reports what arrived. */
        @JavascriptInterface public boolean fetchMedia(String peer, String idsJson) {
            return trusted() && lanSync.fetchMedia(peer, idList(idsJson));
        }

        @JavascriptInterface public void deleteMedia(String idsJson) {
            if (!trusted()) return;
            com.puptracker.app.sync.ProofFiles files = LanSync.proofFiles(AppActivity.this);
            for (String id : idList(idsJson)) files.delete(id);
        }

        /** Delete stored proof files that nothing refers to any more (older than a few hours, so drafts survive). */
        @JavascriptInterface public void pruneMedia(String keepJson) {
            if (!trusted()) return;
            final Set<String> keep = new HashSet<>(idList(keepJson));
            new Thread(() -> LanSync.proofFiles(AppActivity.this).prune(keep, 6L * 3600 * 1000, System.currentTimeMillis()), "proof-prune").start();
        }

        // ------------------------------------------------------------- Live notifications

        /** json = { on, privacy, sound, quietEnabled, quietStart, quietEnd, partnerName } */
        @JavascriptInterface public void setLive(String json) {
            if (!trusted() || json == null || json.length() > 4000) return;
            LiveAlerts.configure(AppActivity.this, json);
            runOnUiThread(() -> LiveService.sync(AppActivity.this));
        }

        /** What we share with one partner, as a sync payload, used to answer them while the app is closed. */
        @JavascriptInterface public void setSnapshot(String peer, String json) {
            if (!trusted() || json == null || json.length() > com.puptracker.app.sync.SyncProtocol.MAX_FRAME / 2) return;
            final String copy = json;
            new Thread(() -> LiveAlerts.setSnapshot(AppActivity.this, peer, copy), "live-snapshot").start();
        }

        /** [{ peer, payload }]: what partners sent while the app was closed. */
        @JavascriptInterface public String takeInbox() {
            if (!trusted()) return "[]";
            java.util.List<String> ids = lanSync.peers();
            return LiveAlerts.takeInbox(AppActivity.this, ids.size() == 1 ? ids.get(0) : null);
        }

        @JavascriptInterface public boolean isLiveListening() { return trusted() && lanSync.isListening(); }

        /** Battery settings, so Android doesn't put the listening service to sleep. */
        @JavascriptInterface public void openBatterySettings() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                try { startActivity(i); } catch (ActivityNotFoundException ignored) { }
            });
        }

        /** Android's power saving page (2.23.2). */
        @JavascriptInterface public void openPowerSaving() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)); }
                catch (ActivityNotFoundException | SecurityException e) { try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (ActivityNotFoundException ignored) { } }
            });
        }

        // --- walking routes (2.19.0)

        /** Start a walk or a route recording: "ok", "permission", "gps-off", "busy" or "bad" (see WalkService.start). */
        @JavascriptInterface public String walkStart(String json) {
            if (!trusted() || json == null || json.length() > 64_000) return "bad";
            return WalkService.start(AppActivity.this, json);
        }

        @JavascriptInterface public void walkStop() { if (trusted()) WalkService.stop(AppActivity.this); }

        /** What could stop a walk with the screen off (2.23.2): see WalkService.power. */
        @JavascriptInterface public String walkPower() { return trusted() ? WalkService.power(AppActivity.this) : "{}"; }

        @JavascriptInterface public String walkState() { return trusted() ? WalkService.state(AppActivity.this) : "{}"; }

        /** Which way the phone points, for the walking view (2.22.0): see Heading.read. Only while the page keeps asking. */
        @SuppressWarnings("deprecation")
        @JavascriptInterface public String heading() {
            if (!trusted() || !resumed) return "{}";
            return Heading.get(AppActivity.this).read(getWindowManager().getDefaultDisplay().getRotation());
        }

        /** Keep the screen on while the walking view is open (2.22.0). */
        @JavascriptInterface public void keepScreenOn(boolean on) {
            if (!trusted()) return;
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        // --- steps (2.20.0)
        /** "none" (no step counter), "ask" (needs Android's permission) or "ok". */
        @JavascriptInterface public String stepStatus() { return trusted() ? StepCounter.get(AppActivity.this).status() : "none"; }

        @JavascriptInterface public void requestStepPermission() {
            if (!trusted() || Build.VERSION.SDK_INT < 29) return;
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_STEPS));
        }

        /** Start counting steps for a step-goal task: "ok", or the step status ("none", "ask"). */
        @JavascriptInterface public String stepsStart(String taskId) {
            if (!trusted() || taskId == null || taskId.length() > 64) return "none";
            StepCounter sc = StepCounter.get(AppActivity.this);
            String st = sc.status();
            if (!"ok".equals(st)) return st;
            sc.startSession(taskId);
            runOnUiThread(() -> listenSteps(true));
            return "ok";
        }

        /** The counting session: { status, taskId, startedAt, steps, waiting } (no taskId when none). */
        @JavascriptInterface public String stepsState() { return trusted() ? StepCounter.get(AppActivity.this).session() : "{}"; }

        /** Pause the count, keeping the steps up to when the pause was made (ms, "" = now) (2.24.1). */
        @JavascriptInterface public void stepsPause(String at) {
            if (!trusted()) return;
            long when = 0;
            try { when = Long.parseLong(at == null ? "" : at.trim()); } catch (NumberFormatException ignored) { }
            StepCounter.get(AppActivity.this).pauseSession(when);
        }

        /** Go on counting after a pause, from the next reading. */
        @JavascriptInterface public void stepsResume() {
            if (!trusted()) return;
            StepCounter.get(AppActivity.this).resumeSession();
            runOnUiThread(() -> listenSteps(true));
        }

        @JavascriptInterface public void stepsClear() {
            if (!trusted()) return;
            StepCounter.get(AppActivity.this).clearSession();
            runOnUiThread(() -> listenSteps(false));
        }

        // --- reading aloud (2.20.0)
        /** Read the text aloud with the phone's voice ("speech" events say when it starts and ends). */
        @JavascriptInterface public boolean speak(String text) {
            if (!trusted() || text == null) return false;
            String t = text.length() > 20_000 ? text.substring(0, 20_000) : text;
            final boolean[] ok = {true};
            runOnUiThread(() -> { if (!speaker().speak(t)) { JSONObject d = new JSONObject(); try { d.put("state", "error"); } catch (JSONException ignored) { } sendEvent("speech", d); } });
            return ok[0];
        }

        @JavascriptInterface public void stopSpeaking() { if (trusted()) runOnUiThread(() -> { if (speaker != null) speaker.stop(); }); }

        @JavascriptInterface public String walkFixes(int from) { return trusted() ? WalkService.fixes(AppActivity.this, Math.max(0, from)) : "[]"; }

        @JavascriptInterface public void walkClear() { if (trusted()) WalkService.clear(AppActivity.this); }

        /** Whether the app may look for GPX files: "ok" or "ask" (2.23.0). */
        @JavascriptInterface public String gpxAccess() { return trusted() && GpxFiles.allowed(AppActivity.this) ? "ok" : "ask"; }

        /** Open Android's page (or question) for that; "gpxAccess" { ok } follows when they're back. */
        @JavascriptInterface public void askGpxAccess() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 30) { requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE); return; }
                try { startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())), REQ_ALL_FILES); }
                catch (ActivityNotFoundException e) {
                    try { startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQ_ALL_FILES); }
                    catch (ActivityNotFoundException none) { sendGpxAccess(); }
                }
            });
        }

        /** List the GPX files on the phone: "gpxFiles" follows. */
        @JavascriptInterface public void scanGpxFiles() { if (trusted() && GpxFiles.allowed(AppActivity.this)) scanGpx(); }

        /** The text of a file from the newest list (only those: the page can't name a path), or "". */
        @JavascriptInterface public String readGpxFile(String id) {
            if (!trusted() || id == null || !id.matches("\\d{1,9}-\\d{1,4}")) return "";
            java.util.List<java.io.File> found = gpxFound;
            int dash = id.indexOf('-'), i = Integer.parseInt(id.substring(dash + 1));
            if (Integer.parseInt(id.substring(0, dash)) != gpxScan || i >= found.size()) return "";
            String t = GpxFiles.read(found.get(i));
            return t == null ? "" : t;
        }

        /** Pick a GPX file (no storage permission needed); the result arrives as "gpxOpened". */
        @JavascriptInterface public void openGpx() {
            if (!trusted()) return;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/gpx+xml", "application/gpx", "application/xml", "text/xml", "application/octet-stream"});
                // Where the last GPX was, or Downloads (2.21.1); Android ignores it if the folder is gone.
                if (Build.VERSION.SDK_INT >= 26) i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri(GpxFolder.STORAGE, filePrefs().getString("gpx_folder", GpxFolder.FIRST)));
                try { startActivityForResult(i, REQ_GPX); } catch (ActivityNotFoundException ignored) { }
            });
        }

        /** A GPX file shared with the app, once (or ""). */
        @JavascriptInterface public String takeSharedGpx() {
            if (!trusted()) return "";
            String t = sharedGpx;
            sharedGpx = null;
            return t == null ? "" : t;
        }

        /**
         * Walking directions in the phone's maps app (Google Maps if there, else any): only a Google Maps directions
         * link the app built itself (coordinates, travelmode=walking). The app sends nothing; the maps app does.
         */
        @JavascriptInterface public boolean openDirections(String url) {
            if (!trusted() || url == null || url.length() > 4000 || !DIRECTIONS.matcher(url).matches()) return false;
            Uri uri = Uri.parse(url);
            runOnUiThread(() -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")); }
                catch (ActivityNotFoundException e) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (ActivityNotFoundException ignored) { }
                }
            });
            return true;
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

        /** Connection diary (2.15.0): counts per day, for judging battery use. */
        @JavascriptInterface public String connectionDiary() { return trusted() ? lanSync.diaryJson() : "{}"; }
        @JavascriptInterface public void clearConnectionDiary() { if (trusted()) lanSync.clearDiary(); }

        @JavascriptInterface public String startPairing(String infoJson) {
            return trusted() ? lanSync.startPairing(infoJson) : "{\"error\":\"blocked\"}";
        }

        @JavascriptInterface public void cancelPairing() { if (trusted()) lanSync.cancelPairing(); }

        @JavascriptInterface public void joinPairing(String host, int port, String code, String infoJson) {
            if (trusted()) lanSync.joinPairing(host, port, code, infoJson);
        }

        @JavascriptInterface public void setPeerAddress(String peer, String host, int port) { if (trusted()) lanSync.setPeerAddress(peer, host, port); }

        @JavascriptInterface public boolean syncNow(String peer, String payloadJson) { return trusted() && lanSync.syncNow(peer, payloadJson); }

        /** Unlink one partner. Their key, addresses and the copy kept for them while the app is closed are deleted. */
        @JavascriptInterface public void unpair(String peer) {
            if (!trusted()) return;
            lanSync.unpair(peer);
            LiveAlerts.dropSnapshots(AppActivity.this, lanSync.peers());
            runOnUiThread(() -> LiveService.sync(AppActivity.this));
        }

        // --- internet sync (optional, off by default; Wi-Fi is always tried first) ---

        @JavascriptInterface public void setRemoteSync(boolean on) { if (trusted()) lanSync.setRemoteSync(on); }

        @JavascriptInterface public String setMyEndpoint(String text) { return trusted() ? lanSync.setMyEndpoint(text) : "blocked"; }

        /** This phone's relay computers, one per line or comma-separated; "" clears them. Returns an error or "". */
        @JavascriptInterface public String setRelays(String text) { return trusted() ? lanSync.setRelays(text) : "blocked"; }

        /** Let partners pass this person's own relays on to their other partners (2.12; off by default). */
        @JavascriptInterface public void setRelaySharing(boolean on) { if (trusted()) lanSync.setRelaySharing(on); }

        /** Ask each relay whether it's there; answers arrive as "relayCheck" events. */
        @JavascriptInterface public void checkRelays() { if (trusted()) lanSync.checkRelays(); }

        /** Remote control of the relay this person runs (2.6.1): answers arrive as "relayAdmin" events. */
        @JavascriptInterface public void relayAdminSave(String relay, String code) { if (trusted()) lanSync.relayAdminSave(relay, code); }
        @JavascriptInterface public void relayAdmin(String command) { if (trusted()) lanSync.relayAdmin(command); }
        /** 2.20.6: names for the relay window's "who's connected" (sent only to a relay this phone has the code for). */
        @JavascriptInterface public void setRelayNames(String json) { if (trusted() && json != null && json.length() < 20_000) lanSync.setRelayNames(json); }
        @JavascriptInterface public void relayAdminForget() { if (trusted()) lanSync.relayAdminForget(); }
        /** The relay this phone has the remote-control code for, or "". */
        @JavascriptInterface public String relayAdminRelay() { return trusted() ? lanSync.relayAdminRelay() : ""; }

        @JavascriptInterface public String remoteCode(String peer) { return trusted() ? lanSync.connectionCode(peer) : ""; }

        /** { peer } when it was one of the partners' codes, else { error }. */
        @JavascriptInterface public String useRemoteCode(String text) { return trusted() ? lanSync.useConnectionCode(text) : "{\"error\":\"blocked\"}"; }

        @JavascriptInterface public boolean testRemote(String peer) { return trusted() && lanSync.testRemote(peer); }

        /** Debug builds only: skip Wi-Fi so internet sync can be tried with both test phones in one place. */
        @JavascriptInterface public void setRemoteTestMode(boolean on) { if (trusted() && BuildConfig.DEBUG) lanSync.setRemoteTestMode(on); }

        /** Debug builds only: skip direct routes and meet over "udp", "tcp", "relay" or "both" (every way); "auto" is normal. */
        @JavascriptInterface public void setPunchMode(String mode) { if (trusted() && BuildConfig.DEBUG) lanSync.setPunchMode(mode); }

        // --- remote pairing (see RemotePair: invite + both people confirm the same number) ---

        @JavascriptInterface public String createInvite(String infoJson, String endpoint) {
            if (!trusted()) return "{\"error\":\"blocked\"}";
            String r = lanSync.createInvite(infoJson, endpoint);
            stayAwakeForPairing();
            return r;
        }

        /** While pairing from far away, keep the app from being frozen once the person switches to their messenger. */
        private void stayAwakeForPairing() { runOnUiThread(() -> LiveService.sync(AppActivity.this)); }

        @JavascriptInterface public String takeSharedText() {
            if (!trusted()) return "";
            String t = sharedText;
            sharedText = null;
            return t == null ? "" : t;
        }

        /** A freshly copied invite, or "" (see copiedInvite). */
        @JavascriptInterface public String clipInvite() {
            if (!trusted()) return "";
            try { return copiedInvite(); } catch (RuntimeException e) { return ""; }
        }

        @JavascriptInterface public void cancelInvite() { if (trusted()) { lanSync.cancelInvite(); stayAwakeForPairing(); } }

        @JavascriptInterface public String useInviteReply(String text) { return trusted() ? lanSync.useInviteReply(text) : "blocked"; }

        @JavascriptInterface public String joinInvite(String text, String infoJson) {
            if (!trusted()) return "blocked";
            String err = lanSync.joinInvite(text, infoJson);
            stayAwakeForPairing();
            return err;
        }

        @JavascriptInterface public void confirmRemotePair(boolean yes) { if (trusted()) lanSync.confirmRemotePair(yes); }

        // --- pairing nearby ("We're together": the phones find each other, both confirm the same number) ---

        @JavascriptInterface public String startNearby(String infoJson) {
            return trusted() ? lanSync.startNearby(infoJson) : "{\"error\":\"blocked\"}";
        }

        @JavascriptInterface public void stopNearby() { if (trusted()) lanSync.stopNearby(); }

        @JavascriptInterface public String joinNearby(String key, String infoJson) { return trusted() ? lanSync.joinNearby(key, infoJson) : "blocked"; }

        /** Debug builds only: emulators can't find each other with mDNS, so a test adds the other phone by hand. */
        @JavascriptInterface public boolean debugAddNearby(String host, int port, String name, String invite) {
            return trusted() && BuildConfig.DEBUG && lanSync.debugAddNearby(host, port, name, invite);
        }

        /** Android's share sheet with a short text (a connection code), so the couple can send it however they like. */
        /** Puts plain text (at most 2000 characters) on the clipboard (2.13.1: the relay download link). */
        @JavascriptInterface public boolean copyText(String text) {
            if (!trusted() || text == null || text.length() > 2000) return false;
            runOnUiThread(() -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Pup Tracker", text));
            });
            return true;
        }

        @JavascriptInterface public void shareText(String text) {
            if (!trusted() || text == null || text.isEmpty() || text.length() > 4000) return;
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
                try { startActivity(Intent.createChooser(send, getString(R.string.app_name))); } catch (ActivityNotFoundException ignored) { }
            });
        }
    }
}
