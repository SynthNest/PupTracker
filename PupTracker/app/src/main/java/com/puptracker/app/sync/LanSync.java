package com.puptracker.app.sync;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Direct phone-to-phone pairing and sync over the local network. No server, account or internet.
 *
 * <ul>
 *   <li>Listens only while the app is in the foreground (or while showing a pairing code), or while
 *       the user has turned on Live notifications (then a visible foreground service keeps it running).</li>
 *   <li>Accepts connections only from private/link-local addresses; connects only to IP literals in
 *       private ranges, so data cannot be sent to the internet or trigger DNS lookups.</li>
 *   <li>The shared key is wrapped with an Android Keystore key and never included in backups.</li>
 *   <li>Partners find each other with mDNS using an opaque fingerprint of the shared key.</li>
 *   <li>Internet sync (off unless the user turns it on, see {@link RemoteLink}): only after the local network has
 *       been tried. Pairing never happens over the internet. A connection from a public address gets no answer at
 *       all until it proves it holds the pair's key, and such connections are rate limited.</li>
 * </ul>
 */
public final class LanSync {
    public interface Listener {
        void onSyncEvent(String type, JSONObject data);
        /** Merge the partner's payload into local data (runs the web app) and return our merged payload. */
        String mergeFromPartner(String payloadJson) throws Exception;
    }

    public static final int DEFAULT_PORT = 47391;
    private static final String TAG = "PupSync";
    private static final String PREFS = "pup_sync";
    private static final String SERVICE_TYPE = "_puptracker._tcp";
    private static final String KEYSTORE_ALIAS = "pup_sync_wrap";
    private static final long PAIRING_TTL_MS = 10 * 60 * 1000;
    private static final int MAX_PAIRING_FAILURES = 5;
    private static final int TIMEOUT_MS = 30_000;
    private static final int MEDIA_TIMEOUT_MS = 8_000;
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$");

    private final Context ctx;
    private final Listener listener;
    private final boolean allowLoopback;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService handlers = Executors.newFixedThreadPool(2);
    private final Object mergeLock = new Object();

    private ServerSocket server;
    private Thread serverThread;
    private volatile boolean foreground;
    private volatile boolean background; // Live notifications: keep listening while the app is closed
    private volatile String pairingCode;
    private volatile long pairingExpires;
    private volatile int pairingFailures;
    private volatile String myInfoJson = "{}";

    // Internet sync (see RemoteLink). Off unless the user turns it on; the local network is always tried first.
    private static final int REMOTE_CONNECT_MS = 5000;
    private static final long WINDOW_MS = 30_000;        // both phones try a firewall punch at the start of every half minute
    private static final long WINDOW_OPEN_MS = 12_000;
    private static final long PENDING_MS = 15 * 60_000;    // keep trying a waiting sync this long
    // In the background (Live notifications on), the phone wakes for a meeting slot every few minutes instead of every
    // half minute: often while the couple were recently in touch, less often later. Both cadences line up on the clock.
    private static final long BG_RECENT_MS = 2 * 60_000, BG_IDLE_MS = 6 * 60_000, RECENT_USE_MS = 30 * 60_000;
    private static final long WINDOW_DIRECT_MS = 1500;      // per address, when retrying directly inside a meeting slot
    public static final String ACTION_PUNCH_WAKE = "com.puptracker.app.PUNCH_WAKE";
    private static final long ADDR_RESEND_MS = 30 * 60 * 1000;
    private static final long CODE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private final RemoteLink.ReplayCache replay = new RemoteLink.ReplayCache(1024);
    private final ExecutorService publicHandlers = Executors.newFixedThreadPool(2);
    private final AtomicInteger publicActive = new AtomicInteger();
    private final Object publicLock = new Object();
    private long publicMinute;
    private int publicCount;
    private final Object remoteLock = new Object();
    private Work pending;                 // guarded by remoteLock
    private Thread punchThread;           // guarded by this
    private Object netCallback;           // ConnectivityManager.NetworkCallback, guarded by this
    private volatile boolean remoteTestMode; // debug builds only: treat the partner as far away
    private volatile String lastRoute = "";
    private volatile String lastSentInfo = "";
    private volatile long lastSentInfoAt;
    private volatile String lastSeenInfo = "";
    private volatile long lastActiveAt = System.currentTimeMillis(); // last time this phone was used or synced
    private volatile long wakeScheduledFor;

    // Remote pairing (see RemotePair)
    private volatile RemotePair.Invite invite;         // an invite this phone sent, waiting for the partner
    private volatile String inviteReplyInfo;            // the joining phone's addresses, from its reply code
    private volatile int inviteAttempts, inviteWrongKnocks;
    private volatile RemotePair.Invite joining;        // an invite this phone is joining
    private volatile String joinReply;                  // reply code for the inviting phone, when it couldn't be reached
    private final AtomicBoolean pairingBusy = new AtomicBoolean();
    private final LinkedBlockingQueue<Boolean> sasAnswer = new LinkedBlockingQueue<>();
    private volatile JSONObject pendingSas;             // the check number on screen, waiting for an answer
    private volatile boolean sasShown;
    private Thread pairThread;                          // guarded by this

    /** Something waiting to be sent over the internet in the next punch window. */
    private static final class Work {
        String payload;                               // a sync to send, or null
        final List<String> media = new ArrayList<>(); // proof files to fetch
        boolean test;                                 // the user tapped "Test connection"
        long since = System.currentTimeMillis();
        boolean done() { return payload == null && media.isEmpty() && !test; }
    }

    /** An open connection to the partner: the plain local protocol, or an internet session. */
    private static final class Route {
        final Socket socket;
        final boolean session;
        final String via;
        Route(Socket socket, boolean session, String via) { this.socket = socket; this.session = session; this.via = via; }
        void close() { closeQuietly(socket); }
    }

    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicastLock;

    public LanSync(Context context, Listener listener, boolean allowLoopback) {
        this.ctx = context.getApplicationContext();
        this.listener = listener;
        this.allowLoopback = allowLoopback;
    }

    /** Where proof photos and recordings live (app-private storage). */
    public static ProofFiles proofFiles(Context c) { return new ProofFiles(new java.io.File(c.getFilesDir(), "proof")); }

    private SharedPreferences prefs() { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    // ----------------------------------------------------------------- status

    public synchronized boolean isPaired() { return loadKey() != null && prefs().contains("peerDeviceId"); }

    public synchronized String status() {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = prefs();
            // Whether a pairing is stored. Not isPaired(): a moment's Keystore hiccup must not look like an unlink.
            boolean paired = p.contains("key") && p.contains("peerDeviceId");
            o.put("paired", paired);
            if (paired) {
                o.put("peerDeviceId", p.getString("peerDeviceId", ""));
                o.put("peerName", p.getString("peerName", ""));
                o.put("peerRole", p.getString("peerRole", "solo"));
                o.put("peerHost", p.getString("peerHost", ""));
                o.put("peerPort", p.getInt("peerPort", DEFAULT_PORT));
                o.put("lastSync", p.getLong("lastSync", 0));
                o.put("remote", remoteStatus());
            }
            RemotePair.Invite inv = activeInvite();
            if (inv != null) {
                JSONObject i = new JSONObject();
                i.put("invite", RemotePair.encodeInvite(inv)); i.put("expiresAt", inv.expiresAt); i.put("hasReply", inviteReplyInfo != null);
                o.put("remoteInvite", i);
            }
            RemotePair.Invite j = joining;
            if (j != null) {
                JSONObject i = new JSONObject();
                i.put("expiresAt", j.expiresAt);
                if (joinReply != null) i.put("reply", joinReply);
                o.put("remoteJoin", i);
            }
            if (pendingSas != null) o.put("remoteVerify", pendingSas);
            boolean pairing = activePairingCode() != null;
            o.put("pairing", pairing);
            if (pairing) {
                o.put("code", SyncCrypto.formatCode(pairingCode));
                o.put("expiresAt", pairingExpires);
            }
            o.put("port", server != null ? server.getLocalPort() : DEFAULT_PORT);
            o.put("addresses", new JSONArray(localAddresses()));
        } catch (JSONException ignored) { }
        return o.toString();
    }

    // ----------------------------------------------------------------- lifecycle

    public synchronized void onForeground() {
        foreground = true;
        lastActiveAt = System.currentTimeMillis();
        notifyAll(); // the punch thread switches to half-minute slots at once
        if (isPaired()) { ensureServer(); startNsd(); startRemote(); }
    }

    public synchronized void onBackground() {
        foreground = false;
        lastActiveAt = System.currentTimeMillis();
        pairingCode = null;
        if (background && isPaired()) return; // the Live notifications service keeps listening
        if (activeInvite() != null || joining != null) return; // a remote pairing survives a trip to the messenger
        stopNsd();
        stopServer();
        stopRemote();
    }

    /** Called by LiveService: listen for the partner even while the app is closed. */
    public synchronized void setBackgroundListening(boolean on) {
        background = on;
        if (on && isPaired()) { ensureServer(); startNsd(); startRemote(); }
        else if (!on && !foreground && activePairingCode() == null) { stopNsd(); stopServer(); stopRemote(); }
    }

