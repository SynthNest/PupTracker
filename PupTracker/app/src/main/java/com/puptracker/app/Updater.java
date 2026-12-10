package com.puptracker.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import com.puptracker.app.sync.LanSync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * App updates from the relay computer (2.5.12) and from the app's GitHub releases (2.13): no store, no accounts. Each
 * hands out latest.json and the APK (see PupRelay "app updates"). Nothing from either is trusted: an update is only installed if it matches the size and
 * SHA-256 in latest.json, is this app, is newer, and is signed with the same key as the installed app (Android checks
 * that too). Android always asks the person before it installs anything.
 *
 * <p>Results go to the page as "update" events: {stage: checked | progress | ready | installing | failed, ...status}.
 */
final class Updater {
    static final String PREFS = "pup_update";
    static final String PATH = "/pup-update/";
    static final int MAX_MANIFEST = 16 * 1024;
    static final long MAX_APK = 150L << 20;
    static final Pattern FILE = Pattern.compile("^PupTracker-[0-9][0-9A-Za-z._-]{0,40}\\.apk$");
    static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    static final String ACTION_RESULT = "com.puptracker.app.UPDATE_RESULT";
    /** The app's own releases (2.13), for people who don't use the owner's relay. Same checks as a relay's files. */
    static final String GITHUB = "https://github.com/SynthNest/PupTracker/releases/latest/download/";
    static final String GITHUB_FROM = "github";

    private static final Object lock = new Object();
    private static boolean busy;

    private Updater() { }

    /** What latest.json says, checked. */
    static final class Manifest {
        long versionCode; String versionName, file, sha256, notes; long size; String from;

        static Manifest parse(String json) {
            try {
                JSONObject o = new JSONObject(json);
                Manifest m = new Manifest();
                m.versionCode = o.getLong("versionCode");
                m.versionName = o.optString("versionName", "").trim();
                m.file = o.getString("file");
                m.size = o.getLong("size");
                m.sha256 = o.getString("sha256").toLowerCase(Locale.ROOT);
                m.notes = o.optString("notes", "");
                if (m.versionCode <= 0 || m.versionCode > Integer.MAX_VALUE || !m.versionName.matches("^[0-9A-Za-z._ -]{1,30}$")
                        || !FILE.matcher(m.file).matches() || m.size <= 0 || m.size > MAX_APK || !SHA256.matcher(m.sha256).matches()) return null;
                if (m.notes.length() > 2000) m.notes = m.notes.substring(0, 2000);
                return m;
            } catch (JSONException e) {
                return null;
            }
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("versionCode", versionCode).put("versionName", versionName).put("file", file)
                    .put("size", size).put("sha256", sha256).put("notes", notes).put("from", from == null ? "" : from);
        }
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** Whether to look on GitHub too (on unless the person switched it off). */
    static boolean useGithub(Context c) { return prefs(c).getBoolean("github", true); }

    static void setGithub(Context c, boolean on) { prefs(c).edit().putBoolean("github", on).apply(); }

    /** GitHub's address; debug builds may point it at a test relay on the PC (testGithub = http://10.0.2.2:PORT/pup-update/). */
    static String githubBase(Context c) {
        if (BuildConfig.DEBUG) {
            String t = prefs(c).getString("testGithub", "");
            if (t.startsWith("http://10.0.2.2:") || t.startsWith("http://127.0.0.1:")) return t.endsWith("/") ? t : t + "/";
        }
        return GITHUB;
    }

    static long currentVersion(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return BuildConfig.VERSION_CODE;
        }
    }

    private static Manifest latest(Context c) {
        String s = prefs(c).getString("latest", null);
        if (s == null) return null;
        Manifest m = Manifest.parse(s);
        if (m != null) try { m.from = new JSONObject(s).optString("from", ""); } catch (JSONException ignored) { }
        return m;
    }

    private static File apkFile(Context c) { return new File(new File(c.getCacheDir(), "update"), "update.apk"); }

