package com.puptracker.app.sync;

import android.content.Context;
import android.content.SharedPreferences;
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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
            }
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
        if (isPaired()) { ensureServer(); startNsd(); }
    }

    public synchronized void onBackground() {
        foreground = false;
        pairingCode = null;
        if (background && isPaired()) return; // the Live notifications service keeps listening
        stopNsd();
        stopServer();
    }

    /** Called by LiveService: listen for the partner even while the app is closed. */
    public synchronized void setBackgroundListening(boolean on) {
        background = on;
        if (on && isPaired()) { ensureServer(); startNsd(); }
        else if (!on && !foreground && activePairingCode() == null) { stopNsd(); stopServer(); }
    }

    public boolean isListening() { ServerSocket s = server; return s != null && !s.isClosed(); }

    public void shutdown() {
        onBackground();
        io.shutdownNow();
        handlers.shutdownNow();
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
        synchronized (this) {
            key = loadKey();
            SharedPreferences p = prefs();
            addr = parseAllowedHost(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
        }
        if (key == null || addr == null || payloadJson == null || payloadJson.length() > SyncProtocol.MAX_FRAME / 2) return false;
        io.execute(() -> {
            try (Socket s = connect(addr, port)) {
                String reply = SyncProtocol.sync(s.getInputStream(), s.getOutputStream(), key, payloadJson, random);
                prefs().edit().putLong("lastSync", System.currentTimeMillis()).apply();
                JSONObject d = new JSONObject();
                d.put("ok", true); d.put("payload", reply);
                listener.onSyncEvent("syncResult", d);
            } catch (Exception e) {
                Log.w(TAG, "sync failed: " + e.getClass().getSimpleName());
                emit("syncResult", "ok", false, "error", "Couldn't reach your partner. Both phones need the app open on the same Wi-Fi.");
            } finally {
                SyncCrypto.wipe(key);
            }
        });
        return true;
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
        synchronized (this) {
            key = loadKey();
            SharedPreferences p = prefs();
            addr = parseAllowedHost(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
        }
        if (key == null || addr == null) { if (key != null) SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            JSONArray got = new JSONArray(), missing = new JSONArray();
            boolean reached = false;
            try {
                for (String id : ids) {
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
            if (!isAllowedPeer(remote)) { closeQuietly(s); continue; }
            handlers.execute(() -> handle(s));
        }
    }

    private void handle(final Socket s) {
        final String remoteHost = s.getInetAddress().getHostAddress();
        try {
            s.setSoTimeout(TIMEOUT_MS);
            SyncProtocol.serve(s.getInputStream(), s.getOutputStream(), new SyncProtocol.Host() {
                @Override public String pairingCode() { return activePairingCode(); }
                @Override public byte[] sharedKey() { synchronized (LanSync.this) { return loadKey(); } }
                @Override public void onPairingFailure() {
                    if (++pairingFailures >= MAX_PAIRING_FAILURES) {
                        pairingCode = null;
                        emit("pairResult", "ok", false, "error", "Too many wrong codes. Start pairing again for a new code.");
                    }
                }
                @Override public String onPaired(byte[] key, String clientInfoJson) throws Exception {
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
                    // Learn the partner's current address so syncing from this side also works.
                    prefs().edit().putLong("lastSync", System.currentTimeMillis()).putString("peerHost", remoteHost).apply();
                    return reply;
                }
                @Override public byte[] onMedia(String id) { return proofFiles(ctx).read(id); }
            }, random, SyncCrypto.PBKDF2_ITERATIONS);
        } catch (Exception e) {
            // Wrong code, wrong key or a stray connection: close without explanation.
            Log.w(TAG, "incoming connection rejected: " + e.getClass().getSimpleName());
        } finally {
            closeQuietly(s);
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