    public boolean isListening() { ServerSocket s = server; return s != null && !s.isClosed(); }

    public void shutdown() {
        onBackground();
        io.shutdownNow();
        handlers.shutdownNow();
        publicHandlers.shutdownNow();
    }

    // ----------------------------------------------------------------- pairing (host)

    public synchronized String startPairing(String infoJson) {
        JSONObject r = new JSONObject();
        try {
            if (parsePeer(infoJson) == null) { r.put("error", "Invalid device info."); return r.toString(); }
            List<String> addrs = localAddresses();
            if (addrs.isEmpty()) { r.put("error", "Connect to Wi-Fi first."); return r.toString(); }
            myInfoJson = infoJson;
            pairingCode = SyncCrypto.newPairingCode(random);
            pairingExpires = System.currentTimeMillis() + PAIRING_TTL_MS;
            pairingFailures = 0;
            if (!ensureServer()) { pairingCode = null; r.put("error", "Couldn't open a local connection."); return r.toString(); }
            r.put("code", SyncCrypto.formatCode(pairingCode));
            r.put("port", server.getLocalPort());
            r.put("addresses", new JSONArray(addrs));
            r.put("expiresAt", pairingExpires);
        } catch (JSONException ignored) { }
        return r.toString();
    }

    public synchronized void cancelPairing() {
        pairingCode = null;
        if (!isPaired()) stopServer();
    }

    private String activePairingCode() {
        String c = pairingCode;
        if (c == null) return null;
        if (System.currentTimeMillis() > pairingExpires || pairingFailures >= MAX_PAIRING_FAILURES) { pairingCode = null; return null; }
        return c;
    }

    // ----------------------------------------------------------------- pairing (joining phone)

    public void joinPairing(final String host, final int port, final String rawCode, final String infoJson) {
        final String code = SyncCrypto.normalizeCode(rawCode);
        final InetAddress addr = parseAllowedHost(host);
        if (code == null || addr == null || port < 1024 || port > 65535 || parsePeer(infoJson) == null) {
            emit("pairResult", "ok", false, "error", code == null ? "That code doesn't look right." : "Use the address shown on your partner's phone (for example 192.168.1.20).");
            return;
        }
        io.execute(() -> {
            try (Socket s = connect(addr, port)) {
                SyncProtocol.PairResult res = SyncProtocol.pair(s.getInputStream(), s.getOutputStream(), code, infoJson, random, SyncCrypto.PBKDF2_ITERATIONS);
                JSONObject peer = parsePeer(res.hostInfoJson);
                if (peer == null) throw new IOException("bad peer info");
                synchronized (LanSync.this) {
                    storePairing(res.key, peer, addr.getHostAddress(), port);
                    myInfoJson = infoJson;
                    if (foreground || background) { ensureServer(); startNsd(); }
                }
                SyncCrypto.wipe(res.key);
                JSONObject d = new JSONObject();
                d.put("ok", true); d.put("initiator", true); d.put("peer", peer);
                listener.onSyncEvent("pairResult", d);
            } catch (Exception e) {
                Log.w(TAG, "pairing failed: " + e.getClass().getSimpleName());
                emit("pairResult", "ok", false, "error", e instanceof SocketTimeoutException || e instanceof java.net.ConnectException
                        ? "Couldn't reach that phone. Check the address and that both phones are on the same Wi-Fi."
                        : "Pairing didn't work. Check the code (it works once and expires after 10 minutes).");
            }
        });
    }

    // ----------------------------------------------------------------- sync

    public synchronized void setPeerAddress(String host, int port) {
        if (parseAllowedHost(host) == null || port < 1024 || port > 65535) return;
        prefs().edit().putString("peerHost", host).putInt("peerPort", port).apply();
    }

    /** Start a sync with the partner. Returns false if not paired or the partner's address is unknown. */
    public boolean syncNow(final String payloadJson) {
        final byte[] key;
        final InetAddress addr;
        final int port;
        final boolean remote;
        synchronized (this) {
            key = loadKey();
            SharedPreferences p = prefs();
            addr = parseAllowedHost(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
            remote = remoteOn();
        }
        if (key == null || (addr == null && !remote) || payloadJson == null || payloadJson.length() > SyncProtocol.MAX_FRAME / 2) { SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            Route r = null;
            try {
                // The local network first, exactly as without internet sync; then the partner's internet addresses.
                r = openRoute(addr, port, key, remote, TIMEOUT_MS);
                if (r == null) {
                    Work w = new Work();
                    w.payload = payloadJson;
                    if (remote && queueForWindow(w)) { emit("syncWaiting", "waiting", "1"); return; }
                    throw new IOException("partner not reachable");
                }
                if (!r.session) {
                    String reply = SyncProtocol.sync(r.socket.getInputStream(), r.socket.getOutputStream(), key, payloadJson, random);
                    syncSucceeded("wifi", reply);
                    r.close();
                    if (remote) shareAddressesOverLan(addr, port, key);
                } else {
                    Work w = new Work();
                    w.payload = payloadJson;
                    runClient(r, key, w);
                }
            } catch (Exception e) {
                Log.w(TAG, "sync failed: " + e.getClass().getSimpleName() + (com.puptracker.app.BuildConfig.DEBUG ? " " + e.getMessage() : ""));
                emit("syncResult", "ok", false, "error", remote ? remoteFailure() : "Couldn't reach your partner. Both phones need the app open on the same Wi-Fi.");
            } finally {
                if (r != null) r.close();
                SyncCrypto.wipe(key);
            }
        });
        return true;
    }

    private void syncSucceeded(String via, String reply) throws JSONException {
        prefs().edit().putLong("lastSync", System.currentTimeMillis()).apply();
        lastActiveAt = System.currentTimeMillis();
        lastRoute = via;
        JSONObject d = new JSONObject();
        d.put("ok", true); d.put("payload", reply);
        listener.onSyncEvent("syncResult", d);
    }