    // ------------------------------------------------------------------------------- Samsung Auto Blocker (2.5.13)
    // Auto Blocker (One UI 6+, Android 14+) stops every install that isn't from the Play Store or Galaxy Store, this
    // updater's too, and no app can get around it. So on Samsung phones the page asks the person to switch it off for
    // a moment, opens that screen for them (Samsung asks for their fingerprint or PIN), and reminds them to switch it
    // back on afterwards. The app never changes the setting itself.

    /** A Samsung phone that may have Auto Blocker. Debug builds can pretend, for testing on an emulator. */
    static boolean samsung(Context c) {
        if (BuildConfig.DEBUG && prefs(c).getBoolean("testSamsung", false)) return true;
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER) && Build.VERSION.SDK_INT >= 34;
    }

    /** Where Samsung keeps Auto Blocker (listed in the manifest's queries, so the app may look inside them). */
    static final String[] AUTO_BLOCKER_PACKAGES = {"com.android.settings", "com.samsung.android.lool", "com.samsung.android.sm.devicesecurity"};

    /**
     * Samsung doesn't publish a way to open the Auto Blocker screen, and its name moves between One UI versions, so
     * look for an activity anyone may open whose name says Auto Blocker. null: none found.
     */
    static Intent autoBlockerScreen(Context c) {
        PackageManager pm = c.getPackageManager();
        String bestPkg = null, best = null;
        int bestScore = -1;
        for (String pkg : AUTO_BLOCKER_PACKAGES) {
            try {
                PackageInfo p = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
                if (p.activities == null) continue;
                for (android.content.pm.ActivityInfo a : p.activities) {
                    String n = a.name.toLowerCase(Locale.ROOT);
                    if (!a.exported || !a.enabled || a.permission != null || !n.replace("_", "").contains("autoblocker")) continue;
                    if (n.contains("dialog") || n.contains("popup") || n.contains("notice") || n.contains("receiver")) continue;
                    int score = (n.contains("setting") ? 2 : 0) + (n.endsWith("activity") ? 1 : 0);
                    if (score > bestScore) { bestScore = score; bestPkg = pkg; best = a.name; }
                }
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { /* not on this phone, or too big to list */ }
        }
        return best == null ? null : new Intent().setClassName(bestPkg, best);
    }

    /** Open Auto Blocker if it can be found, else Security and privacy. Returns "autoblocker", "security" or "failed". */
    static String openAutoBlocker(android.app.Activity a) {
        Intent exact = autoBlockerScreen(a);
        if (exact != null) try { a.startActivity(exact); return "autoblocker"; } catch (RuntimeException ignored) { }
        try { a.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); return "security"; } catch (RuntimeException ignored) { }
        try { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); return "security"; } catch (RuntimeException e) { return "failed"; }
    }

    static boolean canInstall(Context c) {
        return Build.VERSION.SDK_INT < 26 || c.getPackageManager().canRequestPackageInstalls();
    }

    /** Where things stand, for the page. Also clears a download that's been installed (or is no longer newer). */
    static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        try {
            long cur = currentVersion(c);
            Manifest m = latest(c);
            boolean newer = m != null && m.versionCode > cur;
            SharedPreferences p = prefs(c);
            boolean ready = newer && p.getLong("readyVersion", 0) == m.versionCode && apkFile(c).length() == m.size;
            if (!newer) { deleteApk(c); if (p.getLong("readyVersion", 0) != 0) p.edit().remove("readyVersion").apply(); }
            o.put("current", cur).put("currentName", BuildConfig.VERSION_NAME).put("checkedAt", p.getLong("checkedAt", 0))
                    .put("newer", newer).put("ready", ready).put("canInstall", canInstall(c)).put("samsung", samsung(c))
                    .put("busy", busy()).put("error", p.getString("error", "")).put("github", useGithub(c));
            if (m != null) o.put("latest", m.json());
        } catch (JSONException ignored) { }
        return o;
    }

    private static boolean busy() { synchronized (lock) { return busy; } }

    private static boolean begin() { synchronized (lock) { if (busy) return false; busy = true; return true; } }

    private static void end() { synchronized (lock) { busy = false; } }

    private static void deleteApk(Context c) {
        File f = apkFile(c);
        if (f.exists() && !f.delete()) f.deleteOnExit();
    }

    /** Tell the page, if it's open. */
    static void emit(Context c, String stage, JSONObject extra) {
        JSONObject o = status(c);
        try {
            o.put("stage", stage);
            // Every stage but progress is the last word from its thread, which is about to finish.
            if (!"progress".equals(stage)) o.put("busy", false);
            if (extra != null) for (java.util.Iterator<String> it = extra.keys(); it.hasNext(); ) { String k = it.next(); o.put(k, extra.get(k)); }
        } catch (JSONException ignored) { }
        MainActivity m = MainActivity.currentActivity();
        if (m != null) m.sendEvent("update", o);
    }

    private static void fail(Context c, String message) {
        prefs(c).edit().putString("error", message).apply();
        JSONObject e = new JSONObject();
        try { e.put("message", message); } catch (JSONException ignored) { }
        emit(c, "failed", e);
    }

    // ------------------------------------------------------------------------------------------------- check

    /** Ask the relays what the newest version is, on a background thread. Emits "checked" (or "failed"). */
    static void check(final Context app, final LanSync sync) {
        if (!begin()) return;
        new Thread(() -> {
            try {
                List<Map.Entry<String, List<InetSocketAddress>>> relays = sync.updateRelays();
                boolean github = useGithub(app);
                if (relays.isEmpty() && !github) { fail(app, "norelay"); return; }
                Manifest best = null;
                boolean reached = false;
                for (Map.Entry<String, List<InetSocketAddress>> r : relays) {
                    for (InetSocketAddress a : r.getValue()) {
                        try {
                            byte[] body = fetch(a, PATH + "latest.json", MAX_MANIFEST, null, null);
                            reached = true;
                            if (body == null) break; // this relay hands out no updates
                            Manifest m = Manifest.parse(new String(body, StandardCharsets.UTF_8));
                            if (m != null && (best == null || m.versionCode > best.versionCode)) { m.from = r.getKey(); best = m; }
                            break;
                        } catch (IOException ignored) { /* try its other address, then the next relay */ }
                    }
                }
                if (github) {
                    try {
                        byte[] body = web(app, "latest.json", MAX_MANIFEST, null, null);
                        reached = true;
                        Manifest m = body == null ? null : Manifest.parse(new String(body, StandardCharsets.UTF_8));
                        if (m != null && (best == null || m.versionCode > best.versionCode)) { m.from = GITHUB_FROM; best = m; }
                    } catch (IOException ignored) { /* the relays may have answered */ }
                }
                SharedPreferences.Editor e = prefs(app).edit().putLong("checkedAt", System.currentTimeMillis()).remove("error");
                if (best != null) e.putString("latest", best.json().toString());
                e.apply();
                if (!reached) fail(app, "unreachable");
                else emit(app, "checked", null);
            } catch (Exception e) {
                fail(app, "unreachable");
            } finally {
                end();
            }
        }, "pup-update-check").start();
    }

    /**
     * Right after this app was updated (2.13.1): tell its relays the new version (X-Pup-App on a latest.json request),
     * so a PupRelay that doesn't know of it yet looks for a relay update at once. Nothing else is sent; answers are
     * ignored. Blocks for at most about 8 seconds in all.
     */
    static void tellRelays(Context app) {
        final long until = System.currentTimeMillis() + 8000;
        Thread t = new Thread(() -> {
            try {
                for (Map.Entry<String, List<InetSocketAddress>> r : SyncHub.lanSync(app).updateRelays()) {
                    for (InetSocketAddress a : r.getValue()) {
                        if (System.currentTimeMillis() > until) return;
                        try { fetch(a, PATH + "latest.json", MAX_MANIFEST, null, null); break; } catch (IOException ignored) { /* its other address */ }
                    }
                }
            } catch (RuntimeException ignored) { /* never let this get in the way of the update */ }
        }, "pup-update-tell");
        t.start();
        try { t.join(8000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ---------------------------------------------------------------------------------------------- download

    /** Download the newest version (if needed), check it, then hand it to Android to ask the person. */
    static void install(final Context app, final LanSync sync) {
        final Manifest m = latest(app);
        if (m == null || m.versionCode <= currentVersion(app)) { fail(app, "nothing"); return; }
        if (!canInstall(app)) {
            // Android lets the person allow installs from this app; when they come back, the page asks again.
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.getPackageName()));
            MainActivity a = MainActivity.currentActivity();
            try {
                if (a != null) a.startActivity(i);
                else app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                emit(app, "permission", null);
            } catch (RuntimeException e) {
                fail(app, "permission");
            }
            return;
        }
        if (!begin()) return;
        new Thread(() -> {
            try {
                File f = apkFile(app);
                if (prefs(app).getLong("readyVersion", 0) != m.versionCode || f.length() != m.size) {
                    prefs(app).edit().remove("readyVersion").remove("error").apply();
                    if (!download(app, sync, m, f)) return;
                }
                String bad = verify(app, f, m);
                if (bad != null) { deleteApk(app); prefs(app).edit().remove("readyVersion").apply(); fail(app, bad); return; }
                prefs(app).edit().putLong("readyVersion", m.versionCode).apply();
                emit(app, "installing", null);
                commit(app, f);
            } catch (Exception e) {
                fail(app, "install");
            } finally {
                end();
            }
        }, "pup-update-install").start();
    }

    private static boolean download(Context app, LanSync sync, Manifest m, File f) throws NoSuchAlgorithmException {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) { fail(app, "space"); return false; }
        // Where it was found first (its own relay, or GitHub), then any other.
        List<Map.Entry<String, List<InetSocketAddress>>> relays = sync.updateRelays();
        java.util.Collections.sort(relays, (x, y) -> Boolean.compare(!x.getKey().equals(m.from), !y.getKey().equals(m.from)));
        final int[] lastPct = {-1};
        boolean github = useGithub(app);
        if (github && GITHUB_FROM.equals(m.from)) { Boolean got = fromGithub(app, m, f, lastPct); if (got != null) return got; }
        for (Map.Entry<String, List<InetSocketAddress>> r : relays) {
            for (InetSocketAddress a : r.getValue()) {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                try (OutputStream out = new FileOutputStream(f)) {
                    byte[] none = fetch(a, PATH + m.file, m.size, out, progress(app, m, sha, lastPct));
                    if (none == null) break; // not on this relay
                } catch (IOException e) {
                    continue;
                }
                if (f.length() == m.size && hex(sha.digest()).equals(m.sha256)) return true;
                deleteApk(app);
                fail(app, "corrupt"); // the relay sent something else than latest.json describes: don't try another
                return false;
            }
        }
        if (github && !GITHUB_FROM.equals(m.from)) { Boolean got = fromGithub(app, m, f, lastPct); if (got != null) return got; }
        deleteApk(app);
        fail(app, "unreachable");
        return false;
    }

    private static Sink progress(Context app, Manifest m, MessageDigest sha, int[] lastPct) {
        return done -> {
            sha.update(done.buf, 0, done.n);
            int pct = (int) (done.total * 100 / m.size);
            if (pct >= lastPct[0] + 5) {
                lastPct[0] = pct;
                JSONObject e = new JSONObject();
                try { e.put("percent", pct); } catch (JSONException ignored) { }
                emit(app, "progress", e);
            }
        };
    }

    /** The APK from GitHub. true: got it, false: it wasn't what latest.json says (failed), null: not there. */
    private static Boolean fromGithub(Context app, Manifest m, File f, int[] lastPct) throws NoSuchAlgorithmException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = new FileOutputStream(f)) {
            if (web(app, m.file, m.size, out, progress(app, m, sha, lastPct)) == null) return null;
        } catch (IOException e) {
            return null;
        }
        if (f.length() == m.size && hex(sha.digest()).equals(m.sha256)) return true;
        deleteApk(app);
        fail(app, "corrupt");
        return false;
    }

    /** Is this file the update latest.json describes, for this app, newer, and signed like the installed app? null: yes. */
    static String verify(Context c, File f, Manifest m) {
        try {
            if (f.length() != m.size) return "corrupt";
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) sha.update(buf, 0, n);
            }
            if (!hex(sha.digest()).equals(m.sha256)) return "corrupt";
            PackageManager pm = c.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
            PackageInfo theirs = pm.getPackageArchiveInfo(f.getPath(), flags);
            if (theirs == null || !c.getPackageName().equals(theirs.packageName)) return "notours";
            long code = Build.VERSION.SDK_INT >= 28 ? theirs.getLongVersionCode() : theirs.versionCode;
            if (code != m.versionCode || code <= currentVersion(c)) return "older";
            PackageInfo mine = pm.getPackageInfo(c.getPackageName(), flags);
            Set<String> a = signers(theirs), b = signers(mine);
            if (a.isEmpty() || !a.equals(b)) return "notours";
            return null;
        } catch (Exception e) {
            return "corrupt";
        }
    }

    /** The certificates a package is signed with now (not past ones it rotated from). */
    @SuppressWarnings("deprecation")
    private static Set<String> signers(PackageInfo p) throws NoSuchAlgorithmException {
        Signature[] sigs;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo s = p.signingInfo;
            if (s == null) return new HashSet<>();
            if (s.hasMultipleSigners()) sigs = s.getApkContentsSigners();
            else {
                Signature[] h = s.getSigningCertificateHistory();
                sigs = h == null || h.length == 0 ? new Signature[0] : new Signature[]{h[h.length - 1]};
            }
        } else {
            sigs = p.signatures;
        }
        Set<String> out = new HashSet<>();
        if (sigs != null) for (Signature g : sigs) out.add(hex(MessageDigest.getInstance("SHA-256").digest(g.toByteArray())));
        return out;
    }

    // ----------------------------------------------------------------------------------------------- install

    private static void commit(Context c, File f) throws IOException {
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        // Always ask the person, even where Android would let an app update itself quietly.
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(f); OutputStream out = session.openWrite("base.apk", 0, f.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            // Explicit, to our own receiver that nothing else can reach. Mutable so Android can add the result.
            Intent result = new Intent(c, UpdateResultReceiver.class).setAction(ACTION_RESULT).setPackage(c.getPackageName());
            int mutable = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(c, id, result, PendingIntent.FLAG_UPDATE_CURRENT | mutable);
            session.commit(pi.getIntentSender());
        } catch (IOException | RuntimeException e) {
            try { installer.abandonSession(id); } catch (RuntimeException ignored) { }
            throw e;
        }
    }

    // ----------------------------------------------------------------------------------------------- network

    static final class Chunk { byte[] buf; int n; long total; }

    interface Sink { void got(Chunk c); }

    /**
     * GET a file from a relay over a plain socket (the relay speaks just enough HTTP). Returns the body, or when out is
     * given, writes it there and returns an empty array. null: the relay doesn't have it (404). Refuses anything over max.
     */
    static byte[] fetch(InetSocketAddress a, String path, long max, OutputStream out, Sink sink) throws IOException {
        // 2.8: plainly, or inside TLS where a network lets only web traffic through (sync.RelayTransport).
        Socket opened = com.puptracker.app.sync.RelayTransport.open(a, 6000, false);
        boolean answered = false;
        try (Socket s = opened) {
            s.setSoTimeout(20_000);
            // X-Pup-App (2.13): a relay that sees a newer app than it knows of looks for a relay update.
            s.getOutputStream().write(("GET " + path + " HTTP/1.0\r\nHost: relay\r\nX-Pup-App: " + BuildConfig.VERSION_CODE
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            String status = line(in);
            if (status == null || !status.startsWith("HTTP/1.")) throw new IOException("not http");
            answered = true;
            com.puptracker.app.sync.RelayTransport.worked(a, opened);
            long length = -1;
            for (String h; (h = line(in)) != null && !h.isEmpty(); ) {
                int colon = h.indexOf(':');
                if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                    try { length = Long.parseLong(h.substring(colon + 1).trim()); } catch (NumberFormatException e) { throw new IOException("bad length"); }
                }
            }
            String[] parts = status.split(" ");
            if (parts.length >= 2 && parts[1].equals("404")) return null;
            if (parts.length < 2 || !parts[1].equals("200")) throw new IOException("status " + status);
            if (length < 0 || length > max) throw new IOException("too big");
            ByteArrayOutputStream mem = out == null ? new ByteArrayOutputStream((int) Math.min(length, MAX_MANIFEST)) : null;
            byte[] buf = new byte[64 * 1024];
            Chunk chunk = new Chunk();
            chunk.buf = buf;
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("cut short");
                if (out != null) out.write(buf, 0, n); else mem.write(buf, 0, n);
                left -= n;
                chunk.n = n;
                chunk.total = length - left;
                if (sink != null) sink.got(chunk);
            }
            return out == null ? mem.toByteArray() : new byte[0];
        } catch (IOException e) {
            if (!answered) com.puptracker.app.sync.RelayTransport.failed(a, opened);
            throw e;
        }
    }

    /**
     * GET a release file from GitHub over HTTPS (GitHub sends it on from its download host; never to plain http).
     * Same results as fetch: the body, or with out an empty array; null when it isn't there.
     */
    static byte[] web(Context c, String name, long max, OutputStream out, Sink sink) throws IOException {
        String base = githubBase(c);
        if (base.startsWith("http://")) { // debug test: a test relay on the PC stands in for GitHub
            Uri u = Uri.parse(base);
            return fetch(new InetSocketAddress(u.getHost(), u.getPort()), u.getPath() + name, max, out, sink);
        }
        java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(base + name).openConnection();
        if (!(h instanceof javax.net.ssl.HttpsURLConnection)) throw new IOException("not https");
        try {
            h.setInstanceFollowRedirects(true);
            h.setConnectTimeout(15_000);
            h.setReadTimeout(30_000);
            h.setRequestProperty("User-Agent", "PupTracker/" + BuildConfig.VERSION_NAME);
            int code = h.getResponseCode();
            if (code == 404) return null;
            if (code != 200 || !"https".equals(h.getURL().getProtocol())) throw new IOException("status " + code);
            long length = -1;
            try { length = Long.parseLong(h.getHeaderField("Content-Length")); } catch (NumberFormatException e) { /* not given */ }
            if (length > max) throw new IOException("too big");
            ByteArrayOutputStream mem = out == null ? new ByteArrayOutputStream() : null;
            byte[] buf = new byte[64 * 1024];
            Chunk chunk = new Chunk();
            chunk.buf = buf;
            long total = 0;
            try (InputStream in = h.getInputStream()) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > max) throw new IOException("too big");
                    if (out != null) out.write(buf, 0, n); else mem.write(buf, 0, n);
                    chunk.n = n;
                    chunk.total = total;
                    if (sink != null) sink.got(chunk);
                }
            }
            if (length >= 0 && total != length) throw new IOException("cut short");
            return out == null ? mem.toByteArray() : new byte[0];
        } finally {
            h.disconnect();
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int b; (b = in.read()) >= 0; ) {
            if (b == '\n') return sb.toString().replace("\r", "");
            if (sb.length() > 4096) throw new IOException("header too long");
            sb.append((char) b);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }
}