    /**
     * Fetch proof files from the partner, one connection each, and keep the ones that check out.
     * Reports "mediaReady" { got: [ids], missing: [ids], ok }.
     */
    public boolean fetchMedia(final List<String> wanted) {
        final ProofFiles files = proofFiles(ctx);
        final List<String> ids = new ArrayList<>();
        for (String id : wanted) if (ProofFiles.validId(id) && !files.has(id) && !ids.contains(id) && ids.size() < 30) ids.add(id);
        if (ids.isEmpty()) return false;
        final byte[] key;
        final InetAddress addr;
        final int port;
        final boolean remote;
        synchronized (this) {
            key = loadKey();
            SharedPreferences p = prefs();
            addr = parseAllowedHost(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
            remote = remoteOn();
        }
        if (key == null || (addr == null && !remote)) { if (key != null) SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            JSONArray got = new JSONArray(), missing = new JSONArray();
            boolean reached = false;
            try {
                if (addr != null && !remoteTestMode) for (String id : ids) {
                    if (files.has(id)) { got.put(id); continue; }
                    // The partner answers a file request straight away (no merge), so don't wait as long as for a sync.
                    try (Socket s = connect(addr, port, MEDIA_TIMEOUT_MS)) {
                        byte[] data = SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), key, id, random);
                        reached = true;
                        if (data != null && ProofFiles.looksRight(id, data)) { files.write(id, data); got.put(id); }
                        else missing.put(id);
                    } catch (Exception e) {
                        Log.w(TAG, "media fetch failed: " + e.getClass().getSimpleName());
                        missing.put(id);
                        if (!reached) break; // the partner isn't there: don't try the rest now
                    }
                }
                if (!reached && remote) {
                    // Not on the same network: try over the internet, or in the next punch window.
                    Route r = openDirect(key, TIMEOUT_MS);
                    if (r != null) {
                        got = new JSONArray(); missing = new JSONArray();
                        try { reached = fetchOverSession(r, key, ids, got, missing); } finally { r.close(); }
                    } else {
                        Work w = new Work();
                        w.media.addAll(ids);
                        if (queueForWindow(w)) return; // reported when the window has run
                    }
                }
            } finally {
                SyncCrypto.wipe(key);
            }
            try {
                JSONObject d = new JSONObject();
                d.put("ok", reached); d.put("got", got); d.put("missing", missing);
                listener.onSyncEvent("mediaReady", d);
            } catch (JSONException ignored) { }
        });
        return true;
    }

    public synchronized void unpair() {
        stopRemote();
        lastRoute = "";
        prefs().edit().clear().apply();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(KEYSTORE_ALIAS);
        } catch (Exception ignored) { }
        stopNsd();
        if (activePairingCode() == null) stopServer();
    }

    // ----------------------------------------------------------------- server

    private synchronized boolean ensureServer() {
        if (server != null && !server.isClosed()) return true;
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            try { ss.bind(new InetSocketAddress(DEFAULT_PORT)); }
            catch (IOException busy) { ss.close(); ss = new ServerSocket(); ss.bind(new InetSocketAddress(0)); }
            server = ss;
            final ServerSocket accepting = ss;
            serverThread = new Thread(() -> acceptLoop(accepting), "pup-sync-server");
            serverThread.setDaemon(true);
            serverThread.start();
            return true;
        } catch (IOException e) {
            server = null;
            return false;
        }
    }

    private synchronized void stopServer() {
        if (server != null) { try { server.close(); } catch (IOException ignored) { } }
        server = null;
        serverThread = null;
    }

    private void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            final Socket s;
            try { s = ss.accept(); } catch (IOException e) { break; }
            InetAddress remote = s.getInetAddress();
            if (isAllowedPeer(remote)) { handlers.execute(() -> handle(s)); continue; }
            // From the internet: only with internet sync on, a few at a time, and silent until the knock checks out.
            if ((!remoteOn() && activeInvite() == null) || !admitPublic()) { closeQuietly(s); continue; }
            try { publicHandlers.execute(() -> handlePublic(s)); }
            catch (RuntimeException e) { publicActive.decrementAndGet(); closeQuietly(s); }
        }
    }

    private void handle(final Socket s) {
        final String remoteHost = s.getInetAddress().getHostAddress();
        try {
            s.setSoTimeout(TIMEOUT_MS);
            PartnerHost host = new PartnerHost(remoteHost, true);
            boolean knocked = SyncProtocol.serve(s.getInputStream(), s.getOutputStream(), host, random, SyncCrypto.PBKDF2_ITERATIONS);
            if (knocked && host.inviteKnock != null) { hostInvite(s, host.inviteKnock); return; }
            if (knocked && host.knock != null) {
                // An internet session that arrived from a local address (a VPN, or the router looping it back).
                byte[] key;
                synchronized (this) { key = loadKey(); }
                if (key == null) return;
                try {
                    if (RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, host.knock.nonce, host, random, SyncCrypto.PBKDF2_ITERATIONS) > 0) lastRoute = "internet";
                } finally { SyncCrypto.wipe(key); }
            }
        } catch (Exception e) {
            // Wrong code, wrong key or a stray connection: close without explanation.
            Log.w(TAG, "incoming connection rejected: " + e.getClass().getSimpleName());
        } finally {
            closeQuietly(s);
        }
    }

    /** What this phone does when the partner (or anyone) connects. */
    private final class PartnerHost implements SyncProtocol.Host {
        private final String remoteHost;
        private final boolean lan;  // reached from a local address with the plain protocol
        RemoteLink.Knock knock;     // set once this connection became an internet session
        RemoteLink.Knock inviteKnock; // set once this connection became a remote pairing

        PartnerHost(String remoteHost, boolean lan) { this.remoteHost = remoteHost; this.lan = lan; }

        @Override public String pairingCode() { return lan && knock == null ? activePairingCode() : null; } // never over the internet
        @Override public byte[] sharedKey() { synchronized (LanSync.this) { return loadKey(); } }
        @Override public void onPairingFailure() {
            if (!lan) return;
            if (++pairingFailures >= MAX_PAIRING_FAILURES) {
                pairingCode = null;
                emit("pairResult", "ok", false, "error", "Too many wrong codes. Start pairing again for a new code.");
            }
        }
        @Override public String onPaired(byte[] key, String clientInfoJson) throws Exception {
            if (!lan || knock != null) throw new IOException("not pairing");
            JSONObject peer = parsePeer(clientInfoJson);
            if (peer == null) throw new IOException("bad peer info");
            String info;
            synchronized (LanSync.this) {
                storePairing(key, peer, remoteHost, DEFAULT_PORT);
                pairingCode = null;
                info = myInfoJson;
                if (foreground || background) startNsd();
            }
            SyncCrypto.wipe(key);
            JSONObject d = new JSONObject();
            d.put("ok", true); d.put("initiator", false); d.put("peer", peer);
            listener.onSyncEvent("pairResult", d);
            return info;
        }
        @Override public String onSync(String payloadJson) throws Exception {
            String reply;
            synchronized (mergeLock) { reply = listener.mergeFromPartner(payloadJson); }
            SharedPreferences.Editor e = prefs().edit().putLong("lastSync", System.currentTimeMillis());
            lastActiveAt = System.currentTimeMillis();
            if (lan && knock == null) {
                // Learn the partner's current address so syncing from this side also works.
                e.putString("peerHost", remoteHost);
                lastRoute = "wifi";
            }
            e.apply();
            return reply;
        }
        @Override public byte[] onMedia(String id) { return proofFiles(ctx).read(id); }
        @Override public boolean onKnock(byte[] frame) {
            if (!lan || knock != null || !remoteOn()) return false;
            byte[] key;
            synchronized (LanSync.this) { key = loadKey(); }
            try {
                RemoteLink.Knock k = RemoteLink.verifyKnock(key, frame);
                if (k == null || RemoteLink.isOwn(k.nonce) || !replay.add(k.nonce)) return false; // not our own echo
                knock = k;
                return true;
            } finally { SyncCrypto.wipe(key); }
        }
        @Override public boolean onInviteKnock(byte[] frame) {
            if (!lan || knock != null || inviteKnock != null) return false;
            inviteKnock = checkInviteKnock(frame);
            return inviteKnock != null;
        }
        @Override public String onAddresses(String info) {
            if (!remoteOn()) return "";
            storePeerInfo(info, false);
            String mine = RemoteLink.format(myInfo());
            markInfoSent();
            return mine;
        }
    }

    // ----------------------------------------------------------------- discovery (mDNS, best effort)

    private String serviceName() {
        byte[] key = loadKey();
        if (key == null) return null;
        String n = "pup-" + SyncCrypto.fingerprint(key);
        SyncCrypto.wipe(key);
        return n;
    }

    private synchronized void startNsd() {
        if (registration != null || server == null) return;
        final String name = serviceName();
        if (name == null) return;
        try {
            nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(name);
            info.setServiceType(SERVICE_TYPE);
            info.setPort(server.getLocalPort());
            registration = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo i) { }
                @Override public void onRegistrationFailed(NsdServiceInfo i, int err) { }
                @Override public void onServiceUnregistered(NsdServiceInfo i) { }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int err) { }
            };
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);

            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { multicastLock = wm.createMulticastLock("pup-sync"); multicastLock.setReferenceCounted(false); multicastLock.acquire(); }
            discovery = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onStartDiscoveryFailed(String t, int e) { }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onServiceLost(NsdServiceInfo i) { }
                @Override public void onServiceFound(NsdServiceInfo i) {
                    if (i.getServiceName() != null && i.getServiceName().startsWith(name)) resolve(i);
                }
            };
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void resolve(NsdServiceInfo found) {
        try {
            nsd.resolveService(found, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int e) { }
                @Override public void onServiceResolved(NsdServiceInfo i) {
                    InetAddress h = i.getHost();
                    if (h == null || !isAllowedPeer(h) || localAddresses().contains(h.getHostAddress())) return; // ourselves
                    if (!(h instanceof Inet4Address)) return;
                    synchronized (LanSync.this) {
                        prefs().edit().putString("peerHost", h.getHostAddress()).putInt("peerPort", i.getPort()).apply();
                    }
                    emit("peerFound", "host", h.getHostAddress(), "port", String.valueOf(i.getPort()));
                }
            });
        } catch (Exception ignored) { }
    }

    private synchronized void stopNsd() {
        try { if (nsd != null && registration != null) nsd.unregisterService(registration); } catch (Exception ignored) { }
        try { if (nsd != null && discovery != null) nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) { }
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) { }
        registration = null; discovery = null; multicastLock = null;
    }

    // ----------------------------------------------------------------- internet sync

    public boolean remoteOn() { return prefs().getBoolean("remoteOn", false); }

    /** Turn internet sync on or off for this phone. Off stops answering and trying anything outside the local network. */
    public synchronized void setRemoteSync(boolean on) {
        prefs().edit().putBoolean("remoteOn", on).apply();
        lastSentInfo = "";
        if (on) { if (isListening()) startRemote(); }
        else stopRemote();
    }

    /** Debug builds only: skip the local network so internet sync can be tried with two phones side by side. */
    public void setRemoteTestMode(boolean on) { remoteTestMode = allowLoopback && on; lastSentInfo = ""; }

    /** This phone's public address (port forwarding or a firewall rule on the router), or "" to clear it. Returns an error or "". */
    public synchronized String setMyEndpoint(String text) {
        String v = text == null ? "" : text.trim();
        if (!v.isEmpty() && RemoteLink.parseEndpoint(v, DEFAULT_PORT) == null) return "Use an address like 203.0.113.5:47391, [2001:db8::5]:47391 or home.example.net:47391.";
        prefs().edit().putString("myEndpoint", v).apply();
        lastSentInfo = "";
        return "";
    }

    /** This phone's addresses, encrypted with the pair's key, for the couple to send each other. "" when unavailable. */
    public String connectionCode() {
        byte[] key;
        synchronized (this) { key = loadKey(); }
        if (key == null || !remoteOn()) { SyncCrypto.wipe(key); return ""; }
        try { return RemoteLink.encodeCode(key, RemoteLink.format(myInfo()), random); }
        catch (Exception e) { return ""; }
        finally { SyncCrypto.wipe(key); }
    }

    /** Use a connection code the partner sent. Returns an error message, or "" when it worked. */
    public String useConnectionCode(String text) {
        byte[] key;
        synchronized (this) { key = loadKey(); }
        if (key == null) return "Pair first.";
        String info;
        try { info = RemoteLink.decodeCode(key, text); } finally { SyncCrypto.wipe(key); }
        if (info == null) return "That isn't a connection code from your partner's phone.";
        RemoteLink.Info i = RemoteLink.parse(info, remoteTestMode);
        if (i == null) return "That code couldn't be read. Ask for a new one.";
        if (i.at < System.currentTimeMillis() - CODE_MAX_AGE_MS) return "That code is more than a week old. Ask for a new one.";
        if (i.samePlaces(myInfo())) return "That's this phone's own code. Paste the one from your partner's phone.";
        if (i.isEmpty()) return "Your partner's phone has no internet address right now. Ask them to try again on another network, or set a public address.";
        storePeerInfo(info, true);
        return "";
    }

    /** Try to reach the partner over the internet only. Reports "remoteTest" { ok, via | error }. */
    public boolean testRemote() {
        final byte[] key;
        synchronized (this) { key = loadKey(); }
        if (key == null || !remoteOn()) { SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            Route r = null;
            try {
                r = openDirect(key, TIMEOUT_MS);
                Work w = new Work();
                w.test = true;
                if (r != null) { runClient(r, key, w); return; }
                if (queueForWindow(w)) { emit("remoteTest", "waiting", "1"); return; }
                emit("remoteTest", "ok", false, "error", remoteHint());
            } catch (Exception e) {
                emit("remoteTest", "ok", false, "error", remoteHint());
            } finally {
                if (r != null) r.close();
                SyncCrypto.wipe(key);
            }
        });
        return true;
    }

    private JSONObject remoteStatus() throws JSONException {
        JSONObject r = new JSONObject();
        SharedPreferences p = prefs();
        r.put("on", remoteOn());
        r.put("test", remoteTestMode);
        r.put("endpoint", p.getString("myEndpoint", ""));
        r.put("mine", new JSONArray(myAddresses()));
        RemoteLink.Info peer = peerInfo();
        r.put("peerAddrs", new JSONArray(peer == null ? new ArrayList<String>() : peer.addrs));
        r.put("peerEndpoint", peer == null ? "" : peer.endpoint);
        r.put("peerInfoAt", peer == null ? 0 : peer.at);
        r.put("lastRoute", lastRoute);
        synchronized (remoteLock) { r.put("waiting", pending != null); }
        r.put("background", background);
        r.put("exactAlarms", canUseExactAlarms());
        r.put("addressChanged", partnerLostUs());
        return r;
    }

    RemoteLink.Info myInfo() {
        RemoteLink.Info i = new RemoteLink.Info();
        ServerSocket s = server;
        i.port = s != null && !s.isClosed() ? s.getLocalPort() : DEFAULT_PORT;
        i.addrs.addAll(myAddresses());
        i.endpoint = prefs().getString("myEndpoint", "");
        i.at = System.currentTimeMillis();
        return i;
    }

    private static String placesKey(RemoteLink.Info i) {
        RemoteLink.Info c = new RemoteLink.Info();
        c.port = i.port; c.punchPort = i.punchPort; c.addrs.addAll(i.addrs); c.endpoint = i.endpoint; c.at = 0;
        return RemoteLink.format(c);
    }

    /** This phone's internet addresses, as told to the partner. */
    private List<String> myAddresses() { return internetAddresses(remoteTestMode, addressFlags()); }

    // Kernel address flags (linux/if_addr.h), as Android reports them in LinkAddress.getFlags().
    static final int IFA_F_TEMPORARY = 0x01, IFA_F_DADFAILED = 0x08, IFA_F_DEPRECATED = 0x20, IFA_F_TENTATIVE = 0x40;

    /** Flags of every address on every network, to tell lasting IPv6 addresses from short-lived and retired ones. */
    @SuppressWarnings("deprecation")
    private Map<String, Integer> addressFlags() {
        Map<String, Integer> m = new HashMap<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return m;
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) m.put(bare(la.getAddress().getHostAddress()), la.getFlags());
            }
        } catch (RuntimeException ignored) { }
        return m;
    }

    private static String bare(String h) { int pct = h.indexOf('%'); return pct >= 0 ? h.substring(0, pct) : h; }

    /**
     * This phone's internet addresses (IPv6 first). Lasting IPv6 addresses come before the short-lived privacy ones,
     * which Android replaces about daily, and retired ones are left out, so the partner keeps a working address for
     * longer. Local ones too in test mode.
     */
    static List<String> internetAddresses(boolean includeLocal, Map<String, Integer> flags) {
        List<String> lasting = new ArrayList<>(), temporary = new ArrayList<>(), v4 = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String h = bare(a.getHostAddress());
                    if (a instanceof Inet6Address && RemoteLink.isGlobal(a)) {
                        Integer f = flags.get(h);
                        int fl = f == null ? 0 : f;
                        if ((fl & (IFA_F_DEPRECATED | IFA_F_TENTATIVE | IFA_F_DADFAILED)) != 0) continue;
                        List<String> to = (fl & IFA_F_TEMPORARY) != 0 ? temporary : lasting;
                        if (!to.contains(h)) to.add(h);
                    }
                    else if (a instanceof Inet4Address && (RemoteLink.isGlobal(a) || (includeLocal && a.isSiteLocalAddress()))) { if (!v4.contains(h)) v4.add(h); }
                }
            }
        } catch (Exception ignored) { }
        List<String> out = new ArrayList<>();
        for (String h : lasting) if (out.size() < 3) out.add(h);
        for (String h : temporary) if (out.size() < 4) out.add(h);
        for (String h : v4) if (out.size() < 6) out.add(h);
        return out;
    }

    private RemoteLink.Info peerInfo() { return RemoteLink.parse(prefs().getString("peerInfo", null), remoteTestMode); }

    private void storePeerInfo(String text, boolean force) {
        RemoteLink.Info i = RemoteLink.parse(text, remoteTestMode);
        if (i == null || i.samePlaces(myInfo())) return; // never take our own addresses for the partner's
        synchronized (this) {
            RemoteLink.Info old = peerInfo();
            if (!force && old != null && i.at < old.at) return;
            prefs().edit().putString("peerInfo", text).apply();
        }
    }

    private void markInfoSent() {
        RemoteLink.Info mine = myInfo();
        lastSentInfo = placesKey(mine);
        lastSentInfoAt = System.currentTimeMillis();
        rememberKnown(mine);
    }

    /** The addresses the partner's phone has for us (as of the last time we told it). */
    private void rememberKnown(RemoteLink.Info mine) {
        if (mine.addrs.isEmpty()) return; // offline for a moment: that tells the partner nothing new
        prefs().edit().putString("knownByPartner", android.text.TextUtils.join(",", mine.addrs)).apply();
    }

    /**
     * True when none of the addresses the partner has for this phone works any more (we moved networks) and there's no
     * public address to fall back on: their phone can't find us until a sync from this side gets through, or they get
     * a fresh connection code.
     */
    private boolean partnerLostUs() {
        if (!remoteOn() || !prefs().getString("myEndpoint", "").isEmpty()) return false;
        String known = prefs().getString("knownByPartner", "");
        if (known.isEmpty()) return false;
        List<String> now = myAddresses();
        if (now.isEmpty()) return false; // offline: nothing to tell
        for (String h : known.split(",")) if (now.contains(h)) return false;
        return true;
    }

    private boolean needInfoSend() {
        return !placesKey(myInfo()).equals(lastSentInfo) || System.currentTimeMillis() - lastSentInfoAt > ADDR_RESEND_MS;
    }

    /** The local network first (unchanged from before internet sync), then the partner's internet addresses. */
    private Route openRoute(InetAddress lanAddr, int lanPort, byte[] key, boolean remote, int readTimeoutMs) {
        if (lanAddr != null && !remoteTestMode) {
            try { return new Route(connect(lanAddr, lanPort, readTimeoutMs), false, "wifi"); }
            catch (IOException e) { /* not on the same network right now */ }
        }
        return remote ? openDirect(key, readTimeoutMs) : null;
    }

    /** Connect straight to one of the partner's internet addresses and open a session. */
    private Route openDirect(byte[] key, int readTimeoutMs) { return openDirect(key, readTimeoutMs, REMOTE_CONNECT_MS, 6); }

    private Route openDirect(byte[] key, int readTimeoutMs, int connectMs, int maxTargets) {
        List<InetSocketAddress> targets = directTargets(peerInfo());
        for (InetSocketAddress t : targets.subList(0, Math.min(maxTargets, targets.size()))) {
            Socket s = new Socket();
            try {
                s.connect(t, connectMs);
                s.setSoTimeout(readTimeoutMs);
                RemoteLink.openSession(s.getInputStream(), s.getOutputStream(), key, random);
                return new Route(s, true, t.getAddress() instanceof Inet6Address ? "ipv6" : "internet");
            } catch (Exception e) {
                closeQuietly(s);
            }
        }
        return null;
    }

    private List<InetSocketAddress> directTargets(RemoteLink.Info peer) {
        List<InetSocketAddress> out = new ArrayList<>();
        if (peer == null) return out;
        List<String> mine = myAddresses();
        if (!peer.endpoint.isEmpty() && !peer.endpoint.equals(prefs().getString("myEndpoint", ""))) {
            // The partner typed this address themselves (port forwarding, their own host name).
            String[] hp = RemoteLink.parseEndpoint(peer.endpoint, peer.port);
            if (hp != null) {
                try {
                    for (InetAddress a : InetAddress.getAllByName(hp[0])) {
                        if (out.size() < 2 && !a.isLoopbackAddress() && !a.isAnyLocalAddress() && !a.isMulticastAddress()) out.add(new InetSocketAddress(a, Integer.parseInt(hp[1])));
                    }
                } catch (IOException ignored) { }
            }
        }
        for (String h : peer.addrs) {
            InetAddress a = RemoteLink.literal(h);
            if (a != null && out.size() < 6 && !mine.contains(a.getHostAddress())) out.add(new InetSocketAddress(a, peer.port));
        }
        return out;
    }

    /** Do (what's left of) a piece of work over an open internet session. Throws if the partner stopped answering. */
    private void runClient(Route r, byte[] key, Work w) throws Exception {
        InputStream in = r.socket.getInputStream();
        OutputStream out = r.socket.getOutputStream();
        if (w.payload != null) {
            String reply = SyncProtocol.sync(in, out, key, w.payload, random);
            w.payload = null;
            syncSucceeded(r.via, reply);
        }
        if (!w.media.isEmpty()) {
            JSONArray got = new JSONArray(), missing = new JSONArray();
            boolean reached = fetchOverSession(r, key, w.media, got, missing);
            w.media.clear();
            JSONObject d = new JSONObject();
            d.put("ok", reached); d.put("got", got); d.put("missing", missing);
            listener.onSyncEvent("mediaReady", d);
        }
        try {
            String theirs = SyncProtocol.exchangeAddresses(in, out, key, RemoteLink.format(myInfo()), random);
            storePeerInfo(theirs, false);
            markInfoSent();
        } catch (Exception e) {
            if (w.test) throw e;
        }
        if (w.test) {
            w.test = false;
            lastRoute = r.via;
            emit("remoteTest", "ok", "true", "via", r.via);
        }
    }

    private boolean fetchOverSession(Route r, byte[] key, List<String> ids, JSONArray got, JSONArray missing) {
        ProofFiles files = proofFiles(ctx);
        boolean reached = false;
        for (String id : ids) {
            if (files.has(id)) { got.put(id); continue; }
            try {
                byte[] data = SyncProtocol.fetchMedia(r.socket.getInputStream(), r.socket.getOutputStream(), key, id, random);
                reached = true;
                if (data != null && ProofFiles.looksRight(id, data)) { files.write(id, data); got.put(id); }
                else missing.put(id);
            } catch (Exception e) {
                missing.put(id);
                break;
            }
        }
        return reached;
    }

    /** Together on the local network: tell each other where to find one another later. Best effort. */
    private void shareAddressesOverLan(InetAddress addr, int port, byte[] key) {
        if (!needInfoSend()) return;
        try (Socket s = connect(addr, port, MEDIA_TIMEOUT_MS)) {
            String theirs = SyncProtocol.exchangeAddresses(s.getInputStream(), s.getOutputStream(), key, RemoteLink.format(myInfo()), random);
            storePeerInfo(theirs, false);
            markInfoSent();
        } catch (Exception e) {
            Log.w(TAG, "address exchange skipped: " + e.getClass().getSimpleName());
        }
    }

    /** Keep work for the next punch window. False when a punch can't work (no IPv6 on one side, nothing known). */
    private boolean queueForWindow(Work w) {
        if (!canPunch()) return false;
        synchronized (remoteLock) {
            if (pending == null) pending = w;
            else {
                if (w.payload != null) pending.payload = w.payload; // the newest data replaces older
                for (String id : w.media) if (!pending.media.contains(id)) pending.media.add(id);
                pending.test |= w.test;
                pending.since = Math.max(pending.since, w.since);
            }
        }
        return true;
    }

    private boolean canPunch() {
        Thread t;
        synchronized (this) { t = punchThread; }
        return t != null && t.isAlive() && !punchPairs(peerInfo()).isEmpty();
    }

    /** Try again next window, or give up and say so. */
    private void retryLater(Work w) {
        if (System.currentTimeMillis() - w.since < PENDING_MS && remoteOn() && queueForWindow(w)) return;
        giveUp(w, remoteFailure());
    }

    private void giveUp(Work w, String why) {
        if (w.payload != null) emit("syncResult", "ok", false, "error", why);
        if (!w.media.isEmpty()) {
            try {
                JSONObject d = new JSONObject();
                d.put("ok", false); d.put("got", new JSONArray()); d.put("missing", new JSONArray(w.media));
                listener.onSyncEvent("mediaReady", d);
            } catch (JSONException ignored) { }
        }
        if (w.test) emit("remoteTest", "ok", false, "error", remoteHint());
    }

    private void failPending(String why) {
        Work w;
        synchronized (remoteLock) { w = pending; pending = null; }
        if (w != null) giveUp(w, why);
    }

    private synchronized void startRemote() {
        if (!remoteOn() || !isPaired() || server == null || server.isClosed()) return;
        if (punchThread == null || !punchThread.isAlive()) {
            punchThread = new Thread(this::punchLoop, "pup-sync-punch");
            punchThread.setDaemon(true);
            punchThread.start();
        }
        registerNetworkCallback();
    }

    private synchronized void stopRemote() {
        if (punchThread != null) punchThread.interrupt();
        punchThread = null;
        cancelWake();
        unregisterNetworkCallback();
        try { handlers.execute(() -> failPending("Internet sync stopped.")); } catch (RuntimeException ignored) { }
    }

    /**
     * Meeting slots on the clock (see RemoteLink.punch): every half minute while the app is in front or a sync is
     * waiting, every 2 or 6 minutes in the background. A locked phone's CPU sleeps, which would make it miss its slot,
     * so in the background an alarm wakes it just before each one (PunchWakeReceiver holds the phone awake through it).
     */
    private void punchLoop() {
        Thread me = Thread.currentThread();
        while (!me.isInterrupted()) {
            long target = nextSlot(System.currentTimeMillis());
            // Wait for the slot a second at a time: the cadence can speed up meanwhile (app opened, sync queued), and
            // after the phone slept, the clock check notices at once.
            while (true) {
                long now = System.currentTimeMillis();
                synchronized (this) {
                    if (punchThread != me) return;
                    long t = nextSlot(now);
                    if (t < target) target = t;
                    if (foreground) cancelWake(); else if (wakeScheduledFor != target) scheduleWake(target);
                    if (now >= target) break;
                    try { wait(Math.min(1000, target - now)); } catch (InterruptedException e) { return; }
                }
            }
            if (System.currentTimeMillis() - target > 3000) continue; // slept through it: wait for the next one
            if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "slot " + target + (foreground ? " (in front)" : " (background)") + " late " + (System.currentTimeMillis() - target) + " ms");
            try { runWindow(target + WINDOW_OPEN_MS); }
            catch (RuntimeException e) { Log.w(TAG, "punch window failed: " + e.getClass().getSimpleName()); }
            long after = System.currentTimeMillis();
            try { if (after < target + WINDOW_OPEN_MS) Thread.sleep(target + WINDOW_OPEN_MS - after); } catch (InterruptedException e) { return; }
        }
    }

    /** The next meeting slot: on the half minute in front or with a sync waiting, else every 2 or 6 minutes. */
    long nextSlot(long now) {
        boolean waiting;
        synchronized (remoteLock) { waiting = pending != null; }
        long every = slotEvery(foreground, waiting, now - lastActiveAt);
        long start = now - now % every;
        if (now - start > 1500) start += every;
        return start;
    }

    static long slotEvery(boolean foreground, boolean waiting, long sinceActive) {
        if (foreground) return WINDOW_MS;
        return waiting || sinceActive < RECENT_USE_MS ? BG_RECENT_MS : BG_IDLE_MS;
    }

    private boolean canUseExactAlarms() {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    private PendingIntent wakeIntent(long slot, int flags) {
        Intent i = new Intent(ACTION_PUNCH_WAKE).setClassName(ctx, "com.puptracker.app.PunchWakeReceiver").putExtra("slot", slot);
        return PendingIntent.getBroadcast(ctx, 7300, i, PendingIntent.FLAG_IMMUTABLE | flags);
    }

    /** Wake the phone just before a background slot. Exact when Android allows it, otherwise early enough to catch it. */
    private void scheduleWake(long slot) {
        wakeScheduledFor = slot;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = wakeIntent(slot, PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            if (canUseExactAlarms()) { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slot - 1500, pi); return; }
        } catch (SecurityException ignored) { /* access revoked between check and call */ }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slot - 50_000, pi);
    }

    private void cancelWake() {
        if (wakeScheduledFor == 0) return;
        wakeScheduledFor = 0;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = wakeIntent(0, PendingIntent.FLAG_NO_CREATE);
        if (am != null && pi != null) { am.cancel(pi); pi.cancel(); }
    }

    /** How long PunchWakeReceiver should keep the phone awake for this slot (0: too late, or not listening). */
    public synchronized long wakeHoldFor(long slot) {
        if (punchThread == null || !punchThread.isAlive()) return 0;
        long now = System.currentTimeMillis();
        if (now > slot + 2000) return 0;
        notifyAll(); // the punch thread checks the clock now
        return Math.min(75_000, slot + WINDOW_OPEN_MS + 3000 - now);
    }

    private void runWindow(long deadline) {
        Work work;
        synchronized (remoteLock) { work = pending; pending = null; }
        byte[] key;
        synchronized (this) { key = loadKey(); }
        Socket s = null;
        try {
            if (key == null) return;
            if (work != null) {
                // The partner may be reachable directly by now. Quick tries only: the slot is for the punch below,
                // and a firewall that silently drops the attempt would otherwise eat the whole slot.
                Route r = openDirect(key, TIMEOUT_MS, (int) WINDOW_DIRECT_MS, 2);
                if (r != null) { try { runClient(r, key, work); } finally { r.close(); } return; }
            } else if (recentlyOnWifi()) {
                return; // together on the local network: nothing to punch for
            }
            List<InetSocketAddress[]> pairs = punchPairs(peerInfo());
            if (pairs.isEmpty()) return;
            s = punchAny(pairs, deadline);
            if (s == null) return;
            s.setSoTimeout(TIMEOUT_MS);
            int role = RemoteLink.negotiate(s.getInputStream(), s.getOutputStream(), key, work != null, replay, random);
            if (role == RemoteLink.ROLE_CLIENT) {
                runClient(new Route(s, true, "punch"), key, work);
            } else if (role == RemoteLink.ROLE_HOST) {
                int n = RemoteLink.serveLoop(s.getInputStream(), s.getOutputStream(), new PartnerHost(s.getInetAddress().getHostAddress(), false), random, SyncCrypto.PBKDF2_ITERATIONS);
                if (n > 0) {
                    lastRoute = "punch";
                    // Our data went across in the reply to the partner's sync.
                    if (work != null && work.payload != null) { work.payload = null; emit("syncResult", "ok", "true", "served", "1"); }
                    if (work != null && work.test) { work.test = false; emit("remoteTest", "ok", "true", "via", "punch"); }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "punch session failed: " + e.getClass().getSimpleName());
        } finally {
            if (s != null) closeQuietly(s);
            SyncCrypto.wipe(key);
            if (work != null && !work.done()) retryLater(work);
        }
    }

    private boolean recentlyOnWifi() {
        return "wifi".equals(lastRoute) && System.currentTimeMillis() - prefs().getLong("lastSync", 0) < 2 * 60 * 1000;
    }

    /** Each of this phone's internet addresses with each of the partner's (same kind). */
    private List<InetSocketAddress[]> punchPairs(RemoteLink.Info peer) {
        List<InetSocketAddress[]> out = new ArrayList<>();
        if (peer == null) return out;
        List<String> mine = myAddresses();
        for (String m : mine) {
            InetAddress a = RemoteLink.literal(m);
            if (a == null) continue;
            for (String h : peer.addrs) {
                InetAddress b = RemoteLink.literal(h);
                if (b == null || a.getClass() != b.getClass() || mine.contains(b.getHostAddress())) continue; // never ourselves
                out.add(new InetSocketAddress[]{new InetSocketAddress(a, RemoteLink.PUNCH_PORT), new InetSocketAddress(b, peer.punchPort)});
                if (out.size() >= 8) return out;
            }
        }
        return out;
    }

    /** Punch on every address pair at once; keep the first connection that works. */
    private Socket punchAny(List<InetSocketAddress[]> pairs, long deadline) {
        final AtomicBoolean stop = new AtomicBoolean();
        final LinkedBlockingQueue<Socket> won = new LinkedBlockingQueue<>();
        final AtomicInteger running = new AtomicInteger(pairs.size());
        List<Thread> threads = new ArrayList<>();
        for (final InetSocketAddress[] p : pairs) {
            Thread t = new Thread(() -> {
                Socket s = RemoteLink.punch(p[0].getAddress(), p[0].getPort(), p[1].getAddress(), p[1].getPort(), deadline, stop);
                if (s != null) won.add(s);
                running.decrementAndGet();
            }, "pup-sync-punch-try");
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
        Socket first = null;
        try {
            while (first == null) {
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0 || (running.get() == 0 && won.isEmpty())) break;
                first = won.poll(Math.min(wait, 300), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        stop.set(true);
        for (Thread t : threads) { try { t.join(4500); } catch (InterruptedException e) { break; } }
        Socket extra;
        while ((extra = won.poll()) != null) closeQuietly(extra);
        return first;
    }

    /** At most 30 connections a minute from the internet, two at a time. */
    private boolean admitPublic() {
        synchronized (publicLock) {
            long minute = System.currentTimeMillis() / 60000;
            if (minute != publicMinute) { publicMinute = minute; publicCount = 0; }
            if (++publicCount > 30) return false;
        }
        if (publicActive.incrementAndGet() > 2) { publicActive.decrementAndGet(); return false; }
        return true;
    }

    /** A connection from the internet: say nothing until it proves it holds the pair's key. */
    private void handlePublic(final Socket s) {
        byte[] key = null;
        try {
            s.setSoTimeout(8000);
            byte[] frame = RemoteLink.readExact(s.getInputStream(), RemoteLink.KNOCK_LEN);
            if (frame[0] == SyncProtocol.TYPE_INVITE) {
                RemoteLink.Knock ik = checkInviteKnock(frame);
                if (ik != null) hostInvite(s, ik);
                return;
            }
            synchronized (this) { key = loadKey(); }
            if (key == null || !remoteOn()) return;
            RemoteLink.Knock k = RemoteLink.verifyKnock(key, frame);
            if (k == null || RemoteLink.isOwn(k.nonce) || !replay.add(k.nonce)) return;
            s.setSoTimeout(TIMEOUT_MS);
            PartnerHost host = new PartnerHost(s.getInetAddress().getHostAddress(), false);
            host.knock = k;
            if (RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, k.nonce, host, random, SyncCrypto.PBKDF2_ITERATIONS) > 0) lastRoute = "internet";
        } catch (Exception e) {
            Log.w(TAG, "internet connection rejected: " + e.getClass().getSimpleName());
        } finally {
            SyncCrypto.wipe(key);
            closeQuietly(s);
            publicActive.decrementAndGet();
        }
    }

    private String remoteFailure() {
        RemoteLink.Info peer = peerInfo();
        if (peer == null || peer.isEmpty()) return "Couldn't reach your partner on Wi-Fi, and this phone doesn't know an internet address for them yet. Sync once on the same Wi-Fi with internet sync on for both of you, or use their connection code.";
        return "Couldn't reach your partner on Wi-Fi or over the internet. Their phone needs internet sync on and the app open (or Live notifications on). Some mobile networks block direct connections.";
    }

    /** Why the internet route didn't work, as specifically as this phone can tell. */
    private String remoteHint() {
        RemoteLink.Info peer = peerInfo();
        boolean myV6 = false;
        for (String h : myAddresses()) if (h.indexOf(':') >= 0) myV6 = true;
        if (peer == null || peer.isEmpty()) return "This phone doesn't know an internet address for your partner yet. Sync once on the same Wi-Fi with internet sync on for both of you, or paste their connection code.";
        if (!peer.endpoint.isEmpty()) return "Couldn't reach " + peer.endpoint + ". Check the port forwarding on that router, and that your partner's app is open with internet sync on.";
        if (!myV6) return "This phone has no IPv6 internet address on this network, and your partner hasn't set a public address. Try another network (many mobile networks have IPv6), or set up port forwarding on one router.";
        return "Couldn't reach your partner's phone. Their app needs to be open (or Live notifications on) with internet sync on. If either of you changed networks, send a fresh connection code. Some networks block direct connections.";
    }

    private synchronized void registerNetworkCallback() {
        if (netCallback != null || Build.VERSION.SDK_INT < 24) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { networkChanged(); }
                @Override public void onLost(Network n) { networkChanged(); }
                @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { networkChanged(); }
            };
            cm.registerDefaultNetworkCallback(cb);
            netCallback = cb;
        } catch (RuntimeException e) {
            Log.w(TAG, "no network callback: " + e.getClass().getSimpleName());
        }
    }

    private synchronized void unregisterNetworkCallback() {
        if (netCallback == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback((ConnectivityManager.NetworkCallback) netCallback);
        } catch (RuntimeException ignored) { }
        netCallback = null;
    }

    /** The phone moved to another network: the page syncs soon, which also tells the partner the new addresses. */
    private void networkChanged() {
        String now = placesKey(myInfo());
        if (now.equals(lastSeenInfo)) return;
        lastSeenInfo = now;
        emit("networkChanged", "changed", "1");
    }

    // ----------------------------------------------------------------- remote pairing (see RemotePair)

    /** Start a remote pairing: returns { invite, expiresAt } to send by any messenger, or { error }. */
    public synchronized String createInvite(String infoJson, String endpoint) {
        JSONObject r = new JSONObject();
        try {
            if (isPaired()) { r.put("error", "This phone is already paired."); return r.toString(); }
            if (parsePeer(infoJson) == null) { r.put("error", "Invalid device info."); return r.toString(); }
            String ep = endpoint == null ? "" : endpoint.trim();
            if (!ep.isEmpty() && RemoteLink.parseEndpoint(ep, DEFAULT_PORT) == null) { r.put("error", "Use a public address like 203.0.113.5:47391 or home.example.net:47391, or leave it empty."); return r.toString(); }
            prefs().edit().putString("myEndpoint", ep).apply();
            joining = null;
            joinReply = null;
            myInfoJson = infoJson;
            if (!ensureServer()) { r.put("error", "Couldn't open a connection on this phone."); return r.toString(); }
            RemoteLink.Info mine = myInfo();
            if (mine.isEmpty()) {
                if (activePairingCode() == null) stopServer();
                r.put("error", "This phone has no internet address your partner could reach (no IPv6 on this network). Ask your partner to make the invite instead, try another network, or pair on the same Wi-Fi or a phone hotspot.");
                return r.toString();
            }
            invite = RemotePair.Invite.create(RemoteLink.format(mine), System.currentTimeMillis(), random);
            inviteReplyInfo = null;
            inviteAttempts = 0;
            inviteWrongKnocks = 0;
            startPairThread();
            r.put("invite", RemotePair.encodeInvite(invite));
            r.put("expiresAt", invite.expiresAt);
        } catch (JSONException ignored) { }
        return r.toString();
    }

    public synchronized void cancelInvite() {
        invite = null;
        inviteReplyInfo = null;
        joining = null;
        joinReply = null;
        if (pendingSas != null) sasAnswer.offer(false);
        stopPairThread();
        if (!isPaired() && activePairingCode() == null) stopServer();
    }

    private RemotePair.Invite activeInvite() {
        RemotePair.Invite i = invite;
        if (i == null) return null;
        if (i.expired(System.currentTimeMillis()) || inviteAttempts >= RemotePair.MAX_ATTEMPTS) { invite = null; return null; }
        return i;
    }

    /** The partner's phone couldn't reach this one directly and sent its addresses back: both now try to meet. */
    public String useInviteReply(String text) {
        RemotePair.Invite inv = activeInvite();
        if (inv == null) return "There's no invite waiting. Make a new one.";
        String info = RemotePair.decodeReply(inv, text);
        if (info == null) return "That isn't a reply to this invite. Paste the whole message your partner sent back.";
        RemoteLink.Info i = RemoteLink.parse(info, remoteTestMode);
        if (i == null || i.isEmpty()) return "That reply has no address in it. Ask your partner to try again.";
        inviteReplyInfo = info;
        startPairThread();
        emit("remotePairState", "stage", "meeting");
        return "";
    }

    /** Join a partner's invite. Returns an error message, or "" when it started (events follow). */
    public String joinInvite(String text, String infoJson) {
        final RemotePair.Invite inv = RemotePair.decodeInvite(text);
        synchronized (this) {
            if (isPaired()) return "This phone is already paired.";
            if (parsePeer(infoJson) == null) return "Invalid device info.";
            if (inv == null) return "That isn't a Pup Tracker invite. Paste the whole message your partner sent.";
            if (inv.expired(System.currentTimeMillis())) return "That invite has expired. Ask your partner for a new one.";
            if (RemoteLink.parse(inv.info, remoteTestMode) == null) return "That invite couldn't be read. Ask your partner for a new one.";
            if (invite != null && invite.sameAs(inv)) return "That's this phone's own invite. Send it to your partner instead.";
            if (joining != null && joining.sameAs(inv)) return "";
            invite = null;
            inviteReplyInfo = null;
            myInfoJson = infoJson;
            joining = inv;
            joinReply = null;
        }
        io.execute(() -> joinFirstTry(inv));
        return "";
    }

    private void joinFirstTry(RemotePair.Invite inv) {
        emit("remotePairState", "stage", "connecting");
        if (tryJoinDirect(inv) || joining != inv) return;
        RemoteLink.Info host = RemoteLink.parse(inv.info, remoteTestMode);
        if (punchPairs(host).isEmpty()) {
            joining = null;
            emit("pairResult", "ok", false, "error", "Couldn't reach your partner's phone, and this phone has no IPv6 address to meet it with. Try another network (many mobile networks have IPv6), or pair on the same Wi-Fi or a phone hotspot.");
            return;
        }
        try {
            joinReply = RemotePair.encodeReply(inv, RemoteLink.format(myInfo()));
            JSONObject d = new JSONObject();
            d.put("stage", "needReply"); d.put("reply", joinReply);
            listener.onSyncEvent("remotePairState", d);
        } catch (Exception e) {
            joining = null;
            emit("pairResult", "ok", false, "error", "Couldn't prepare a reply. Try again.");
            return;
        }
        startPairThread();
    }

    /** Connect straight to the inviting phone. True when this pairing finished (paired, or stopped for good). */
    private boolean tryJoinDirect(RemotePair.Invite inv) {
        for (InetSocketAddress t : directTargets(RemoteLink.parse(inv.info, remoteTestMode))) {
            if (joining != inv) return true;
            Socket s = new Socket();
            try {
                s.connect(t, REMOTE_CONNECT_MS);
                s.setSoTimeout(15_000);
                RemoteLink.openInvite(s.getInputStream(), s.getOutputStream(), inv.secret, random);
            } catch (Exception e) {
                closeQuietly(s);
                continue;
            }
            try { return runJoin(s, inv); } finally { closeQuietly(s); }
        }
        return false;
    }

    /** Joining phone's side of the exchange. True when finished (paired or stopped for good), false to keep trying. */
    private boolean runJoin(Socket s, RemotePair.Invite inv) {
        sasShown = false;
        sasAnswer.clear(); // a stale answer from an earlier try must not count
        try {
            s.setSoTimeout(RemotePair.CONFIRM_TIMEOUT_MS + 60_000);
            emit("remotePairState", "stage", "connected");
            RemotePair.Result res = RemotePair.join(s.getInputStream(), s.getOutputStream(), inv, myPairInfo(), sasConfirm, random);
            finishRemotePairing(res, true);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (joining) failed: " + e.getClass().getSimpleName());
            remotePairFailed(e, false);
            return joining != inv;
        }
    }

    /** An invite knock: valid for the open invite, not our own, not replayed. Too many wrong ones cancel the invite. */
    private RemoteLink.Knock checkInviteKnock(byte[] frame) {
        RemotePair.Invite inv = activeInvite();
        if (inv == null) return null;
        RemoteLink.Knock k = RemoteLink.verifyInviteKnock(inv.secret, frame);
        if (k == null) {
            if (++inviteWrongKnocks >= RemotePair.MAX_WRONG_KNOCKS) {
                invite = null;
                emit("pairResult", "ok", false, "error", "Too many wrong tries, so the invite was cancelled. Make a new one.");
            }
            return null;
        }
        if (RemoteLink.isOwn(k.nonce) || !replay.add(k.nonce)) return null;
        return k;
    }

    /** The inviting phone, on a direct connection whose knock checked out. */
    private void hostInvite(Socket s, RemoteLink.Knock k) {
        RemotePair.Invite inv = activeInvite();
        if (inv == null || !pairingBusy.compareAndSet(false, true)) return;
        try {
            SyncProtocol.writeFrame(s.getOutputStream(), RemoteLink.inviteOk(inv.secret, k.nonce));
            runHostPairing(s, inv);
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (inviting) failed: " + e.getClass().getSimpleName());
        } finally {
            pairingBusy.set(false);
        }
    }

    private void runHostPairing(Socket s, RemotePair.Invite inv) {
        inviteAttempts++;
        sasShown = false;
        sasAnswer.clear(); // a stale answer from an earlier try must not count
        try {
            s.setSoTimeout(RemotePair.CONFIRM_TIMEOUT_MS + 60_000);
            emit("remotePairState", "stage", "connected");
            RemotePair.Result res = RemotePair.host(s.getInputStream(), s.getOutputStream(), inv, myPairInfo(), sasConfirm, random);
            finishRemotePairing(res, false);
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (inviting) failed: " + e.getClass().getSimpleName());
            remotePairFailed(e, true);
        }
    }

    private String myPairInfo() throws JSONException {
        JSONObject o = new JSONObject(myInfoJson);
        o.put("net", RemoteLink.format(myInfo()));
        return o.toString();
    }

    /** Show both people the check number and wait for this person's answer. */
    private boolean askSas(String number, String peerInfo) throws Exception {
        JSONObject peer = parsePeer(peerInfo);
        if (peer == null) return false;
        sasShown = true;
        JSONObject d = new JSONObject();
        d.put("number", number); d.put("peer", peer);
        pendingSas = d;
        listener.onSyncEvent("remotePairVerify", d);
        Boolean yes = sasAnswer.poll(RemotePair.CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        pendingSas = null;
        return yes != null && yes;
    }

    /** How the pairing exchange asks this person about the number, and hears that the other phone stopped. */
    private final RemotePair.Confirm sasConfirm = new RemotePair.Confirm() {
        @Override public boolean confirm(String number, String peerInfo) throws Exception { return askSas(number, peerInfo); }
        @Override public void peerStopped() { sasAnswer.offer(false); } // closes the question here right away
    };

    /** The person's answer to "do both phones show this number?". */
    public void confirmRemotePair(boolean yes) { if (pendingSas != null) sasAnswer.offer(yes); }

    private void remotePairFailed(Exception e, boolean hosting) {
        pendingSas = null;
        if (sasShown || e instanceof RemotePair.NotConfirmed) {
            // Once the number has been shown, a "no" or no answer ends this invite for good.
            if (hosting) invite = null; else joining = null;
            boolean partner = e instanceof RemotePair.NotConfirmed && ((RemotePair.NotConfirmed) e).byPartner;
            emit("pairResult", "ok", false, "error", (partner
                    ? "Your partner's phone said the numbers didn't match, or the connection dropped. "
                    : "Pairing stopped because the number wasn't confirmed on both phones. ")
                    + "Nothing was saved. If the numbers were different, someone else may have seen the invite: make a new one and send it another way.");
        } else if (hosting && activeInvite() == null) {
            emit("pairResult", "ok", false, "error", "The connection kept breaking, so the invite was used up. Make a new one.");
        } else {
            emit("remotePairState", "stage", hosting ? "waiting" : "retrying");
        }
    }

    private void finishRemotePairing(RemotePair.Result res, boolean initiator) throws Exception {
        JSONObject peer = parsePeer(res.peerInfo);
        if (peer == null) throw new IOException("bad peer info");
        String net = new JSONObject(res.peerInfo).optString("net", "");
        synchronized (this) {
            storePairing(res.key, peer, "", DEFAULT_PORT);
            prefs().edit().putBoolean("remoteOn", true).apply(); // paired from afar: they'll need internet sync
            invite = null;
            inviteReplyInfo = null;
            joining = null;
            joinReply = null;
            pendingSas = null;
            if (foreground || background) { ensureServer(); startNsd(); startRemote(); }
        }
        SyncCrypto.wipe(res.key);
        storePeerInfo(net, true);
        rememberKnown(myInfo());
        stopPairThread();
        JSONObject d = new JSONObject();
        d.put("ok", true); d.put("initiator", initiator); d.put("peer", peer); d.put("remote", true);
        listener.onSyncEvent("pairResult", d);
    }

    private synchronized void startPairThread() {
        if (pairThread != null && pairThread.isAlive()) return;
        pairThread = new Thread(this::pairLoop, "pup-pair-punch");
        pairThread.setDaemon(true);
        pairThread.start();
    }

    private synchronized void stopPairThread() {
        if (pairThread != null && pairThread != Thread.currentThread()) pairThread.interrupt();
        pairThread = null;
    }

    /** While an invite waits for a reply, or this phone is joining one: try to meet every half minute. */
    private void pairLoop() {
        Thread me = Thread.currentThread();
        try {
            while (!me.isInterrupted()) {
                long now = System.currentTimeMillis();
                long start = now - now % WINDOW_MS;
                if (now - start > 1500) start += WINDOW_MS;
                try { if (start > now) Thread.sleep(start - now); } catch (InterruptedException e) { return; }
                synchronized (this) { if (pairThread != me) return; }
                RemotePair.Invite hosting = activeInvite(), join = joining;
                if (hosting == null && join == null) return;
                if (join != null && join.expired(System.currentTimeMillis())) {
                    joining = null;
                    emit("pairResult", "ok", false, "error", "The invite expired before the phones could reach each other. Ask your partner for a new one.");
                    return;
                }
                try { pairWindow(hosting, join, start + WINDOW_OPEN_MS); }
                catch (RuntimeException e) { Log.w(TAG, "pairing window failed: " + e.getClass().getSimpleName()); }
                long after = System.currentTimeMillis();
                try { if (after < start + WINDOW_OPEN_MS) Thread.sleep(start + WINDOW_OPEN_MS - after); } catch (InterruptedException e) { return; }
            }
        } finally {
            synchronized (this) {
                if (pairThread == me) pairThread = null;
                if (!foreground && !background && !isPaired() && activeInvite() == null && joining == null && activePairingCode() == null) stopServer();
            }
        }
    }

    private void pairWindow(RemotePair.Invite hosting, RemotePair.Invite join, long deadline) {
        RemoteLink.Info peer;
        if (join != null) {
            if (tryJoinDirect(join)) return;
            peer = RemoteLink.parse(join.info, remoteTestMode);
        } else {
            String reply = inviteReplyInfo;
            if (reply == null) return; // waiting for the partner to connect directly, or for their reply
            peer = RemoteLink.parse(reply, remoteTestMode);
        }
        RemotePair.Invite inv = join != null ? join : hosting;
        List<InetSocketAddress[]> pairs = punchPairs(peer);
        if (pairs.isEmpty()) return;
        Socket s = punchAny(pairs, deadline);
        if (s == null) return;
        try {
            s.setSoTimeout(15_000);
            int role = RemoteLink.negotiate(s.getInputStream(), s.getOutputStream(), inv.secret, join != null, replay, random);
            if (join != null && role == RemoteLink.ROLE_CLIENT) runJoin(s, join);
            else if (join == null && role == RemoteLink.ROLE_HOST && pairingBusy.compareAndSet(false, true)) {
                try { runHostPairing(s, hosting); } finally { pairingBusy.set(false); }
            }
        } catch (Exception e) {
            Log.w(TAG, "pairing punch failed: " + e.getClass().getSimpleName());
        } finally {
            closeQuietly(s);
        }
    }

    // ----------------------------------------------------------------- helpers

    private Socket connect(InetAddress addr, int port) throws IOException { return connect(addr, port, TIMEOUT_MS); }

    private Socket connect(InetAddress addr, int port, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(addr, port), 6000);
        s.setSoTimeout(readTimeoutMs);
        return s;
    }

    private static void closeQuietly(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    /** Only IPv4 literals on the local network: never a hostname, never a public address. */
    InetAddress parseAllowedHost(String host) {
        if (host == null || !IPV4.matcher(host.trim()).matches()) return null;
        try {
            InetAddress a = InetAddress.getByName(host.trim()); // literal: no DNS lookup
            return isAllowedPeer(a) ? a : null;
        } catch (IOException e) { return null; }
    }

    boolean isAllowedPeer(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress()) return allowLoopback;
        if (a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        if (a instanceof Inet6Address) return (a.getAddress()[0] & 0xfe) == 0xfc; // unique local fc00::/7
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64; // 100.64/10 (carrier-grade NAT / hotspots)
    }

    static List<String> localAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    static JSONObject parsePeer(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String id = o.optString("deviceId", "");
            if (!ID.matcher(id).matches()) return null;
            String name = o.optString("name", "Partner").replaceAll("[\\p{Cntrl}]", "").trim();
            if (name.isEmpty()) name = "Partner";
            if (name.length() > 32) name = name.substring(0, 32);
            String role = o.optString("role", "solo");
            if (!role.equals("solo") && !role.equals("organizer") && !role.equals("participant")) role = "solo";
            JSONObject clean = new JSONObject();
            clean.put("deviceId", id); clean.put("name", name); clean.put("role", role);
            return clean;
        } catch (JSONException | NullPointerException e) { return null; }
    }

    private void storePairing(byte[] key, JSONObject peer, String host, int port) {
        String wrapped = wrap(key);
        if (wrapped == null) return;
        prefs().edit()
                .putString("key", wrapped)
                .putString("peerDeviceId", peer.optString("deviceId"))
                .putString("peerName", peer.optString("name"))
                .putString("peerRole", peer.optString("role"))
                .putString("peerHost", host)
                .putInt("peerPort", port)
                .putLong("pairedAt", System.currentTimeMillis())
                .remove("lastSync")
                .apply();
    }

    private void emit(String type, String... kv) {
        try {
            JSONObject d = new JSONObject();
            for (int i = 0; i + 1 < kv.length; i += 2) d.put(kv[i], kv[i + 1]);
            if (d.has("ok")) d.put("ok", "true".equals(d.optString("ok")));
            listener.onSyncEvent(type, d);
        } catch (JSONException ignored) { }
    }

    private void emit(String type, String k1, boolean v1, String k2, String v2) {
        try {
            JSONObject d = new JSONObject();
            d.put(k1, v1); d.put(k2, v2);
            listener.onSyncEvent(type, d);
        } catch (JSONException ignored) { }
    }

    // ----------------------------------------------------------------- key storage (Android Keystore)

    private SecretKey wrappingKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEYSTORE_ALIAS)) return (SecretKey) ks.getKey(KEYSTORE_ALIAS, null);
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private String wrap(byte[] key) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, wrappingKey());
            byte[] ct = c.doFinal(key);
            return Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Exception e) { return null; }
    }

    private byte[] loadKey() {
        String s = prefs().getString("key", null);
        if (s == null || s.indexOf(':') < 0) return null;
        try {
            String[] parts = s.split(":", 2);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, wrappingKey(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            byte[] k = c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP));
            return k.length == SyncCrypto.KEY_BYTES ? k : null;
        } catch (Exception e) { return null; }
    }
}
