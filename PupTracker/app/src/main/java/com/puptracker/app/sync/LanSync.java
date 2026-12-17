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
import android.os.PowerManager;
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
        /** Merge a partner's payload into that relationship's data (runs the web app) and return our merged payload. */
        String mergeFromPartner(String peer, String payloadJson) throws Exception;
        /**
         * Location sharing (2.11): a partner's phone asks where this phone is (the sender is checked already). Return
         * the answer JSON, or null to say nothing.
         */
        default String onLocationAsk(String peer, String json) { return null; }
    }

    public static final int DEFAULT_PORT = 47391;
    private static final String TAG = "PupSync";
    private static final String PREFS = "pup_sync";
    private static final String SERVICE_TYPE = "_puptracker._tcp";
    private static final String KEYSTORE_ALIAS = "pup_sync_wrap";
    private static final String PEERS = "peers";          // paired partners' device ids, comma-separated, in pairing order
    public static final int MAX_PEERS = 8;
    private static final long PAIRING_TTL_MS = 10 * 60 * 1000;
    private static final int MAX_PAIRING_FAILURES = 5;
    private static final int TIMEOUT_MS = 30_000;
    private static final int MEDIA_TIMEOUT_MS = 8_000;
    private static final int LAN_CONNECT_MS = 6000, LAN_QUICK_MS = 1500;
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$");

    private final Context ctx;
    private final Listener listener;
    private final boolean allowLoopback;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** Location questions and answers (2.11): apart from syncs, so a slow sync never holds them up. */
    private final ExecutorService locIo = Executors.newSingleThreadExecutor();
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
    /** Pairing, before the number shows: each step is a quick exchange of keys. */
    private static final int PAIR_EXCHANGE_TIMEOUT_MS = 20_000;
    /** The connection the pairing exchange runs on right now (its read timeout grows once the number shows). */
    private volatile Pipe pairPipe;
    private static final long WINDOW_MS = 30_000;        // both phones try a firewall punch at the start of every half minute
    private static final long WINDOW_OPEN_MS = 12_000;
    private static final long PENDING_MS = 15 * 60_000;    // keep trying a waiting sync this long
    // In the background (Live notifications on), the phone wakes for a meeting slot every few minutes instead of every
    // half minute: often while the couple were recently in touch, less often later. Both cadences line up on the clock.
    private static final long WINDOW_DIRECT_MS = 1500;      // per address, when retrying directly inside a meeting slot
    public static final String ACTION_PUNCH_WAKE = "com.puptracker.app.PUNCH_WAKE";
    private static final long ADDR_RESEND_MS = 30 * 60 * 1000;
    private static final long CODE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private final RemoteLink.ReplayCache replay = new RemoteLink.ReplayCache(1024);
    /** Who this phone is at a relay, so a phone that reaches the same relay twice is never joined to itself. */
    private final byte[] relayPhone = SyncCrypto.randomBytes(random, RelayLink.PHONE_LEN);
    /** How the last try at a relay went: "ok", "alone" (the partner didn't come), "unreachable", or "" (none yet). */
    private volatile String relayState = "";
    /** What the last few pairing tries did, shown under the pairing status (2.5.5): {time, text, count}. */
    private final java.util.ArrayDeque<Object[]> pairTrace = new java.util.ArrayDeque<>();
    private final ExecutorService publicHandlers = Executors.newFixedThreadPool(2);
    private final AtomicInteger publicActive = new AtomicInteger();
    private final Object publicLock = new Object();
    private long publicMinute;
    private int publicCount;
    private final Object remoteLock = new Object();
    private final Map<String, Work> pending = new HashMap<>(); // per partner, guarded by remoteLock
    private Thread punchThread;           // guarded by this
    private Object netCallback;           // ConnectivityManager.NetworkCallback, guarded by this
    private volatile boolean remoteTestMode; // debug builds only: treat the partner as far away
    private final Map<String, String> lastRoutes = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> lastSentInfo = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> lastSentInfoAt = new java.util.concurrent.ConcurrentHashMap<>();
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
    private volatile boolean sasNearby;                 // the number on screen is for a pairing nearby
    private Thread pairThread;                          // guarded by this

    // Pairing nearby: both phones announce an invite on the local network and look for each other (mDNS).
    private volatile boolean inviteNearby;              // `invite` is announced nearby, not sent by a messenger
    private volatile Nearby nearbyJoin;                 // the phone nearby this one is joining
    private final Map<String, Nearby> nearbyFound = new java.util.LinkedHashMap<>(); // guarded by this
    private NsdManager.RegistrationListener nearbyReg;  // guarded by this
    private NsdManager.DiscoveryListener nearbyDisc;    // guarded by this
    private WifiManager.MulticastLock nearbyLock;       // guarded by this
    private final LinkedBlockingQueue<NsdServiceInfo> nearbyResolve = new LinkedBlockingQueue<>();
    private Thread nearbyResolver;                      // guarded by this

    /** A phone nearby that's ready to pair. */
    private static final class Nearby {
        final String key, name;
        final InetAddress host;
        final int port;
        final RemotePair.Invite invite;
        Nearby(String key, String name, InetAddress host, int port, RemotePair.Invite invite) { this.key = key; this.name = name; this.host = host; this.port = port; this.invite = invite; }
    }

    /** Something waiting to be sent to one partner over the internet in the next punch window. */
    private static final class Work {
        final String peer;
        Work(String peer) { this.peer = peer; }
        String payload;                               // a sync to send, or null
        final List<String> media = new ArrayList<>(); // proof files to fetch
        boolean test;                                 // the user tapped "Test connection"
        long since = System.currentTimeMillis();
        boolean done() { return payload == null && media.isEmpty() && !test; }
    }

    /** An open connection to the partner: the plain local protocol, or an internet session. */
    private static final class Route {
        final Pipe pipe;
        final boolean session;
        final String via;
        Route(Socket socket, boolean session, String via) { this(Pipe.of(socket), session, via); }
        Route(Pipe pipe, boolean session, String via) { this.pipe = pipe; this.session = session; this.via = via; }
        void close() { pipe.close(); }
    }

    /** A connection made in a meeting slot, and how ("udp", "punch" or "relay"). */
    private static final class Punched {
        final Pipe pipe;
        final String via;
        Punched(Pipe pipe, String via) { this.pipe = pipe; this.via = via; }
    }

    /** Debug builds only: "udp" or "tcp" tries just that way to meet (and skips direct connections); "both" is normal. */
    private volatile String punchMode = "auto"; // debug builds can force "udp", "tcp" or "both" (see setPunchMode)
    private static final long UDP_GRACE_MS = 1500;

    private NsdManager nsd;
    private final Map<String, NsdManager.RegistrationListener> registrations = new HashMap<>();
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicastLock;
    private Map<String, String> nsdNames = new HashMap<>(); // service name -> partner, guarded by this
    private long discoveryAt;                               // guarded by this
    /**
     * In the background, looking for the partner on the Wi-Fi only runs this long after it starts (listening began, the
     * app went to the background, or the network changed), when relay letters reach every partner anyway (2.5.9).
     * Looking needs a "multicast lock", which wakes the phone for every broadcast on the Wi-Fi (TVs, printers, smart
     * speakers): kept on all day, that was the biggest battery cost of Live notifications. This phone still announces
     * itself, and the partner's last address is still tried first.
     */
    static final long DISCOVERY_BURST_MS = 60_000;

    public LanSync(Context context, Listener listener, boolean allowLoopback) {
        this.ctx = context.getApplicationContext();
        this.listener = listener;
        this.allowLoopback = allowLoopback;
        migrateSinglePeer();
        // Debug builds: a file named test-web-relay makes relays be reached as web traffic first (emulator tests, 2.8).
        if (com.puptracker.app.BuildConfig.DEBUG) RelayTransport.forceWeb = new java.io.File(ctx.getFilesDir(), "test-web-relay").exists();
        final SharedPreferences mem = ctx.getSharedPreferences(NET_MEMORY, Context.MODE_PRIVATE);
        netMemory = new NetMemory(mem.getString("v1", ""), data -> mem.edit().putString("v1", data).apply());
        if (!RelayTransport.forceWeb) RelayTransport.memory = netMemory;
        final SharedPreferences dia = ctx.getSharedPreferences(DIARY, Context.MODE_PRIVATE);
        diary = new LineDiary(dia.getString("v1", ""), data -> dia.edit().putString("v1", data).apply());
        loadAlsoAt();
    }

    // ----------------------------------------------------------------- the relay's other addresses (2.18.0)
    /** Where else each relay said it answers (by a hash of its name): its IPv4 and IPv6 address. Guarded by itself. */
    private final Map<String, List<InetSocketAddress>> alsoAt = new HashMap<>();
    private static final String ALSO_AT = "pup_relay_also";

    private void loadAlsoAt() {
        String saved = ctx.getSharedPreferences(ALSO_AT, Context.MODE_PRIVATE).getString("v1", "");
        synchronized (alsoAt) {
            for (String line : saved.split("\n")) {
                String[] f = line.split("\t");
                if (f.length != 3) continue;
                InetAddress a = RemoteLink.literal(f[1]);
                int port;
                try { port = Integer.parseInt(f[2]); } catch (NumberFormatException e) { continue; }
                if (a == null || port < 1 || port > 65535) continue;
                List<InetSocketAddress> l = alsoAt.get(f[0]);
                if (l == null) { l = new ArrayList<>(); alsoAt.put(f[0], l); }
                if (l.size() < 2) l.add(new InetSocketAddress(a, port));
            }
        }
    }

    /** A relay said where else it answers: keep what can be used (addresses on the internet; debug builds: any). */
    private void heardAlsoAt(String relay, List<InetSocketAddress> where) {
        List<InetSocketAddress> keep = new ArrayList<>();
        for (InetSocketAddress a : where) {
            InetAddress ip = a.getAddress();
            if (ip == null || ip.isAnyLocalAddress() || ip.isMulticastAddress()) continue;
            if (RemoteLink.isGlobal(ip) || (allowLoopback && !ip.isLoopbackAddress())) keep.add(a);
        }
        String id = NetMemory.hash(relay);
        StringBuilder b = new StringBuilder();
        synchronized (alsoAt) {
            if (keep.equals(alsoAt.get(id)) || (keep.isEmpty() && !alsoAt.containsKey(id))) return;
            if (keep.isEmpty()) alsoAt.remove(id); else alsoAt.put(id, keep);
            while (alsoAt.size() > 8) alsoAt.remove(alsoAt.keySet().iterator().next());
            for (Map.Entry<String, List<InetSocketAddress>> e : alsoAt.entrySet())
                for (InetSocketAddress a : e.getValue()) b.append(e.getKey()).append('\t').append(a.getAddress().getHostAddress()).append('\t').append(a.getPort()).append('\n');
        }
        ctx.getSharedPreferences(ALSO_AT, Context.MODE_PRIVATE).edit().putString("v1", b.toString()).apply();
        Log.i(TAG, "relay also answers on " + keep.size() + " other address(es)");
    }

    /** A line's addresses: the relay as typed (or looked up), then where else it said it answers (with its key). */
    private List<InetSocketAddress> lineTargets(String relay) {
        List<InetSocketAddress> out = new ArrayList<>(relayTargets(Collections.singletonList(relay)));
        List<InetSocketAddress> more;
        synchronized (alsoAt) { more = alsoAt.get(NetMemory.hash(relay)); more = more == null ? null : new ArrayList<>(more); }
        if (more == null) return out;
        String code = relayKeyFor(relay);
        byte[] key = code == null ? null : RelayKey.key(code);
        for (InetSocketAddress a : more) {
            boolean known = false;
            for (InetSocketAddress t : out) if (!t.isUnresolved() && t.getAddress().equals(a.getAddress()) && t.getPort() == a.getPort()) known = true;
            if (known) continue;
            RelayKey.remember(a, key);
            out.add(a);
        }
        return out;
    }

    /** What the connection did each day (2.15.0, see LineDiary). */
    private final LineDiary diary;
    private static final String DIARY = "pup_diary";

    private void note(LineDiary.Kind k) { diary.add(k, System.currentTimeMillis()); }

    /**
     * The connection diary for the settings page: per day, newest first, plus how often the relay pings each line now
     * (no relay names: an address may carry its key).
     */
    public String diaryJson() {
        try {
            JSONObject o = new JSONObject();
            JSONArray days = new JSONArray();
            for (Map.Entry<String, long[]> e : diary.all()) {
                JSONObject d = new JSONObject().put("day", e.getKey());
                for (LineDiary.Kind k : LineDiary.Kind.values()) d.put(k.name().toLowerCase(java.util.Locale.US), e.getValue()[k.ordinal()]);
                days.put(d);
            }
            o.put("days", days);
            o.put("today", LineDiary.day(System.currentTimeMillis()));
            JSONArray ls = new JSONArray();
            List<RelayLine> all;
            synchronized (this) { all = new ArrayList<>(lines.values()); }
            for (RelayLine l : all) {
                JSONObject j = new JSONObject().put("ping", l.pingMinutes()).put("ceiling", l.pingCeiling()).put("ok", l.isConnected())
                        .put("family", l.family());
                // 2.18.0: what this network taught about the other kind of address, when the relay has both.
                int other = l.family() == 6 ? 4 : 6;
                boolean hasOther = false;
                try { for (InetSocketAddress a : lineTargets(l.name)) if (!a.isUnresolved() && RelayLine.familyOf(a) == other) hasOther = true; }
                catch (RuntimeException ignored) { }
                if (hasOther) {
                    int[] p = l.learned(other);
                    j.put("other", other).put("otherPing", p == null ? 0 : p[0]).put("otherCeiling", p == null ? 0 : p[1])
                            .put("otherDown", netMemory.unreachable(l.memoryKey(other), System.currentTimeMillis()));
                }
                ls.put(j);
            }
            o.put("lines", ls);
            String nk = networkKey();
            o.put("network", nk.startsWith("mobile|") ? "mobile" : nk.startsWith("wifi") ? "wifi" : nk.isEmpty() ? "" : "other");
            o.put("listening", background || foreground);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    public void clearDiary() { diary.clear(); }

    /** What each network taught the relay lines (2.15.0, see NetMemory). */
    private final NetMemory netMemory;
    private static final String NET_MEMORY = "pup_netmem";

    /** Where proof photos and recordings live (app-private storage). */
    public static ProofFiles proofFiles(Context c) { return new ProofFiles(new java.io.File(c.getFilesDir(), "proof")); }

    private SharedPreferences prefs() { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    // ----------------------------------------------------------------- partners

    /** One partner's pairing: its wrapped key, name, role, local address, last sync and internet addresses. */
    private SharedPreferences peerPrefs(String id) { return ctx.getSharedPreferences("pup_peer_" + id, Context.MODE_PRIVATE); }

    /** The paired partners' device ids, in pairing order. */
    public synchronized List<String> peers() {
        List<String> out = new ArrayList<>();
        for (String id : prefs().getString(PEERS, "").split(",")) if (ID.matcher(id).matches() && !out.contains(id)) out.add(id);
        return out;
    }

    private void setPeers(List<String> ids) { prefs().edit().putString(PEERS, android.text.TextUtils.join(",", ids)).commit(); }

    private static final String[] PEER_KEYS = {"key", "peerDeviceId", "peerName", "peerRole", "peerHost", "peerInfo", "knownByPartner"};

    /** Before 2.0 there was one partner, kept in the main prefs: move it to its own. */
    private synchronized void migrateSinglePeer() {
        SharedPreferences p = prefs();
        String id = p.getString("peerDeviceId", "");
        if (!p.contains("key") || !ID.matcher(id).matches()) return;
        SharedPreferences.Editor to = peerPrefs(id).edit();
        for (String k : PEER_KEYS) if (p.contains(k)) to.putString(k, p.getString(k, ""));
        to.putInt("peerPort", p.getInt("peerPort", DEFAULT_PORT)).putLong("pairedAt", p.getLong("pairedAt", 0)).putLong("lastSync", p.getLong("lastSync", 0));
        if (!to.commit()) return;
        SharedPreferences.Editor e = p.edit();
        for (String k : PEER_KEYS) e.remove(k);
        e.remove("peerPort").remove("pairedAt").remove("lastSync").putString(PEERS, id).commit();
    }

    // ----------------------------------------------------------------- status

    /** Paired with anyone (whose key can be read). */
    public synchronized boolean isPaired() {
        for (String id : peers()) { byte[] k = loadKey(id); if (k != null) { SyncCrypto.wipe(k); return true; } }
        return false;
    }

    private boolean isPeer(String id) { return id != null && peers().contains(id); }

    public synchronized String status() {
        JSONObject o = new JSONObject();
        try {
            // Whether pairings are stored. Not isPaired(): a moment's Keystore hiccup must not look like an unlink.
            JSONArray list = new JSONArray();
            for (String id : peers()) {
                SharedPreferences p = peerPrefs(id);
                if (!p.contains("key")) continue;
                JSONObject q = new JSONObject();
                q.put("deviceId", id);
                q.put("name", p.getString("peerName", ""));
                q.put("role", p.getString("peerRole", "solo"));
                q.put("host", p.getString("peerHost", ""));
                q.put("port", p.getInt("peerPort", DEFAULT_PORT));
                q.put("lastSync", p.getLong("lastSync", 0));
                q.put("pairedAt", p.getLong("pairedAt", 0));
                q.put("remote", peerRemoteStatus(id));
                list.put(q);
            }
            o.put("paired", list.length() > 0);
            o.put("peers", list);
            o.put("maxPeers", MAX_PEERS);
            o.put("remote", remoteStatus());
            RemotePair.Invite inv = activeInvite();
            if (inviteNearby && inv == null && nearbyJoin == null) stopNearbyLocked();
            if (inviteNearby || nearbyJoin != null) {
                JSONObject nb = new JSONObject();
                Nearby nj = nearbyJoin;
                if (nj != null) nb.put("joining", nj.name);
                if (inv != null) nb.put("expiresAt", inv.expiresAt);
                JSONArray found = new JSONArray();
                for (Nearby n : nearbyFound.values()) {
                    if (n.invite.expired(System.currentTimeMillis())) continue;
                    JSONObject f = new JSONObject();
                    f.put("key", n.key); f.put("name", n.name);
                    found.put(f);
                }
                nb.put("found", found);
                if (allowLoopback && inv != null) { nb.put("debugInvite", RemotePair.encodeNearby(inv)); nb.put("debugPort", server != null ? server.getLocalPort() : DEFAULT_PORT); }
                o.put("nearby", nb);
            } else if (inv != null) {
                JSONObject i = new JSONObject();
                i.put("invite", RemotePair.encodeInvite(inv)); i.put("expiresAt", inv.expiresAt); i.put("hasReply", inviteReplyInfo != null);
                i.put("trace", traceJson());
                o.put("remoteInvite", i);
            }
            RemotePair.Invite j = joining;
            if (j != null && nearbyJoin == null) {
                JSONObject i = new JSONObject();
                i.put("expiresAt", j.expiresAt);
                if (joinReply != null) i.put("reply", joinReply);
                RemoteLink.Info hostInfo = RemoteLink.parse(j.info, remoteTestMode);
                if (hostInfo != null && !hostInfo.relays.isEmpty()) i.put("relays", new JSONArray(hostInfo.relays));
                i.put("trace", traceJson());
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
        // A letter that came while the app couldn't take it waits at the relay: the open app takes it now (2.5.8).
        if (letterMissed) { redeliverTries.clear(); for (RelayLine l : lines.values()) redeliverLater(l, 4000); }
    }

    public synchronized void onBackground() {
        foreground = false;
        lastActiveAt = System.currentTimeMillis();
        pairingCode = null;
        if (background && isPaired()) { trimDiscoveryLater(); return; } // the Live notifications service keeps listening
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
            if (peers().size() >= MAX_PEERS) { r.put("error", "You're paired with " + MAX_PEERS + " partners, the most this app allows. Unlink one first."); return r.toString(); }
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
                SyncProtocol.PairResult res = SyncProtocol.pair(s.getInputStream(), s.getOutputStream(), code, withRelays(infoJson), random, SyncCrypto.PBKDF2_ITERATIONS);
                JSONObject peer = parsePeer(res.hostInfoJson);
                if (peer == null) throw new IOException("bad peer info");
                synchronized (LanSync.this) {
                    if (!roomFor(peer.optString("deviceId"))) throw new IOException("too many partners");
                    storePairing(res.key, peer, addr.getHostAddress(), port);
                    myInfoJson = infoJson;
                    if (foreground || background) { ensureServer(); startNsd(); }
                }
                SyncCrypto.wipe(res.key);
                adoptRelays(relaysIn(res.hostInfoJson), peer.optString("deviceId"), peer.optString("name"));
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

    public synchronized void setPeerAddress(String peer, String host, int port) {
        if (!isPeer(peer) || parseAllowedHost(host) == null || port < 1024 || port > 65535) return;
        peerPrefs(peer).edit().putString("peerHost", host).putInt("peerPort", port).apply();
    }

    /** Start a sync with the partner. Returns false if not paired or the partner's address is unknown. */
    public boolean syncNow(final String peer, final String payloadJson) {
        final byte[] key;
        final InetAddress addr;
        final int port;
        final boolean remote;
        synchronized (this) {
            if (!isPeer(peer)) return false;
            key = loadKey(peer);
            SharedPreferences p = peerPrefs(peer);
            addr = lanAddress(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
            remote = remoteOn();
        }
        if (key == null || (addr == null && !remote) || payloadJson == null || payloadJson.length() > SyncProtocol.MAX_FRAME / 2) { SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            Route r = null;
            try {
                learnMyId(peer, payloadJson);
                // The local network first, exactly as without internet sync; then a letter through the relay computer
                // (2.5), then the partner's internet addresses.
                // When a letter can reach the partner, don't wait long for a phone that isn't on this Wi-Fi: one that is
                // answers within a fraction of a second.
                int lanMs = remote && lettersAllowed() && covered(peer) ? LAN_QUICK_MS : LAN_CONNECT_MS;
                r = forcedPunch() ? null : openRoute(peer, addr, port, key, false, TIMEOUT_MS, lanMs);
                if (r == null && remote && lettersAllowed() && syncByLetter(peer, payloadJson)) return;
                if (r == null && remote && !forcedPunch()) r = openDirect(peer, key, TIMEOUT_MS);
                if (r == null) {
                    Work w = new Work(peer);
                    w.payload = payloadJson;
                    if (remote && queueForWindow(w)) { emit("syncWaiting", "peer", peer, "waiting", "1"); return; }
                    throw new IOException("partner not reachable");
                }
                if (!r.session) {
                    String reply = null;
                    if (useFresh(peer, true)) {
                        try { reply = freshSync(peer, r, key, payloadJson); }
                        catch (IOException e) {
                            if (partnerFresh(peer)) throw e;
                            // An older phone closes on a request it doesn't know: note it and sync the older way.
                            peerPrefs(peer).edit().putLong("freshOldUntil", System.currentTimeMillis() + FRESH_RETRY_MS).apply();
                            r.close();
                            r = new Route(connect(addr, port, TIMEOUT_MS, lanMs), false, "wifi");
                        }
                    }
                    if (reply == null) reply = SyncProtocol.sync(r.pipe.in(), r.pipe.out(), key, payloadJson, random);
                    syncSucceeded(peer, "wifi", reply);
                    r.close();
                    if (remote) shareAddressesOverLan(peer, addr, port, key);
                } else {
                    Work w = new Work(peer);
                    w.payload = payloadJson;
                    runClient(r, key, w);
                }
            } catch (Exception e) {
                Log.w(TAG, "sync failed: " + e.getClass().getSimpleName() + (com.puptracker.app.BuildConfig.DEBUG ? " " + e.getMessage() : ""));
                emitFail(peer, "syncResult", remote ? remoteFailure(peer) : "Couldn't reach your partner. Both phones need the app open on the same Wi-Fi.");
            } finally {
                if (r != null) r.close();
                SyncCrypto.wipe(key);
            }
        });
        return true;
    }

    private void syncSucceeded(String peer, String via, String reply) throws JSONException {
        peerPrefs(peer).edit().putLong("lastSync", System.currentTimeMillis()).apply();
        lastActiveAt = System.currentTimeMillis();
        lastRoutes.put(peer, via);
        JSONObject d = new JSONObject();
        d.put("ok", true); d.put("payload", reply); d.put("peer", peer);
        listener.onSyncEvent("syncResult", d);
    }

    /**
     * Fetch proof files from the partner, one connection each, and keep the ones that check out.
     * Reports "mediaReady" { got: [ids], missing: [ids], ok }.
     */
    public boolean fetchMedia(final String peer, final List<String> wanted) {
        final ProofFiles files = proofFiles(ctx);
        final List<String> ids = new ArrayList<>();
        for (String id : wanted) if (ProofFiles.validId(id) && !files.has(id) && !ids.contains(id) && ids.size() < 30) ids.add(id);
        if (ids.isEmpty()) return false;
        final byte[] key;
        final InetAddress addr;
        final int port;
        final boolean remote;
        synchronized (this) {
            if (!isPeer(peer)) return false;
            key = loadKey(peer);
            SharedPreferences p = peerPrefs(peer);
            addr = lanAddress(p.getString("peerHost", ""));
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
                        byte[] k = useFresh(peer, false) ? SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), key, random) : key;
                        byte[] data;
                        try { data = SyncProtocol.fetchMedia(s.getInputStream(), s.getOutputStream(), k, id, random); }
                        finally { if (k != key) SyncCrypto.wipe(k); }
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
                    Route r = forcedPunch() ? null : openDirect(peer, key, TIMEOUT_MS);
                    if (r != null) {
                        got = new JSONArray(); missing = new JSONArray();
                        byte[] k = null;
                        try { k = sessionKey(peer, r, key); reached = fetchOverSession(r, k, ids, got, missing); }
                        catch (Exception e) { Log.w(TAG, "media session failed: " + e.getClass().getSimpleName()); }
                        finally { if (k != null && k != key) SyncCrypto.wipe(k); r.close(); }
                    } else {
                        Work w = new Work(peer);
                        w.media.addAll(ids);
                        if (queueForWindow(w)) return; // reported when the window has run
                    }
                }
            } finally {
                SyncCrypto.wipe(key);
            }
            try {
                JSONObject d = new JSONObject();
                d.put("ok", reached); d.put("got", got); d.put("missing", missing); d.put("peer", peer);
                listener.onSyncEvent("mediaReady", d);
            } catch (JSONException ignored) { }
        });
        return true;
    }

    /** Forget one partner: its key, addresses and settings. With nobody left, everything pairing-related goes. */
    public synchronized void unpair(String peer) {
        List<String> ids = peers();
        if (!ids.remove(peer)) return;
        // A relay taken from this partner was theirs to lend: it goes when they do (2.12).
        Map<String, String> from = relayOrigins();
        if (from.containsValue(peer)) {
            List<String> keep = new ArrayList<>();
            for (String r : myRelays()) if (!peer.equals(from.get(r))) keep.add(r);
            from.values().removeAll(Collections.singleton(peer));
            saveRelayOrigins(from);
            prefs().edit().putString("relays", android.text.TextUtils.join("\n", keep)).apply();
            relayState = "";
        }
        peerPrefs(peer).edit().clear().commit();
        setPeers(ids);
        lastRoutes.remove(peer); lastSentInfo.remove(peer); lastSentInfoAt.remove(peer);
        Work w;
        synchronized (remoteLock) { w = pending.remove(peer); }
        if (w != null) giveUp(w, "Unlinked.");
        sentHash.remove(peer); heardHash.remove(peer);
        updateLines();
        stopNsd();
        if (!ids.isEmpty()) { if (server != null) startNsd(); return; }
        stopRemote();
        // The relay computer is this person's own, not the partner's: keep it for the next pairing, and whether they
        // let partners pass it on.
        String relays = prefs().getString("relays", "");
        boolean share = relaySharing();
        prefs().edit().clear().putString("relays", relays).putBoolean("relayShare", share).putString("relayFrom", "{}").putBoolean("relayFromSet", true).apply();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(KEYSTORE_ALIAS);
        } catch (Exception ignored) { }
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
            if ((!remoteOn() && (activeInvite() == null || inviteNearby)) || !admitPublic()) { closeQuietly(s); continue; }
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
            if (knocked && host.inviteKnock != null) { hostInvite(s, host.inviteKnock, remoteHost); return; }
            if (knocked && host.knock != null && host.peer != null) {
                // An internet session that arrived from a local address (a VPN, or the router looping it back).
                byte[] key;
                synchronized (this) { key = loadKey(host.peer); }
                if (key == null) return;
                try {
                    if (RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, host.knock.nonce, host, random, SyncCrypto.PBKDF2_ITERATIONS) > 0) lastRoutes.put(host.peer, "internet");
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

        private final List<String> ids;   // the partners when the connection came in; a request's key picks one
        volatile String peer;             // which partner this connection turned out to be

        PartnerHost(String remoteHost, boolean lan) { this.remoteHost = remoteHost; this.lan = lan; this.ids = peers(); }
        PartnerHost(String remoteHost, String peer) { this(remoteHost, false); this.peer = peer; }

        @Override public String pairingCode() { return lan && knock == null ? activePairingCode() : null; } // never over the internet
        @Override public byte[] sharedKey() { String p = peer; synchronized (LanSync.this) { return p == null ? null : loadKey(p); } }
        @Override public byte[][] sharedKeys() {
            if (peer != null) { byte[] k = sharedKey(); return k == null ? new byte[0][] : new byte[][]{k}; }
            byte[][] out = new byte[ids.size()][];
            synchronized (LanSync.this) { for (int i = 0; i < ids.size(); i++) out[i] = loadKey(ids.get(i)); }
            return out;
        }
        @Override public void usePeer(int index) { if (peer == null && index >= 0 && index < ids.size()) peer = ids.get(index); }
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
                if (!roomFor(peer.optString("deviceId"))) throw new IOException("too many partners");
                storePairing(key, peer, remoteHost, DEFAULT_PORT);
                pairingCode = null;
                info = withRelays(myInfoJson);
                if (foreground || background) startNsd();
            }
            SyncCrypto.wipe(key);
            adoptRelays(relaysIn(clientInfoJson), peer.optString("deviceId"), peer.optString("name"));
            JSONObject d = new JSONObject();
            d.put("ok", true); d.put("initiator", false); d.put("peer", peer);
            listener.onSyncEvent("pairResult", d);
            return info;
        }
        @Override public String onSync(String payloadJson) throws Exception {
            String p = peer;
            if (p == null) throw new IOException("unknown partner");
            String reply;
            synchronized (mergeLock) { reply = listener.mergeFromPartner(p, payloadJson); }
            SharedPreferences.Editor e = peerPrefs(p).edit().putLong("lastSync", System.currentTimeMillis());
            lastActiveAt = System.currentTimeMillis();
            if (lan && knock == null && !localAddresses().contains(remoteHost)) {
                // Learn the partner's current address so syncing from this side also works (never our own).
                e.putString("peerHost", remoteHost);
                lastRoutes.put(p, "wifi");
            }
            e.apply();
            return reply;
        }
        @Override public byte[] onMedia(String id) { return proofFiles(ctx).read(id); }
        @Override public String onLocation(String json) {
            String p = peer;
            return p == null ? null : listener.onLocationAsk(p, json);
        }
        @Override public void onFresh() { markFresh(peer); }
        @Override public boolean onKnock(byte[] frame) {
            if (!lan || knock != null || !remoteOn()) return false;
            String[] who = new String[1];
            RemoteLink.Knock k = knockFromAnyPartner(frame, who);
            if (k == null) return false;
            knock = k;
            peer = who[0];
            return true;
        }
        @Override public boolean onInviteKnock(byte[] frame) {
            if (!lan || knock != null || inviteKnock != null) return false;
            inviteKnock = checkInviteKnock(frame);
            return inviteKnock != null;
        }
        @Override public String onAddresses(String info) {
            String p = peer;
            if (!remoteOn() || p == null) return "";
            storePeerInfo(p, info, false);
            String mine = RemoteLink.format(myInfoFor(p));
            markInfoSent(p);
            return mine;
        }
    }

    /** A valid, fresh knock from one of the partners (not our own echo): which one goes in who[0]. */
    private RemoteLink.Knock knockFromAnyPartner(byte[] frame, String[] who) {
        for (String id : peers()) {
            byte[] key;
            synchronized (this) { key = loadKey(id); }
            if (key == null) continue;
            try {
                RemoteLink.Knock k = RemoteLink.verifyKnock(key, frame);
                if (k == null) continue;
                if (RemoteLink.isOwn(k.nonce) || !replay.add(k.nonce)) return null;
                who[0] = id;
                return k;
            } finally { SyncCrypto.wipe(key); }
        }
        return null;
    }

    /** Room for one more partner (re-pairing someone already paired is always fine). */
    private boolean roomFor(String id) {
        List<String> ids = peers();
        return ids.contains(id) || ids.size() < MAX_PEERS;
    }

    // ----------------------------------------------------------------- discovery (mDNS, best effort)

    private String serviceName(String peer) {
        byte[] key = loadKey(peer);
        if (key == null) return null;
        String n = "pup-" + SyncCrypto.fingerprint(key);
        SyncCrypto.wipe(key);
        return n;
    }

    private synchronized void startNsd() {
        if (server == null) return;
        if (!registrations.isEmpty()) { startDiscovery(); return; }
        final Map<String, String> names = new HashMap<>(); // service name -> partner
        for (String id : peers()) { String n = serviceName(id); if (n != null) names.put(n, id); }
        if (names.isEmpty()) return;
        nsdNames = names;
        try {
            nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            for (Map.Entry<String, String> en : names.entrySet()) {
                NsdServiceInfo info = new NsdServiceInfo();
                info.setServiceName(en.getKey());
                info.setServiceType(SERVICE_TYPE);
                info.setPort(server.getLocalPort());
                NsdManager.RegistrationListener reg = new NsdManager.RegistrationListener() {
                    @Override public void onServiceRegistered(NsdServiceInfo i) { }
                    @Override public void onRegistrationFailed(NsdServiceInfo i, int err) { }
                    @Override public void onServiceUnregistered(NsdServiceInfo i) { }
                    @Override public void onUnregistrationFailed(NsdServiceInfo i, int err) { }
                };
                registrations.put(en.getValue(), reg);
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg);
            }
        } catch (Exception ignored) { }
        startDiscovery();
    }

    /** Look for the partner's phone on the Wi-Fi (see DISCOVERY_BURST_MS for how long, in the background). */
    private synchronized void startDiscovery() {
        if (discovery != null || nsd == null || registrations.isEmpty()) return;
        final Map<String, String> names = nsdNames;
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { multicastLock = wm.createMulticastLock("pup-sync"); multicastLock.setReferenceCounted(false); multicastLock.acquire(); }
            discovery = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onStartDiscoveryFailed(String t, int e) { }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onServiceLost(NsdServiceInfo i) { }
                @Override public void onServiceFound(NsdServiceInfo i) {
                    String n = i.getServiceName();
                    if (n == null) return;
                    for (Map.Entry<String, String> en : names.entrySet()) if (n.startsWith(en.getKey())) { resolve(i, en.getValue()); return; }
                }
            };
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
            discoveryAt = System.currentTimeMillis();
        } catch (Exception ignored) { }
        if (!foreground) trimDiscoveryLater();
    }

    private synchronized void stopDiscovery() {
        try { if (nsd != null && discovery != null) nsd.stopServiceDiscovery(discovery); } catch (Exception ignored) { }
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) { }
        discovery = null; multicastLock = null;
    }

    /**
     * In the background, stop looking once the burst is over if relay letters reach every partner (they don't need the
     * Wi-Fi to find each other then). Without a relay, Live notifications keep looking, as before.
     */
    private synchronized void trimDiscovery() {
        if (discovery == null || foreground) return;
        if (System.currentTimeMillis() - discoveryAt < DISCOVERY_BURST_MS - 1000) return;
        if (allCovered()) stopDiscovery();
    }

    private void trimDiscoveryLater() {
        Thread t = new Thread(() -> {
            try { Thread.sleep(DISCOVERY_BURST_MS); } catch (InterruptedException e) { return; }
            trimDiscovery();
        }, "pup-sync-look");
        t.setDaemon(true);
        t.start();
    }

    /** Moved networks: look around the new one for a while (the partner may be on it). */
    private synchronized void lookAgain() {
        if (!(foreground || background) || registrations.isEmpty()) return;
        if (discovery != null) { if (!foreground) { discoveryAt = System.currentTimeMillis(); trimDiscoveryLater(); } return; }
        startDiscovery();
    }

    @SuppressWarnings("deprecation")
    private void resolve(NsdServiceInfo found, final String peer) {
        try {
            nsd.resolveService(found, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int e) { }
                @Override public void onServiceResolved(NsdServiceInfo i) {
                    InetAddress h = i.getHost();
                    if (h == null || !isAllowedPeer(h) || localAddresses().contains(h.getHostAddress())) return; // ourselves
                    if (!(h instanceof Inet4Address)) return;
                    synchronized (LanSync.this) {
                        if (!isPeer(peer)) return;
                        peerPrefs(peer).edit().putString("peerHost", h.getHostAddress()).putInt("peerPort", i.getPort()).apply();
                    }
                    emit("peerFound", "peer", peer, "host", h.getHostAddress(), "port", String.valueOf(i.getPort()));
                }
            });
        } catch (Exception ignored) { }
    }

    private synchronized void stopNsd() {
        for (NsdManager.RegistrationListener reg : registrations.values()) {
            try { if (nsd != null) nsd.unregisterService(reg); } catch (Exception ignored) { }
        }
        registrations.clear();
        stopDiscovery();
    }

    // ----------------------------------------------------------------- internet sync

    public boolean remoteOn() { return prefs().getBoolean("remoteOn", false); }

    /** Turn internet sync on or off for this phone. Off stops answering and trying anything outside the local network. */
    public synchronized void setRemoteSync(boolean on) {
        prefs().edit().putBoolean("remoteOn", on).apply();
        lastSentInfo.clear();
        if (on) { if (isListening()) startRemote(); }
        else stopRemote();
    }

    /** Debug builds only: skip the local network so internet sync can be tried with two phones side by side. */
    public void setRemoteTestMode(boolean on) { remoteTestMode = allowLoopback && on; lastSentInfo.clear(); }

    /** This phone's public address (port forwarding or a firewall rule on the router), or "" to clear it. Returns an error or "". */
    public synchronized String setMyEndpoint(String text) {
        String v = text == null ? "" : text.trim();
        if (!v.isEmpty() && RemoteLink.parseEndpoint(v, DEFAULT_PORT) == null) return "Use an address like 203.0.113.5:47391, [2001:db8::5]:47391 or home.example.net:47391.";
        prefs().edit().putString("myEndpoint", v).apply();
        lastSentInfo.clear();
        return "";
    }

    /** This phone's addresses, encrypted with the pair's key, for the couple to send each other. "" when unavailable. */
    public String connectionCode(String peer) {
        byte[] key;
        synchronized (this) { key = isPeer(peer) ? loadKey(peer) : null; }
        if (key == null || !remoteOn()) { SyncCrypto.wipe(key); return ""; }
        try { return RemoteLink.encodeCode(key, RemoteLink.format(myInfoFor(peer)), random); }
        catch (Exception e) { return ""; }
        finally { SyncCrypto.wipe(key); }
    }

    /** Use a connection code the partner sent. Returns an error message, or "" when it worked. */
    public String useConnectionCode(String text) {
        JSONObject r = new JSONObject();
        try {
            String[] who = new String[1];
            String err = applyConnectionCode(text, who);
            if (err.isEmpty()) r.put("peer", who[0]); else r.put("error", err);
        } catch (JSONException ignored) { }
        return r.toString();
    }

    private String applyConnectionCode(String text, String[] who) {
        List<String> ids = peers();
        if (ids.isEmpty()) return "Pair first.";
        String info = null;
        for (String id : ids) {
            byte[] key;
            synchronized (this) { key = loadKey(id); }
            if (key == null) continue;
            try { info = RemoteLink.decodeCode(key, text); } finally { SyncCrypto.wipe(key); }
            if (info != null) { who[0] = id; break; }
        }
        if (info == null) return "That isn't a connection code from one of your partners' phones.";
        RemoteLink.Info i = RemoteLink.parse(info, remoteTestMode);
        if (i == null) return "That code couldn't be read. Ask for a new one.";
        if (i.at < System.currentTimeMillis() - CODE_MAX_AGE_MS) return "That code is more than a week old. Ask for a new one.";
        if (ownPlaces(i)) return "That's this phone's own code. Paste the one from your partner's phone.";
        if (i.isEmpty()) return "Your partner's phone has no internet address right now. Ask them to try again on another network, or set a public address.";
        storePeerInfo(who[0], info, true);
        return "";
    }

    /** Try to reach the partner over the internet only. Reports "remoteTest" { ok, via | error }. */
    public boolean testRemote(final String peer) {
        final byte[] key;
        synchronized (this) { key = isPeer(peer) ? loadKey(peer) : null; }
        if (key == null || !remoteOn()) { SyncCrypto.wipe(key); return false; }
        io.execute(() -> {
            Route r = null;
            try {
                Boolean viaLine = lettersAllowed() ? testByLetter(peer) : null;
                if (viaLine != null && viaLine) { lastRoutes.put(peer, "relay"); emit("remoteTest", "peer", peer, "ok", "true", "via", "line"); return; }
                r = forcedPunch() ? null : openDirect(peer, key, TIMEOUT_MS);
                Work w = new Work(peer);
                w.test = true;
                if (r != null) { runClient(r, key, w); return; }
                if (queueForWindow(w)) { emit("remoteTest", "peer", peer, "waiting", "1"); return; }
                emitFail(peer, "remoteTest", remoteHint(peer));
            } catch (Exception e) {
                emitFail(peer, "remoteTest", remoteHint(peer));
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
        r.put("relays", new JSONArray(myRelays()));
        JSONObject keys = new JSONObject(); // which of them this phone has a key for (2.7)
        for (String rl : myRelays()) { String k = relayKeyFor(rl); if (k != null) keys.put(rl, RelayKey.format(k)); }
        r.put("relayKeys", keys);
        r.put("relayFrom", new JSONObject(relayOrigins())); // relay → the partner it was taken from (2.12)
        r.put("relayShare", relaySharing());
        r.put("relayState", relayState);
        r.put("lines", lineStatus());
        r.put("mine", new JSONArray(myAddresses()));
        r.put("background", background);
        r.put("exactAlarms", canUseExactAlarms());
        return r;
    }

    /** One partner's side of internet sync: where we think they are, and how the last sync went. */
    private JSONObject peerRemoteStatus(String id) throws JSONException {
        JSONObject r = new JSONObject();
        RemoteLink.Info peer = peerInfo(id);
        r.put("peerAddrs", new JSONArray(peer == null ? new ArrayList<String>() : peer.addrs));
        r.put("peerEndpoint", peer == null ? "" : peer.endpoint);
        r.put("peerRelays", new JSONArray(peer == null ? new ArrayList<String>() : peer.relays));
        List<String> via = lineRelays.get(id); // the relays letters go through, the pair's meeting relay first (2.12)
        r.put("via", new JSONArray(via == null ? new ArrayList<String>() : via));
        r.put("peerInfoAt", peer == null ? 0 : peer.at);
        String route = lastRoutes.get(id);
        r.put("lastRoute", route == null ? "" : route);
        synchronized (remoteLock) { r.put("waiting", pending.containsKey(id)); }
        r.put("addressChanged", partnerLostUs(id));
        // Letters through the relay (2.5): "online" (their phone is connected now), "mailbox" (letters wait for it),
        // "" (not set up for this partner yet).
        r.put("line", partnerOnLine(id) ? "online" : covered(id) ? "mailbox" : "");
        r.put("lineReady", !myIdFor(id).isEmpty());
        return r;
    }

    /**
     * This phone's places as told to one partner (null: someone being paired with), with only the relays that partner
     * may know of (2.12, see myRelaysFor).
     */
    RemoteLink.Info myInfoFor(String peer) { return withRelaysFor(myPlaces(), peer); }

    /** This phone's addresses and ports, without relays. */
    private RemoteLink.Info myPlaces() {
        RemoteLink.Info i = new RemoteLink.Info();
        ServerSocket s = server;
        i.port = s != null && !s.isClosed() ? s.getLocalPort() : DEFAULT_PORT;
        i.addrs.addAll(myAddresses());
        i.udpPort = UdpLink.PORT;
        i.endpoint = prefs().getString("myEndpoint", "");
        i.at = System.currentTimeMillis();
        return i;
    }

    private RemoteLink.Info withRelaysFor(RemoteLink.Info base, String peer) {
        RemoteLink.Info i = new RemoteLink.Info();
        i.port = base.port; i.punchPort = base.punchPort; i.udpPort = base.udpPort; i.addrs.addAll(base.addrs);
        i.endpoint = base.endpoint; i.at = base.at; i.fresh = base.fresh;
        i.relays.addAll(myRelaysFor(peer));
        Map<String, String> from = relayOrigins();
        boolean share = relaySharing();
        for (String r : i.relays) {
            String k = relayKeyFor(r);
            if (k != null) i.relayKeys.put(r, k); // partners learn them (2.7)
            if (share && !from.containsKey(r)) i.shareable.add(r); // only ever this person's own relays (2.12)
        }
        return i;
    }

    /** Whether these are this phone's own places, as told to anyone (never take them for a partner's). */
    private boolean ownPlaces(RemoteLink.Info i) {
        if (i == null) return false;
        // Without an address there's nothing of this phone's to mistake: two phones without IPv6 on the same relay tell
        // each other the same ports and relay, and each must still take the other's news (relay keys, sharing).
        if (i.addrs.isEmpty() && i.endpoint.isEmpty()) return false;
        RemoteLink.Info base = myPlaces();
        if (i.samePlaces(withRelaysFor(base, null))) return true;
        for (String id : peers()) if (i.samePlaces(withRelaysFor(base, id))) return true;
        return false;
    }

    private static String placesKey(RemoteLink.Info i) {
        RemoteLink.Info c = new RemoteLink.Info();
        c.port = i.port; c.punchPort = i.punchPort; c.udpPort = i.udpPort; c.addrs.addAll(i.addrs); c.relays.addAll(i.relays); c.relayKeys.putAll(i.relayKeys); c.shareable.addAll(i.shareable); c.endpoint = i.endpoint; c.at = 0;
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

    private RemoteLink.Info peerInfo(String peer) { return RemoteLink.parse(peerPrefs(peer).getString("peerInfo", null), remoteTestMode); }

    private void storePeerInfo(String peer, String text, boolean force) {
        RemoteLink.Info i = RemoteLink.parse(text, remoteTestMode);
        if (i == null || ownPlaces(i)) return; // never take our own addresses for the partner's
        if (isPeer(peer)) adoptRelays(i.relays, peer, peerPrefs(peer).getString("peerName", ""));
        synchronized (this) {
            if (!isPeer(peer)) return;
            RemoteLink.Info old = peerInfo(peer);
            if (!force && old != null && i.at < old.at) return;
            peerPrefs(peer).edit().putString("peerInfo", text).apply();
            if (old == null || !old.relays.equals(i.relays)) updateLines(); // letters go through the partner's relay too
            // What this phone may tell its other partners depends on what this one allows (2.12).
            if (old != null && !old.shareable.equals(i.shareable) && relayOrigins().containsValue(peer)) { lastSentInfo.clear(); updateLines(); }
        }
    }

    private void markInfoSent(String peer) {
        RemoteLink.Info mine = myInfoFor(peer);
        lastSentInfo.put(peer, placesKey(mine));
        lastSentInfoAt.put(peer, System.currentTimeMillis());
        rememberKnown(peer, mine);
    }

    /** The addresses the partner's phone has for us (as of the last time we told it). */
    private void rememberKnown(String peer, RemoteLink.Info mine) {
        if (mine.addrs.isEmpty() || !isPeer(peer)) return; // offline for a moment: that tells the partner nothing new
        peerPrefs(peer).edit().putString("knownByPartner", android.text.TextUtils.join(",", mine.addrs)).apply();
    }

    /**
     * True when none of the addresses the partner has for this phone works any more (we moved networks) and there's no
     * public address to fall back on: their phone can't find us until a sync from this side gets through, or they get
     * a fresh connection code.
     */
    private boolean partnerLostUs(String peer) {
        if (!remoteOn() || !prefs().getString("myEndpoint", "").isEmpty()) return false;
        String known = peerPrefs(peer).getString("knownByPartner", "");
        if (known.isEmpty()) return false;
        List<String> now = myAddresses();
        if (now.isEmpty()) return false; // offline: nothing to tell
        for (String h : known.split(",")) if (now.contains(h)) return false;
        return true;
    }

    private boolean needInfoSend(String peer) {
        Long at = lastSentInfoAt.get(peer);
        return !placesKey(myInfoFor(peer)).equals(lastSentInfo.get(peer)) || at == null || System.currentTimeMillis() - at > ADDR_RESEND_MS;
    }

    /** The local network first (unchanged from before internet sync), then the partner's internet addresses. */
    private Route openRoute(String peer, InetAddress lanAddr, int lanPort, byte[] key, boolean remote, int readTimeoutMs, int lanConnectMs) {
        if (lanAddr != null && !remoteTestMode) {
            try { return new Route(connect(lanAddr, lanPort, readTimeoutMs, lanConnectMs), false, "wifi"); }
            catch (IOException e) { /* not on the same network right now */ }
        }
        return remote ? openDirect(peer, key, readTimeoutMs) : null;
    }

    /** Connect straight to one of the partner's internet addresses and open a session. */
    private Route openDirect(String peer, byte[] key, int readTimeoutMs) { return openDirect(peer, key, readTimeoutMs, REMOTE_CONNECT_MS, 6); }

    private Route openDirect(String peer, byte[] key, int readTimeoutMs, int connectMs, int maxTargets) {
        List<InetSocketAddress> targets = directTargets(peerInfo(peer));
        targets = targets.subList(0, Math.min(maxTargets, targets.size()));
        // All addresses at once (2.5.8): one after another took up to 5 s each where a network drops the attempts, so a
        // sync could hang for half a minute before trying another way.
        Socket s = RemoteLink.connectFirst(targets, connectMs, c -> {
            try {
                c.setSoTimeout(readTimeoutMs);
                RemoteLink.openSession(c.getInputStream(), c.getOutputStream(), key, random);
                return true;
            } catch (Exception e) { return false; }
        });
        return s == null ? null : new Route(s, true, s.getInetAddress() instanceof Inet6Address ? "ipv6" : "internet");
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
    private void runClient(Route r, byte[] pairKey, Work w) throws Exception {
        byte[] key = sessionKey(w.peer, r, pairKey);
        try { runClientWith(r, key, w); } finally { if (key != pairKey) SyncCrypto.wipe(key); }
    }

    // ----------------------------------------------------------------- fresh session keys (2.8)

    /** How long before an older partner phone is offered a fresh key again over the local network. */
    private static final long FRESH_RETRY_MS = 24 * 3600_000L;

    /** True once the partner's phone is known to open fresh session keys (it said so, or it opened one with us). */
    private boolean partnerFresh(String peer) {
        SharedPreferences p = peerPrefs(peer);
        if (p.getBoolean("fresh", false)) return true;
        RemoteLink.Info i = peerInfo(peer);
        if (i != null && i.fresh) { p.edit().putBoolean("fresh", true).apply(); return true; }
        return false;
    }

    /**
     * Whether to open a fresh session key with this partner (SyncProtocol, Noise NNpsk0-style). Always once their phone
     * is known to have 2.8; over the local network ({@code mayTry}) also as a trial now and then, because an older
     * phone just closes and the sync is redone the older way at once. Never a trial over the internet or a relay.
     */
    private boolean useFresh(String peer, boolean mayTry) {
        if (partnerFresh(peer)) return true;
        return mayTry && peerPrefs(peer).getLong("freshOldUntil", 0) < System.currentTimeMillis();
    }

    private void markFresh(String peer) {
        if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "fresh session key with a partner");
        if (peer != null && isPeer(peer) && !peerPrefs(peer).getBoolean("fresh", false)) peerPrefs(peer).edit().putBoolean("fresh", true).apply();
    }

    /** The key for the rest of an open session: a fresh one when the partner's phone has 2.8, else the pairing key. */
    private byte[] sessionKey(String peer, Route r, byte[] pairKey) throws IOException, java.security.GeneralSecurityException {
        if (!useFresh(peer, false)) return pairKey;
        if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "opening a fresh session key (" + r.via + ")");
        return SyncProtocol.freshKey(r.pipe.in(), r.pipe.out(), pairKey, random);
    }

    private String freshSync(String peer, Route r, byte[] pairKey, String payloadJson) throws IOException, java.security.GeneralSecurityException {
        byte[] k = SyncProtocol.freshKey(r.pipe.in(), r.pipe.out(), pairKey, random);
        try {
            markFresh(peer);
            return SyncProtocol.sync(r.pipe.in(), r.pipe.out(), k, payloadJson, random);
        } finally { SyncCrypto.wipe(k); }
    }

    private void runClientWith(Route r, byte[] key, Work w) throws Exception {
        InputStream in = r.pipe.in();
        OutputStream out = r.pipe.out();
        if (w.payload != null) {
            String reply = SyncProtocol.sync(in, out, key, w.payload, random);
            w.payload = null;
            syncSucceeded(w.peer, r.via, reply);
        }
        if (!w.media.isEmpty()) {
            JSONArray got = new JSONArray(), missing = new JSONArray();
            boolean reached = fetchOverSession(r, key, w.media, got, missing);
            w.media.clear();
            JSONObject d = new JSONObject();
            d.put("ok", reached); d.put("got", got); d.put("missing", missing); d.put("peer", w.peer);
            listener.onSyncEvent("mediaReady", d);
        }
        try {
            String theirs = SyncProtocol.exchangeAddresses(in, out, key, RemoteLink.format(myInfoFor(w.peer)), random);
            storePeerInfo(w.peer, theirs, false);
            markInfoSent(w.peer);
        } catch (Exception e) {
            if (w.test) throw e;
        }
        if (w.test) {
            w.test = false;
            lastRoutes.put(w.peer, r.via);
            emit("remoteTest", "peer", w.peer, "ok", "true", "via", r.via);
        }
    }

    private boolean fetchOverSession(Route r, byte[] key, List<String> ids, JSONArray got, JSONArray missing) {
        ProofFiles files = proofFiles(ctx);
        boolean reached = false;
        for (String id : ids) {
            if (files.has(id)) { got.put(id); continue; }
            try {
                byte[] data = SyncProtocol.fetchMedia(r.pipe.in(), r.pipe.out(), key, id, random);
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
    private void shareAddressesOverLan(String peer, InetAddress addr, int port, byte[] key) {
        if (!needInfoSend(peer)) return;
        try (Socket s = connect(addr, port, MEDIA_TIMEOUT_MS)) {
            byte[] k = useFresh(peer, false) ? SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), key, random) : key;
            String theirs;
            try { theirs = SyncProtocol.exchangeAddresses(s.getInputStream(), s.getOutputStream(), k, RemoteLink.format(myInfoFor(peer)), random); }
            finally { if (k != key) SyncCrypto.wipe(k); }
            storePeerInfo(peer, theirs, false);
            markInfoSent(peer);
        } catch (Exception e) {
            Log.w(TAG, "address exchange skipped: " + e.getClass().getSimpleName());
        }
    }

    /** Keep work for the next punch window. False when a punch can't work (no IPv6 on one side, nothing known). */
    private boolean queueForWindow(Work w) {
        if (!canPunch(w.peer)) return false;
        synchronized (remoteLock) {
            Work p = pending.get(w.peer);
            if (p == null) pending.put(w.peer, w);
            else {
                if (w.payload != null) p.payload = w.payload; // the newest data replaces older
                for (String id : w.media) if (!p.media.contains(id)) p.media.add(id);
                p.test |= w.test;
                p.since = Math.max(p.since, w.since);
            }
        }
        // The partner's phone is on the relay line: ask it to meet now instead of at the next slot.
        if (partnerOnLine(w.peer)) {
            try { letterWork.execute(() -> ring(w.peer)); } catch (RuntimeException ignored) { }
        }
        return true;
    }

    private boolean canPunch(String peer) {
        Thread t;
        synchronized (this) { t = punchThread; }
        RemoteLink.Info i = peerInfo(peer);
        return t != null && t.isAlive() && (!punchPairs(i).isEmpty() || !relaysFor(peer, i).isEmpty() || covered(peer));
    }

    /** Try again next window, or give up and say so. */
    private void retryLater(Work w) {
        if (System.currentTimeMillis() - w.since < PENDING_MS && remoteOn() && isPeer(w.peer) && queueForWindow(w)) return;
        giveUp(w, remoteFailure(w.peer));
    }

    private void giveUp(Work w, String why) {
        if (w.payload != null) emitFail(w.peer, "syncResult", why);
        if (!w.media.isEmpty()) {
            try {
                JSONObject d = new JSONObject();
                d.put("ok", false); d.put("got", new JSONArray()); d.put("missing", new JSONArray(w.media)); d.put("peer", w.peer);
                listener.onSyncEvent("mediaReady", d);
            } catch (JSONException ignored) { }
        }
        if (w.test) emitFail(w.peer, "remoteTest", remoteHint(w.peer));
    }

    private void failPending(String why) {
        List<Work> ws;
        synchronized (remoteLock) { ws = new ArrayList<>(pending.values()); pending.clear(); }
        for (Work w : ws) giveUp(w, why);
    }

    private synchronized void startRemote() {
        if (!remoteOn() || !isPaired() || server == null || server.isClosed()) return;
        if (punchThread == null || !punchThread.isAlive()) {
            punchThread = new Thread(this::punchLoop, "pup-sync-punch");
            punchThread.setDaemon(true);
            punchThread.start();
        }
        registerNetworkCallback();
        updateLines();
    }

    private synchronized void stopRemote() {
        if (punchThread != null) punchThread.interrupt();
        punchThread = null;
        cancelWake();
        unregisterNetworkCallback();
        closeLines();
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
            boolean watch;
            // Wait for the slot a second at a time: the cadence can speed up meanwhile (app opened, sync queued), and
            // after the phone slept, the clock check notices at once. A line watchdog's time may also move later (a
            // ping came).
            while (true) {
                long now = System.currentTimeMillis();
                synchronized (this) {
                    if (punchThread != me) return;
                    long t = nextSlot(now);
                    watch = watchdogSlot;
                    if (t < target || watch) target = t;
                    if (foreground) cancelWake(); else if (wakeScheduledFor != target) scheduleWake(target);
                    if (now >= target) break;
                    try { wait(Math.min(1000, target - now)); } catch (InterruptedException e) { return; }
                }
            }
            // Slept through a meeting: wait for the next one. (A late line check is still worth doing.)
            if (!watch && System.currentTimeMillis() - target > 3000) continue;
            if (watch) lastLineCheck = System.currentTimeMillis();
            if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, (watch ? "line check " : "slot ") + target + (foreground ? " (in front)" : " (background)") + " late " + (System.currentTimeMillis() - target) + " ms");
            try { runWindow(target + WINDOW_OPEN_MS); }
            catch (RuntimeException e) { Log.w(TAG, "punch window failed: " + e.getClass().getSimpleName()); }
            long after = System.currentTimeMillis();
            try { if (after < target + WINDOW_OPEN_MS) Thread.sleep(target + WINDOW_OPEN_MS - after); } catch (InterruptedException e) { return; }
        }
    }

    /**
     * The next meeting slot: on the half minute in front, else every 2 or 6 minutes, or 30 or 60 when the partners that
     * letters don't reach haven't been met for hours (2.15.0, SlotPlan).
     *
     * <p>When letters reach every partner and nothing waits, in the background, there's nothing to meet for: the slot
     * only looks after the relay lines. Since 2.5.15 it's a watchdog rather than a clock: it comes just after the
     * relay's next ping should have arrived (each ping that does arrive moves it later, see lineHeard), so a healthy line
     * never wakes the phone by itself, and one that died in silence is found about a minute and a half after its missed
     * ping instead of up to a quarter of an hour later. A line that is down still gets a slot every 15 minutes.
     */
    long nextSlot(long now) {
        boolean waiting;
        long waitingFor = -1; // since the newest change waiting to go (the shortest, over every partner)
        synchronized (remoteLock) {
            waiting = !pending.isEmpty();
            for (Work w : pending.values()) waitingFor = waitingFor < 0 ? Math.max(0, now - w.since) : Math.min(waitingFor, Math.max(0, now - w.since));
        }
        watchdogSlot = false;
        if (!waiting && allCovered()) {
            long due = lineDeadline();
            if (due > 0) { watchdogSlot = true; return Math.max(due, lastLineCheck + LINE_RECHECK_MS); }
            return SlotPlan.next(now, LINE_CHECK_MS); // letters reach everyone: slots only look after the lines
        }
        // Slower for partners not met in hours (2.15.0, see SlotPlan): slots stay on the clock, so they still meet.
        return SlotPlan.next(now, SlotPlan.every(foreground, waitingFor, now - lastActiveAt, foreground ? 0 : sinceMetApart(now)));
    }

    /** How long since the partners that relay letters don't reach were last synced with (the shortest), from now. */
    private long sinceMetApart(long now) {
        long best = Long.MAX_VALUE;
        for (String id : peers()) {
            if (covered(id)) continue;
            SharedPreferences p = peerPrefs(id);
            best = Math.min(best, now - Math.max(p.getLong("lastSync", 0), p.getLong("pairedAt", 0)));
        }
        return best == Long.MAX_VALUE ? 0 : Math.max(0, best);
    }

    private static final long PING_GRACE_MS = 90_000;   // a ping may come this much after its time before the line is checked
    private static final long LINE_RECHECK_MS = 30_000; // a line being checked isn't checked again sooner than this
    /** Whether the slot nextSlot gave last is a watchdog (not a meeting on the clock). Guarded by this. */
    private boolean watchdogSlot;
    private volatile long lastLineCheck;

    /** When the first connected line should have heard the relay again (0: a line is down, or there's none). */
    private synchronized long lineDeadline() {
        long due = Long.MAX_VALUE;
        for (RelayLine l : lines.values()) {
            if (!l.isConnected()) return 0;
            due = Math.min(due, l.lastHeard() + l.pingMinutes() * 60_000L + PING_GRACE_MS);
        }
        return due == Long.MAX_VALUE ? 0 : due;
    }

    /** A relay ping came: move the watchdog's alarm later (the phone is awake for the ping anyway, briefly). */
    private void lineHeard() {
        synchronized (this) {
            if (foreground || punchThread == null || !punchThread.isAlive()) return;
            long t = nextSlot(System.currentTimeMillis());
            if (watchdogSlot && t != wakeScheduledFor) scheduleWake(t);
            notifyAll(); // the punch thread takes the new time
        }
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
        note(LineDiary.Kind.WAKES); // the phone was woken for this (2.15.0)
        long now = System.currentTimeMillis();
        // A meeting that's late is missed; a line check that's late is still worth doing (2.5.15): long enough for a
        // line's check to hear back from the relay (RelayLine.kickWaitMs) or give up on it.
        boolean watch = watchdogSlot && slot == wakeScheduledFor;
        if (watch && now > slot + 2000) { notifyAll(); return 18_000; }
        if (now > slot + 2000) return 0;
        notifyAll(); // the punch thread checks the clock now
        // Letters reach everyone and nothing waits: the slot only looks after the lines. Stay awake a few seconds
        // instead of the whole meeting, unless a line needs a check (which waits up to 15 s for the relay) (2.5.9).
        boolean waiting;
        synchronized (remoteLock) { waiting = !pending.isEmpty(); }
        if (!waiting && allCovered() && !linesNeedKick(now)) return Math.max(1000, slot + 4000 - now);
        if (watch) return Math.max(18_000, slot + 18_000 - now);
        return Math.min(75_000, slot + WINDOW_OPEN_MS + 3000 - now);
    }

    /** Whether kickLines(false) would check a line now (down, or quiet for longer than its pings allow). */
    private synchronized boolean linesNeedKick(long now) {
        for (RelayLine l : lines.values()) {
            if (!l.isConnected() || now - l.lastHeard() > l.pingMinutes() * 60_000L + 60_000) return true;
        }
        return false;
    }

    /** Every partner gets the slot at once (each phone punches from the same port to different partners). */
    private void runWindow(long deadline) {
        kickLines(false);
        trimDiscovery();
        List<String> ids = peers();
        if (ids.size() == 1) { runWindow(ids.get(0), deadline, false); return; }
        List<Thread> ts = new ArrayList<>();
        for (final String id : ids) {
            Thread t = new Thread(() -> {
                try { runWindow(id, deadline, false); }
                catch (RuntimeException e) { Log.w(TAG, "punch window failed: " + e.getClass().getSimpleName()); }
            }, "pup-sync-window");
            t.setDaemon(true);
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) {
            try { t.join(Math.max(1, deadline - System.currentTimeMillis()) + 60_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** One meeting with one partner: in a slot on the clock, or `summoned` by a letter (both phones at once). */
    private void runWindow(String peer, long deadline, boolean summoned) {
        if (!meeting.add(peer)) return; // already meeting this partner
        try { runWindowOnce(peer, deadline, summoned); }
        finally { meeting.remove(peer); }
    }

    private void runWindowOnce(String peer, long deadline, boolean summoned) {
        Work work;
        synchronized (remoteLock) { work = pending.remove(peer); }
        if (!summoned && covered(peer)) {
            // Letters reach this partner: a slot isn't needed. Waiting work starts a meeting as soon as their phone is
            // on the line (now, or when it comes); until then it stays queued.
            if (work != null && work.payload != null && lettersAllowed() && syncByLetter(peer, work.payload)) work.payload = null;
            if (work != null && !work.done()) {
                if (System.currentTimeMillis() - work.since < PENDING_MS && remoteOn()) queueForWindow(work);
                else giveUp(work, remoteFailure(peer));
            }
            return;
        }
        byte[] key;
        synchronized (this) { key = loadKey(peer); }
        Pipe s = null;
        note(LineDiary.Kind.SLOTS);
        try {
            if (key == null) return;
            if (work != null && !forcedPunch()) {
                // The partner may be reachable directly by now. Quick tries only: the slot is for the punch below,
                // and a firewall that silently drops the attempt would otherwise eat the whole slot.
                Route r = openDirect(peer, key, TIMEOUT_MS, (int) WINDOW_DIRECT_MS, 2);
                if (r != null) { try { runClient(r, key, work); } finally { r.close(); } return; }
            } else if (work == null && !forcedPunch() && recentlyOnWifi(peer)) {
                return; // together on the local network: nothing to punch for
            }
            Punched met = punchBoth(peer, peerInfo(peer), key, deadline);
            if (met == null) return;
            s = met.pipe;
            s.setReadTimeout(TIMEOUT_MS);
            int role = RemoteLink.negotiate(s.in(), s.out(), key, work != null, replay, random);
            if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "slot role " + role + " over " + met.via);
            if (role == RemoteLink.ROLE_CLIENT) {
                runClient(new Route(s, true, met.via), key, work != null ? work : new Work(peer));
            } else if (role == RemoteLink.ROLE_HOST) {
                int n = RemoteLink.serveLoop(s.in(), s.out(), new PartnerHost(s.remoteHost(), peer), random, SyncCrypto.PBKDF2_ITERATIONS);
                if (n > 0) {
                    lastRoutes.put(peer, met.via);
                    // Our data went across in the reply to the partner's sync.
                    if (work != null && work.payload != null) { work.payload = null; emit("syncResult", "peer", peer, "ok", "true", "served", "1"); }
                    if (work != null && work.test) { work.test = false; emit("remoteTest", "peer", peer, "ok", "true", "via", met.via); }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "punch session failed: " + e.getClass().getSimpleName());
        } finally {
            if (s != null) s.close();
            SyncCrypto.wipe(key);
            if (work != null && !work.done()) retryLater(work);
        }
    }

    private boolean recentlyOnWifi(String peer) {
        return "wifi".equals(lastRoutes.get(peer)) && System.currentTimeMillis() - peerPrefs(peer).getLong("lastSync", 0) < 2 * 60 * 1000;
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
    private Socket punchAny(List<InetSocketAddress[]> pairs, long deadline, final AtomicBoolean stop) {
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

    /**
     * Meet the partner in a slot, every way at once: over UDP (2.3, see UdpLink), with the TCP punch, and at a relay
     * computer if either phone has one (2.4, see RelayLink). The most direct way wins: UDP, then the TCP punch, then the
     * relay. When a less direct one gets through first, the others get a moment more, so both phones normally end up
     * on the same one. A partner on an older version doesn't announce a UDP port or relays, so only TCP is tried with
     * them. key: the pairing key, or an invite's secret while pairing. peer may be null (only relays are tried then).
     */
    private Punched punchBoth(String peerId, RemoteLink.Info peer, byte[] key, final long deadline) {
        final List<InetSocketAddress[]> pairs = "udp".equals(punchMode) || "relay".equals(punchMode) ? new ArrayList<>() : punchPairs(peer);
        final int udpPort = UdpLink.portFor(key);
        final List<InetSocketAddress> targets = "tcp".equals(punchMode) || "relay".equals(punchMode) ? new ArrayList<>() : udpTargets(peer, udpPort);
        final List<java.net.DatagramSocket> socks = targets.isEmpty() ? new ArrayList<>() : udpSockets(targets, udpPort);
        final List<String> relays = "udp".equals(punchMode) || "tcp".equals(punchMode) ? new ArrayList<>() : relaysFor(peerId, peer);
        if (pairs.isEmpty() && socks.isEmpty() && relays.isEmpty()) return null;
        final AtomicBoolean[] stops = {new AtomicBoolean(), new AtomicBoolean(), new AtomicBoolean()}; // by rank
        final LinkedBlockingQueue<Object[]> won = new LinkedBlockingQueue<>(); // {rank, connection or null}
        final AtomicBoolean decided = new AtomicBoolean(); // once set, a late result closes itself
        final boolean[] running = new boolean[3];
        final String[] via = {"udp", "punch", "relay"};
        final RelayLink.Outcome relayOutcome = new RelayLink.Outcome();
        if (!socks.isEmpty()) {
            final byte[] k = key.clone();
            running[0] = race(0, won, decided, () -> {
                try { return UdpLink.punch(socks, targets, k, deadline, stops[0], random); } finally { SyncCrypto.wipe(k); }
            });
        }
        if (!pairs.isEmpty()) running[1] = race(1, won, decided, () -> punchAny(pairs, deadline, stops[1]));
        if (!relays.isEmpty()) {
            final byte[] token;
            try { token = RelayLink.token(key); } catch (java.security.GeneralSecurityException e) { return null; }
            running[2] = race(2, won, decided, () -> RelayLink.meetAny(relayTargets(relays), token, relayPhone, deadline, stops[2], relayOutcome));
        }
        Object[] best = new Object[3];
        long graceUntil = 0;
        try {
            while (true) {
                int b = bestRank(best);
                if (b == 0) break;
                long now = System.currentTimeMillis();
                boolean betterRunning = false;
                for (int r = 0; r < (b < 0 ? 3 : b); r++) betterRunning |= running[r];
                if (!betterRunning) break;
                long wait = (b >= 0 ? graceUntil : deadline + 2000) - now;
                if (wait <= 0) break;
                Object[] o = won.poll(wait, TimeUnit.MILLISECONDS);
                if (o == null) continue;
                int rank = (Integer) o[0];
                running[rank] = false;
                if (o[1] != null) { best[rank] = o[1]; if (graceUntil == 0) graceUntil = System.currentTimeMillis() + UDP_GRACE_MS; }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (AtomicBoolean st : stops) st.set(true);
        // Don't wait for the other tries to wind down (a TCP punch can take seconds to give up): whatever they still
        // find closes itself. One that finished just as we stopped is taken, or closed.
        synchronized (won) {
            decided.set(true);
            Object[] o;
            while ((o = won.poll()) != null) {
                int rank = (Integer) o[0];
                if (o[1] == null) continue;
                if (best[rank] == null) best[rank] = o[1]; else closeConnection(o[1]);
            }
        }
        if (!relays.isEmpty()) relayState = relayOutcome.reached ? (best[2] != null ? "ok" : relayOutcome.needsKey ? "private" : relayOutcome.wrongKey ? "wrongkey" : "alone") : "unreachable";
        int b = bestRank(best);
        for (int r = 0; r < 3; r++) if (r != b && best[r] != null) closeConnection(best[r]);
        if (b < 0) return null;
        if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "met over " + via[b]);
        return new Punched(best[b] instanceof UdpLink.Conn ? Pipe.of((UdpLink.Conn) best[b]) : Pipe.of((Socket) best[b]), via[b]);
    }

    /** One way of meeting, on its own thread. Its result goes to {@code won}, or closes itself once it's too late. */
    private static boolean race(final int rank, final LinkedBlockingQueue<Object[]> won, final AtomicBoolean decided, final java.util.concurrent.Callable<Object> attempt) {
        Thread t = new Thread(() -> {
            Object c = null;
            try { c = attempt.call(); } catch (Exception e) { /* didn't meet */ }
            synchronized (won) {
                if (!decided.get()) { won.add(new Object[]{rank, c}); return; }
            }
            if (c != null) closeConnection(c);
        }, "pup-sync-meet-" + rank);
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static int bestRank(Object[] best) {
        for (int r = 0; r < best.length; r++) if (best[r] != null) return r;
        return -1;
    }

    private static void closeConnection(Object c) {
        if (c instanceof UdpLink.Conn) ((UdpLink.Conn) c).close();
        else if (c instanceof Socket) closeQuietly((Socket) c);
    }

    // ----------------------------------------------------------------- relay computer (see RelayLink)

    /** The relays set on this phone ("host:port"), in the order they were entered. */
    private List<String> myRelays() {
        List<String> out = new ArrayList<>();
        for (String r : prefs().getString("relays", "").split("\n")) {
            String a = RemoteLink.relayAddress(r);
            if (a != null && !out.contains(a) && out.size() < RemoteLink.MAX_RELAYS) out.add(a);
        }
        return out;
    }

    /**
     * The relays to meet a partner at: the ones this phone tells them about and the ones they told this phone about.
     * id null: someone being paired with.
     */
    private List<String> relaysFor(String id, RemoteLink.Info peer) {
        if (peer != null) for (Map.Entry<String, String> e : peer.relayKeys.entrySet()) heardKeys.put(e.getKey(), e.getValue());
        List<String> out = myRelaysFor(id);
        if (peer != null) for (String r : peer.relays) if (!out.contains(r) && out.size() < 2 * RemoteLink.MAX_RELAYS) out.add(r);
        return out;
    }

    // ----------------------------------------------------------------- whose relay is it (2.12)
    //
    // A relay is someone's own computer. One typed on this phone is this person's to share. One taken from a partner
    // (adoptRelays) is used only with that partner and told to nobody else, unless that partner's phone said its
    // person allows it (RemoteLink.Info.shareable, only ever for their own relays: one step, never further).

    /** Relays this phone took from a partner: "host:port" → that partner's id. Every other relay was typed here. */
    private Map<String, String> relayOrigins() {
        SharedPreferences p = prefs();
        if (!p.getBoolean("relayFromSet", false)) migrateRelayOrigins();
        Map<String, String> out = new java.util.TreeMap<>();
        try {
            JSONObject o = new JSONObject(p.getString("relayFrom", "{}"));
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String r = it.next(), id = o.optString(r, "");
                if (RemoteLink.relayAddress(r) != null && !id.isEmpty()) out.put(r, id);
            }
        } catch (JSONException e) { /* none */ }
        return out;
    }

    private void saveRelayOrigins(Map<String, String> m) {
        prefs().edit().putString("relayFrom", new JSONObject(m).toString()).putBoolean("relayFromSet", true).apply();
    }

    /**
     * Before 2.12 a relay taken from a partner was saved like a typed one. A private relay whose key this phone didn't
     * save itself, but a partner told it, is taken to be from that partner. An open relay can't be told apart and
     * counts as typed (its owner lets anyone use it).
     */
    private void migrateRelayOrigins() {
        Map<String, String> out = new java.util.TreeMap<>();
        Map<String, String> saved = savedRelayKeys();
        for (String r : myRelays()) {
            if (saved.containsKey(r)) continue;
            String best = null;
            long at = -1;
            for (String id : peers()) {
                RemoteLink.Info i = peerInfo(id);
                if (i != null && i.relays.contains(r) && i.relayKeys.containsKey(r) && i.at > at) { best = id; at = i.at; }
            }
            if (best != null) out.put(r, best);
        }
        saveRelayOrigins(out);
    }

    /** Whether this person lets partners tell their other partners about this phone's own relays (off at first). */
    private boolean relaySharing() { return prefs().getBoolean("relayShare", false); }

    /** Allow or stop partners passing this phone's own relays on to their other partners (2.12). */
    public void setRelaySharing(boolean on) {
        if (relaySharing() == on) return;
        prefs().edit().putBoolean("relayShare", on).apply();
        lastSentInfo.clear(); // partners hear at the next sync, or now if they're on a line
        try { letterWork.execute(() -> { for (String peer : peers()) sendPlacesByLetter(peer); }); } catch (RuntimeException ignored) { }
    }

    /**
     * This phone's relays a partner may know of and meet it at (peer null: someone being paired with): its own ones,
     * one taken from that very partner, and one taken from another partner who allows passing it on.
     */
    private List<String> myRelaysFor(String peer) {
        List<String> mine = myRelays();
        Map<String, String> from = relayOrigins();
        if (from.isEmpty()) return mine;
        Map<String, List<String>> passable = new HashMap<>();
        for (String giver : new java.util.HashSet<>(from.values())) {
            RemoteLink.Info i = isPeer(giver) ? peerInfo(giver) : null;
            passable.put(giver, i == null ? Collections.<String>emptyList() : i.shareable);
        }
        return tellable(mine, from, peer, passable);
    }

    /**
     * The rule of myRelaysFor, on its own: mine (this phone's relays), from (relay → the partner it was taken from),
     * peer (who's asking; null: someone new), passable (giver → the relays they let this phone pass on).
     */
    static List<String> tellable(List<String> mine, Map<String, String> from, String peer, Map<String, List<String>> passable) {
        List<String> out = new ArrayList<>();
        for (String r : mine) {
            String giver = from.get(r);
            List<String> ok = giver == null ? null : passable.get(giver);
            if (giver == null || giver.equals(peer) || ok != null && ok.contains(r)) out.add(r);
        }
        return out;
    }

    /** Who a relay of this phone came from, for messages ("your partner" when unknown). */
    private String relayOwnerName(String relay) {
        String giver = relayOrigins().get(relay);
        String name = giver == null ? "" : peerPrefs(giver).getString("peerName", "");
        return name.isEmpty() ? "your partner" : name;
    }

    /**
     * A pair's relays in an order both phones work out alike (2.12): by a hash of the pairing key with each address.
     * The first is the pair's meeting relay: both phones keep a line there, however many other relays they have.
     */
    static List<String> meetingOrder(byte[] key, List<String> relays) {
        final Map<String, String> rank = new HashMap<>();
        try {
            for (String r : relays) {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                md.update(key);
                md.update((byte) 0);
                md.update(r.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                rank.put(r, RelayLine.hex(md.digest(), 0, 32));
            }
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        List<String> out = new ArrayList<>(new java.util.LinkedHashSet<>(relays));
        Collections.sort(out, (a, b) -> rank.get(a).compareTo(rank.get(b)));
        return out;
    }

    /**
     * Which relays to keep lines to (2.12): every partner's meeting relay first, so each pair shares one even when
     * partners use many different relays, then each one's second, then the rest, while there are fewer than max.
     * ranked: partner → their relays in meetingOrder. Returns relay → the partners whose letters go through it.
     */
    static Map<String, List<String>> planLines(Map<String, List<String>> ranked, int max) {
        java.util.LinkedHashSet<String> pick = new java.util.LinkedHashSet<>();
        for (int round = 0; ; round++) {
            boolean more = false;
            for (List<String> rs : ranked.values()) {
                if (round >= rs.size()) continue;
                more = true;
                if (round == 0 || pick.size() < max) pick.add(rs.get(round));
            }
            if (!more) break;
        }
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        for (String r : pick) out.put(r, new ArrayList<>());
        for (Map.Entry<String, List<String>> e : ranked.entrySet()) {
            for (String r : e.getValue()) { List<String> who = out.get(r); if (who != null) who.add(e.getKey()); }
        }
        return out;
    }

    /**
     * Where to ask for app updates (2.5.12): this phone's relays, then its partners'. Each is a host:port and its
     * addresses to try. Looks host names up, so not on the main thread.
     */
    public List<Map.Entry<String, List<InetSocketAddress>>> updateRelays() {
        List<String> all = myRelays();
        for (String id : peers()) {
            RemoteLink.Info i = peerInfo(id);
            if (i != null) for (String r : i.relays) if (!all.contains(r) && all.size() < 4 * RemoteLink.MAX_RELAYS) all.add(r);
        }
        List<Map.Entry<String, List<InetSocketAddress>>> out = new ArrayList<>();
        for (String r : all) {
            List<InetSocketAddress> t = relayTargets(java.util.Collections.singletonList(r));
            if (!t.isEmpty()) out.add(new java.util.AbstractMap.SimpleImmutableEntry<>(r, t));
        }
        return out;
    }

    /** Where to connect for each relay: its IPv6 and IPv4 address (a host name is looked up here). */
    private List<InetSocketAddress> relayTargets(List<String> relays) {
        List<InetSocketAddress> out = new ArrayList<>();
        for (String r : relays) {
            String[] hp = RemoteLink.parseEndpoint(r, RelayLink.DEFAULT_PORT);
            if (hp == null) continue;
            int port = Integer.parseInt(hp[1]);
            int from = out.size();
            relayTargetsOf(hp[0], port, out);
            String code = relayKeyFor(r);
            byte[] key = code == null ? null : RelayKey.key(code);
            for (int k = from; k < out.size(); k++) RelayKey.remember(out.get(k), key);
        }
        return out;
    }

    // ----------------------------------------------------------------- relay keys (2.7)

    /** Keys partners and invites told this phone about, this run ("host:port" → code); the saved ones come first. */
    private final Map<String, String> heardKeys = new java.util.concurrent.ConcurrentHashMap<>();

    /** This phone's saved relay keys ("host:port" → code): typed as address#KEY, or handed over by the relay itself. */
    private Map<String, String> savedRelayKeys() {
        Map<String, String> out = new java.util.TreeMap<>();
        try {
            JSONObject o = new JSONObject(prefs().getString("relayKeys", "{}"));
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String r = it.next(), c = RelayKey.normalize(o.optString(r, ""));
                if (RemoteLink.relayAddress(r) != null && c != null) out.put(r, c);
            }
        } catch (JSONException e) { /* none */ }
        return out;
    }

    private void saveRelayKey(String relay, String code) {
        Map<String, String> m = savedRelayKeys();
        if (code == null) m.remove(relay); else m.put(relay, code);
        prefs().edit().putString("relayKeys", new JSONObject(m).toString()).apply();
        lastSentInfo.clear(); // partners learn it at the next sync
        RelayLine l;
        synchronized (this) { l = lines.get(relay); }
        if (l != null) l.reconnect(); // so the open line proves the key from now on
        try { // partners on the line now hear of it right away (once the line is back)
            letterWork.execute(() -> {
                if (l != null) l.awaitConnected(RECONNECT_WAIT_MS);
                for (String peer : peers()) sendPlacesByLetter(peer);
            });
        } catch (RuntimeException ignored) { }
    }

    /** The key to use for a relay: saved on this phone, else the newest a partner told us, else one heard while pairing. */
    String relayKeyFor(String relay) {
        String mine = savedRelayKeys().get(relay);
        if (mine != null) return mine;
        String best = null;
        long at = -1;
        for (String id : peers()) {
            RemoteLink.Info i = peerInfo(id);
            String c = i == null ? null : i.relayKeys.get(relay);
            if (c != null && i.at > at) { best = c; at = i.at; }
        }
        return best != null ? best : heardKeys.get(relay);
    }

    /** A relay host's IPv6 and IPv4 address at this port (a host name is looked up here). */
    private static void relayTargetsOf(String host, int port, List<InetSocketAddress> out) {
        InetAddress literal = RemoteLink.literal(host);
        if (literal != null) { out.add(new InetSocketAddress(literal, port)); return; }
        try {
            boolean v4 = false, v6 = false;
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a.isAnyLocalAddress() || a.isMulticastAddress()) continue;
                boolean six = a instanceof Inet6Address;
                if (six ? v6 : v4) continue;
                if (six) v6 = true; else v4 = true;
                out.add(new InetSocketAddress(a, port));
            }
        } catch (IOException ignored) { /* can't look it up right now */ }
    }

    /** Set this phone's relay computers (one per line or separated by commas; "" clears them). Returns an error or "". */
    public String setRelays(String text) {
        List<String> out = new ArrayList<>();
        Map<String, String> typedKeys = new java.util.HashMap<>();
        for (String part : (text == null ? "" : text).split("[\\s,]+")) {
            if (part.isEmpty()) continue;
            String[] ak = RelayKey.split(part); // "address#KEY" (2.7)
            if (part.indexOf('#') >= 0 && ak[1] == null) return "The part after # should be the relay's key: 16 letters and numbers, like ABCD-EFGH-JKLM-NPQR.";
            part = ak[0];
            String a = RemoteLink.relayAddress(part);
            if (a != null && ak[1] != null) typedKeys.put(a, ak[1]);
            if (a == null) return "\"" + (part.length() > 60 ? part.substring(0, 60) + "…" : part) + "\" isn't an address. Use one like [2001:db8::5]:" + RelayLink.DEFAULT_PORT + ", 203.0.113.5:" + RelayLink.DEFAULT_PORT + " or home.example.net.";
            if (!out.contains(a)) out.add(a);
        }
        if (out.size() > RemoteLink.MAX_RELAYS) return "Up to " + RemoteLink.MAX_RELAYS + " relays.";
        // Cleared on purpose: don't take a partner's relay again by itself (see adoptRelays).
        Map<String, String> from = relayOrigins();
        from.keySet().retainAll(out);
        from.keySet().removeAll(typedKeys.keySet()); // given its key directly: this person's own now (2.12)
        saveRelayOrigins(from);
        prefs().edit().putString("relays", android.text.TextUtils.join("\n", out)).putBoolean("relaysCleared", out.isEmpty()).apply();
        for (Map.Entry<String, String> e : typedKeys.entrySet()) saveRelayKey(e.getKey(), e.getValue());
        relayState = "";
        lastSentInfo.clear();
        synchronized (this) { if (remoteOn() && isListening()) startRemote(); else updateLines(); }
        return "";
    }

    /**
     * One less step when pairing: when the partner has a relay computer and this phone has none, save theirs as this
     * phone's too (it shows in Settings like one typed in). Not when this phone has its own, or when its person cleared
     * the field on purpose. Reports "relaysAdopted" { relays, name }.
     */
    private void adoptRelays(List<String> theirs, String peer, String name) {
        if (theirs == null || theirs.isEmpty()) return;
        List<String> out = new ArrayList<>();
        synchronized (this) {
            if (!myRelays().isEmpty() || prefs().getBoolean("relaysCleared", false)) return;
            for (String r : theirs) {
                String a = RemoteLink.relayAddress(r);
                if (a != null && !out.contains(a) && out.size() < RemoteLink.MAX_RELAYS) out.add(a);
            }
            if (out.isEmpty()) return;
            // Syncing apart goes through a relay (2.5.10): a saved one is used, as when it's entered by hand.
            prefs().edit().putString("relays", android.text.TextUtils.join("\n", out)).putBoolean("remoteOn", true).apply();
            // It's the partner's computer: used with them only, unless they allow more (2.12).
            Map<String, String> from = relayOrigins();
            if (peer != null) for (String r : out) from.put(r, peer);
            saveRelayOrigins(from);
            relayState = "";
            lastSentInfo.clear();
            if (isListening()) startRemote(); else updateLines();
        }
        emit("relaysAdopted", "relays", android.text.TextUtils.join(", ", out), "name", name == null ? "" : name);
    }

    /** The pairing info this phone sends, with its relay computers (2.5.1; older phones ignore them). */
    private String withRelays(String infoJson) {
        List<String> mine = myRelaysFor(null);
        if (mine.isEmpty()) return infoJson;
        try {
            JSONObject o = new JSONObject(infoJson);
            o.put("relays", new JSONArray(mine));
            return o.toString();
        } catch (JSONException e) { return infoJson; }
    }

    /** The relay computers in a partner's pairing info (none from older phones). */
    public static List<String> relaysIn(String infoJson) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONObject(infoJson).optJSONArray("relays");
            if (a != null) for (int i = 0; i < a.length() && out.size() < RemoteLink.MAX_RELAYS; i++) {
                String r = RemoteLink.relayAddress(a.optString(i, ""));
                if (r != null && !out.contains(r)) out.add(r);
            }
        } catch (JSONException | NullPointerException e) { /* nothing usable */ }
        return out;
    }

    /** Check that each relay answers. Reports "relayCheck" { ok, relay, ms | error } per relay. */
    public void checkRelays() {
        final List<String> relays = myRelays();
        handlers.execute(() -> {
            if (relays.isEmpty()) { emit("relayCheck", "ok", "false", "error", "Add a relay address first."); return; }
            for (String r : relays) {
                String err = null;
                long best = -1;
                List<InetSocketAddress> ts = relayTargets(Collections.singletonList(r));
                if (ts.isEmpty()) err = "Couldn't look up " + r + ".";
                for (InetSocketAddress t : ts) {
                    try { long ms = RelayLink.check(t, 6000); if (best < 0 || ms < best) best = ms; }
                    catch (RelayKey.Refused e) {
                        if (err == null || err.startsWith("No answer") || err.startsWith("This phone has no IPv6")) err = e.reason == RelayKey.PRIVATE
                                ? r + " answered, but it's a private relay and this phone doesn't have its key. Type the address with its key (address#KEY), or ask whoever runs it."
                                : r + " answered, but didn't take this phone's key for it (it may have a new key). Ask whoever runs it for the key and type address#KEY.";
                    }
                    catch (IOException e) {
                        boolean myV6 = false;
                        for (String h : myAddresses()) myV6 |= h.indexOf(':') >= 0;
                        if (err == null) err = t.getAddress() instanceof Inet6Address && !myV6
                                ? "This phone has no IPv6 on this network, so it can't reach " + r + "."
                                : "No answer from " + r + ". Is the relay computer on, with the relay running, and reachable from the internet?";
                    }
                }
                if (best >= 0) emit("relayCheck", "ok", "true", "relay", r, "ms", String.valueOf(best), "keyed", relayKeyFor(r) != null ? "true" : "false");
                else emit("relayCheck", "ok", "false", "relay", r, "error", err);
            }
        });
    }

    // ----------------------------------------------------------------- remote control of your own relay (2.6.1)

    /** The relay this phone has the remote-control code for, or "" (the code itself is kept only as a wrapped key). */
    public String relayAdminRelay() {
        SharedPreferences p = prefs();
        return p.getString("adminKey", null) != null ? p.getString("adminRelay", "") : "";
    }

    public void relayAdminForget() { prefs().edit().remove("adminRelay").remove("adminKey").apply(); }

    // ----------------------------------------------------------------- names for the relay window (2.20.6)
    //
    // The relay computer's window lists who's connected. The relay only knows random inbox ids; this phone, when it has
    // the relay's remote-control code, tells it which are this person's and their partners' (signed with the code, so
    // nobody else can name anyone there). Partners' own other partners stay nameless.

    private volatile String relayMe = "";
    private volatile Map<String, String> relayPeerNames = new HashMap<>();
    private String namesSent = "";
    private long namesSentAt;
    private boolean namesTooOld; // the relay didn't know the command: ask again once it's back (it updates itself) (2.20.7)
    private static final long NAMES_AGAIN_MS = 6 * 3_600_000L;

    /** From the page: {"me": name, "peers": {deviceId: name}}. */
    public void setRelayNames(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONObject ps = o.optJSONObject("peers");
            Map<String, String> m = new HashMap<>();
            if (ps != null) for (java.util.Iterator<String> it = ps.keys(); it.hasNext() && m.size() < 32; ) { String id = it.next(); m.put(id, ps.optString(id, "")); }
            relayMe = o.optString("me", "");
            relayPeerNames = m;
        } catch (JSONException e) { return; }
        sendRelayNames();
    }

    /** "inbox<TAB>name" lines for the relay, or "" when there's nothing to name. */
    String relayNamesPayload() {
        Map<String, String> names = relayPeerNames;
        java.util.TreeMap<String, String> rows = new java.util.TreeMap<>();
        String me = relayMe.trim();
        for (Map.Entry<String, String> e : theirInboxes.entrySet()) {
            String n = names.get(e.getValue());
            if (n != null && !n.trim().isEmpty()) rows.put(e.getKey(), n.trim());
        }
        if (!me.isEmpty()) for (String inbox : myInboxes.keySet()) rows.put(inbox, me + " (you)");
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : rows.entrySet()) b.append(e.getKey()).append('\t').append(e.getValue().replaceAll("[\\t\\n\\r]", " ")).append('\n');
        return b.toString();
    }

    /** Tell the relay (the one this phone has the code for) the names, when they changed or now and then. */
    private void sendRelayNames() {
        final String relay = relayAdminRelay();
        if (relay.isEmpty()) return;
        final String payload = relayNamesPayload();
        if (payload.isEmpty()) return;
        final long now = System.currentTimeMillis();
        synchronized (this) {
            if (payload.equals(namesSent) && now - namesSentAt < NAMES_AGAIN_MS) return;
            namesSent = payload;
            namesSentAt = now; // also after a refusal: an older relay (or a changed code) isn't asked again for hours
        }
        final byte[] key = unwrap(prefs().getString("adminKey", null));
        if (key == null) return;
        try {
            handlers.execute(() -> {
                for (InetSocketAddress t : relayTargets(Collections.singletonList(relay))) {
                    try { RelayAdmin.ask(t, key, RelayAdmin.NAMES, payload.getBytes(java.nio.charset.StandardCharsets.UTF_8), 8000); return; }
                    catch (RelayAdmin.Refused e) {
                        // An older relay: this very phone's newer app often makes it update itself seconds later, so try
                        // again when the line to it connects again (2.20.6 waited 6 hours). A wrong code isn't retried.
                        if (e.reason == RelayAdmin.UNKNOWN) synchronized (LanSync.this) { namesTooOld = true; }
                        return;
                    }
                    catch (IOException e) { /* the next address */ }
                }
                synchronized (LanSync.this) { namesSentAt = 0; } // not reached: try again at the next chance
            });
        } catch (RuntimeException ignored) { }
    }

    /**
     * Saves the remote-control code for a relay (one of this phone's, "" = the first), after checking it with the relay.
     * Reports "relayAdmin" { ok, command: "save", relay, status | error }.
     */
    public void relayAdminSave(String relayText, String codeText) {
        final String code = RelayAdmin.normalizeCode(codeText);
        List<String> mine = myRelays();
        String r = relayText == null || relayText.trim().isEmpty() ? (mine.isEmpty() ? null : mine.get(0)) : RemoteLink.relayAddress(relayText.trim());
        if (r == null) { emit("relayAdmin", "ok", "false", "command", "save", "error", "Save the relay's address first."); return; }
        if (code == null) { emit("relayAdmin", "ok", "false", "command", "save", "error", "That isn't a remote-control code: it has 16 letters and numbers, like ABCD-EFGH-JKLM-NPQR."); return; }
        final String relay = r;
        final byte[] key = RelayAdmin.key(code);
        handlers.execute(() -> {
            String[] got = askRelay(relay, key, RelayAdmin.STATUS);
            if (got[0] == null) { emit("relayAdmin", "ok", "false", "command", "save", "relay", relay, "error", got[1]); return; }
            String wrapped = wrap(key);
            if (wrapped == null) { emit("relayAdmin", "ok", "false", "command", "save", "relay", relay, "error", "Couldn't keep the code safely on this phone."); return; }
            prefs().edit().putString("adminRelay", relay).putString("adminKey", wrapped).apply();
            emit("relayAdmin", "ok", "true", "command", "save", "relay", relay, "status", got[0]);
            synchronized (LanSync.this) { namesSent = ""; }
            sendRelayNames(); // the relay window can name who's connected now (2.20.6)
        });
    }

    /**
     * "status", "restart", "private" or "open" on the relay this phone has the code for. Reports "relayAdmin"
     * { ok, command, relay, status | error }.
     */
    public void relayAdmin(final String command) {
        final byte c = "restart".equals(command) ? RelayAdmin.RESTART : "private".equals(command) ? RelayAdmin.PRIVATE
                : "open".equals(command) ? RelayAdmin.OPEN : RelayAdmin.STATUS;
        final String name = c == RelayAdmin.RESTART ? "restart" : c == RelayAdmin.PRIVATE ? "private" : c == RelayAdmin.OPEN ? "open" : "status";
        final String relay = relayAdminRelay();
        final byte[] key = unwrap(prefs().getString("adminKey", null));
        if (relay.isEmpty() || key == null) { emit("relayAdmin", "ok", "false", "command", name, "error", "Type the relay's remote-control code first."); return; }
        handlers.execute(() -> {
            String[] got = askRelay(relay, key, c);
            if (got[0] == null) emit("relayAdmin", "ok", "false", "command", name, "relay", relay, "error", got[1]);
            else {
                emit("relayAdmin", "ok", "true", "command", name, "relay", relay, "status", got[0]);
                if (c == RelayAdmin.STATUS) { synchronized (LanSync.this) { namesSent = ""; } sendRelayNames(); } // "Check on it" also refreshes the names
            }
        });
    }

    /** {answer, null} or {null, what to tell the person}. */
    private String[] askRelay(String relay, byte[] key, byte command) {
        List<InetSocketAddress> ts = relayTargets(Collections.singletonList(relay));
        if (ts.isEmpty()) return new String[]{null, "Couldn't look up " + relay + "."};
        String err = null;
        for (InetSocketAddress t : ts) {
            try {
                String answer = RelayAdmin.ask(t, key, command, 8000);
                // The relay hands its own key over, sealed with this phone's remote-control code (2.7): keep it, so
                // this phone (and, through it, its partners) can use the relay when it's private.
                String code = RelayAdmin.relayKeyIn(answer);
                if (code != null && !code.equals(savedRelayKeys().get(relay))) saveRelayKey(relay, code);
                return new String[]{answer, null};
            } catch (RelayAdmin.Refused e) {
                if (e.reason == RelayAdmin.CANT && command != RelayAdmin.RESTART) return new String[]{null, "That relay has no key yet, so it can't be private. Restart it with the newest start-relay.ps1 or PupRelay.exe (2.7 or newer) first."};
                switch (e.reason) {
                    case RelayAdmin.OFF: return new String[]{null, "Remote control isn't turned on at that relay. Start it with the newest start-relay.ps1 (2.6.1 or newer)."};
                    case RelayAdmin.LOCKED: return new String[]{null, "Too many wrong codes were tried on that relay, so it isn't taking remote control right now. Try again in an hour."};
                    case RelayAdmin.WRONG: return new String[]{null, "That code isn't right for this relay. It's in admin-code.txt, next to start-relay.ps1 on the relay computer."};
                    case RelayAdmin.CANT: return new String[]{null, "This relay was started in a way that can't restart itself. Restart it on the computer (stop-relay.ps1, then start-relay.ps1)."};
                    default: return new String[]{null, "The relay didn't understand. Update the relay to the newest version."};
                }
            } catch (IOException e) {
                if (err == null) err = "No answer from " + relay + " about remote control. Is the relay running, and is it 2.6.1 or newer?";
            }
        }
        return new String[]{null, err};
    }

    /** The partner's internet addresses at this pairing's UDP port, if the partner speaks UDP (2.3 and newer). */
    private List<InetSocketAddress> udpTargets(RemoteLink.Info peer, int port) {
        List<InetSocketAddress> out = new ArrayList<>();
        if (peer == null || peer.udpPort <= 0) return out;
        List<String> mine = myAddresses();
        for (String h : peer.addrs) {
            InetAddress b = RemoteLink.literal(h);
            if (b != null && !mine.contains(b.getHostAddress()) && out.size() < 8) out.add(new InetSocketAddress(b, port));
        }
        return out;
    }

    /** A UDP socket on each of this phone's internet addresses that can reach one of the targets. */
    private List<java.net.DatagramSocket> udpSockets(List<InetSocketAddress> targets, int port) {
        List<java.net.DatagramSocket> out = new ArrayList<>();
        for (String m : myAddresses()) {
            InetAddress a = RemoteLink.literal(m);
            if (a == null) continue;
            boolean useful = false;
            for (InetSocketAddress t : targets) if (t.getAddress().getClass() == a.getClass()) useful = true;
            if (!useful) continue;
            try { out.add(UdpLink.open(a, port)); } catch (IOException ignored) { }
            if (out.size() >= 4) break;
        }
        return out;
    }

    /** Debug builds only, for testing on one network: skip every direct route and always meet in a slot. */
    private boolean forcedPunch() { return !"auto".equals(punchMode); }

    /** Letters through the relay: normally, and in the debug "line" mode (which tries nothing else). */
    private boolean lettersAllowed() { return "auto".equals(punchMode) || "line".equals(punchMode); }

    /**
     * Debug builds only: "udp", "tcp", "relay" or "both" (every way) skip every direct route and meet in a slot over
     * that; "auto" is normal (direct first, then every way).
     */
    public void setPunchMode(String mode) {
        if (allowLoopback && ("udp".equals(mode) || "tcp".equals(mode) || "both".equals(mode) || "relay".equals(mode) || "line".equals(mode) || "auto".equals(mode))) punchMode = mode;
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
                if (inviteNearby) return; // a nearby invite is only for the local network
                RemoteLink.Knock ik = checkInviteKnock(frame);
                if (ik != null) hostInvite(s, ik, null);
                return;
            }
            if (!remoteOn()) return;
            String[] who = new String[1];
            RemoteLink.Knock k = knockFromAnyPartner(frame, who);
            if (k == null) return;
            synchronized (this) { key = loadKey(who[0]); }
            if (key == null) return;
            s.setSoTimeout(TIMEOUT_MS);
            PartnerHost host = new PartnerHost(s.getInetAddress().getHostAddress(), who[0]);
            host.knock = k;
            if (RemoteLink.serveSession(s.getInputStream(), s.getOutputStream(), key, k.nonce, host, random, SyncCrypto.PBKDF2_ITERATIONS) > 0) lastRoutes.put(who[0], "internet");
        } catch (Exception e) {
            Log.w(TAG, "internet connection rejected: " + e.getClass().getSimpleName());
        } finally {
            SyncCrypto.wipe(key);
            closeQuietly(s);
            publicActive.decrementAndGet();
        }
    }

    private String remoteFailure(String id) {
        RemoteLink.Info peer = peerInfo(id);
        if (peer == null || peer.isEmpty()) return "Couldn't reach your partner on Wi-Fi, and this phone doesn't know an internet address for them yet. Sync once on the same Wi-Fi with internet sync on for both of you, or use their connection code.";
        return "Couldn't reach your partner on Wi-Fi or over the internet. Their phone needs internet sync on and the app open (or Live notifications on). Some mobile networks block direct connections.";
    }

    /** Why the internet route didn't work, as specifically as this phone can tell. */
    private String remoteHint(String id) {
        RemoteLink.Info peer = peerInfo(id);
        boolean myV6 = false;
        for (String h : myAddresses()) if (h.indexOf(':') >= 0) myV6 = true;
        List<String> relays = relaysFor(id, peer);
        if (!relays.isEmpty() && "unreachable".equals(relayState)) return "Couldn't reach the relay (" + android.text.TextUtils.join(", ", relays) + "). Check that the relay computer is on with the relay running. Settings → Relay computer → Check tells you more.";
        if (!relays.isEmpty() && "private".equals(relayState)) return "The relay computer is private, and this phone doesn't have its key. Ask whoever runs it for the address with its key (address#KEY), or sync once on the same Wi-Fi with a partner who has it.";
        if (!relays.isEmpty() && "wrongkey".equals(relayState)) return "The relay computer didn't take this phone's key for it (it may have a new key). Ask whoever runs it for the address with its key (address#KEY).";
        if (!relays.isEmpty() && "alone".equals(relayState)) return "This phone reached the relay, but your partner's phone didn't come. Their app needs Pup Tracker 2.4 or newer with internet sync on, and to be open (or Live notifications on). If they've never synced with this relay set, send them your connection code.";
        if (peer == null || peer.isEmpty()) return "This phone doesn't know an internet address for your partner yet. Sync once on the same Wi-Fi with internet sync on for both of you, or paste their connection code.";
        if (!peer.endpoint.isEmpty()) return "Couldn't reach " + peer.endpoint + ". Check the port forwarding on that router, and that your partner's app is open with internet sync on.";
        if (!myV6) return "This phone has no IPv6 internet address on this network, and your partner hasn't set a public address. Try another network (many mobile networks have IPv6), or use a relay computer (Settings → Stay in sync when apart → Relay computer).";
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

    /**
     * The phone moved to another network: the page syncs soon, which also tells the partner the new addresses. The
     * relay lines are checked on every change of network (2.5.8), even when this phone's addresses look the same: on
     * networks without IPv6 (most mobile data and many Wi-Fis share one IPv4 address) there are none to compare, and a
     * line left on the old network would stay quiet until the next check, minutes later.
     */
    private void networkChanged() {
        String now = placesKey(myInfoFor(null));
        Network def = defaultNetwork();
        boolean moved = def != null && !def.equals(lastNetwork);
        if (def != null) lastNetwork = def;
        if (moved) { netMemory.useNetwork(networkKey(), System.currentTimeMillis()); moveLines(); lookAgain(); } // connections on the old network are gone (or should be)
        if (now.equals(lastSeenInfo)) return;
        lastSeenInfo = now;
        if (!moved) kickLines(true);
        emit("networkChanged", "changed", "1");
    }

    private volatile Network lastNetwork;

    /**
     * Which network the phone is on, for NetMemory (2.15.0): its kind, plus for mobile data the operator's code and for
     * the rest the DNS servers, the IPv4 subnet and the gateway. Nothing here needs a permission (a Wi-Fi's name would
     * need location access). "" when Android doesn't say.
     */
    private String networkKey() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            android.net.NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (c == null || lp == null) return "";
            if (!c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) && c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
                android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
                String op = tm == null ? "" : tm.getNetworkOperator();
                if ((op == null || op.isEmpty()) && tm != null) op = tm.getSimOperator();
                return "mobile|" + (op == null ? "" : op);
            }
            String kind = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ? "vpn"
                    : c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                    : c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ? "eth" : "other";
            List<String> parts = new ArrayList<>();
            for (InetAddress d : lp.getDnsServers()) parts.add("d" + d.getHostAddress());
            for (LinkAddress a : lp.getLinkAddresses()) {
                if (!(a.getAddress() instanceof Inet4Address)) continue;
                byte[] b = a.getAddress().getAddress();
                int bits = a.getPrefixLength();
                for (int i = 0; i < b.length; i++) {
                    int keep = Math.max(0, Math.min(8, bits - 8 * i));
                    b[i] = (byte) (b[i] & (0xff << (8 - keep)));
                }
                parts.add("s" + InetAddress.getByAddress(b).getHostAddress() + "/" + bits);
            }
            for (android.net.RouteInfo r : lp.getRoutes()) {
                if (r.isDefaultRoute() && r.getGateway() != null) parts.add("g" + r.getGateway().getHostAddress());
            }
            Collections.sort(parts);
            return kind + "|" + android.text.TextUtils.join(",", parts);
        } catch (RuntimeException | java.net.UnknownHostException e) {
            return "";
        }
    }

    private Network defaultNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm == null ? null : cm.getActiveNetwork();
        } catch (RuntimeException e) { return null; }
    }

    // ----------------------------------------------------------------- always-on relay lines (2.5, see RelayLine, Mailbox)
    //
    // With a relay computer, each phone keeps one quiet connection open to it (while it's listening: app open, or Live
    // notifications on). A sync goes to the partner's inbox there as a sealed letter: handed over at once if their
    // phone is connected, kept until it is otherwise. Their phone merges it, in the background if need be, and answers
    // with a letter of its own. Photos and recordings still go through a meeting, which a short letter now starts on
    // both phones at once instead of waiting for the next slot on the clock.

    private static final int LINE_PING_MINUTES = 8;
    private static final long LINE_CHECK_MS = 15 * 60_000;     // meeting slots while letters cover every partner
    private static final long LETTER_FRESH_MS = 3 * 60_000;    // a "now" letter (test, meet) older than this is ignored
    private static final long RING_EVERY_MS = 30_000;
    private static final int MAX_LINES = 5; // besides each partner's meeting relay, which always gets a line (2.12)
    private static final int MAX_LETTER = 9 << 20;

    private static final class Interest {
        final List<byte[]> claims = new ArrayList<>(), watches = new ArrayList<>();
        final StringBuilder sig = new StringBuilder();
    }

    private final Map<String, RelayLine> lines = new HashMap<>();           // relay → line, guarded by this
    private volatile List<RelayLine> lineList = Collections.emptyList();   // the same lines, readable without the lock

    /**
     * For the Live notification (2.8.1): whether partners can reach this phone right now. With relay lines: every
     * partner who goes through a relay has at least one of theirs connected (a dead relay someone else still lists
     * doesn't count); without a relay, the phone is on a network. Never blocks (the main thread asks).
     */
    public boolean reachableNow() {
        List<RelayLine> ls = lineList;
        if (ls.isEmpty()) return defaultNetwork() != null;
        java.util.Set<String> up = new java.util.HashSet<>();
        for (RelayLine l : ls) if (l.isConnected()) up.add(l.name);
        Map<String, List<String>> via = lineRelays;
        if (via.isEmpty()) return !up.isEmpty();
        for (List<String> relays : via.values()) {
            boolean any = false;
            for (String r : relays) if (up.contains(r)) { any = true; break; }
            if (!any) return false;
        }
        return true;
    }
    private final Map<String, String> lineSigs = new HashMap<>();          // relay → what it was told, guarded by this
    private volatile Map<String, String> myInboxes = new HashMap<>();      // my inbox (hex) → partner
    private volatile Map<String, String> theirInboxes = new HashMap<>();   // partner's inbox (hex) → partner
    private volatile Map<String, List<String>> lineRelays = new HashMap<>(); // partner → relays the letters go through
    private final ExecutorService letterWork = Executors.newSingleThreadExecutor();
    private final Map<String, String> sentHash = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> sentHashAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> heardHash = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> lastRing = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, LinkedBlockingQueue<Boolean>> testAnswers = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> recentNow = new java.util.concurrent.ConcurrentHashMap<>(); // peer|seq of "now" letters taken
    private final java.util.Set<String> meeting = Collections.synchronizedSet(new java.util.HashSet<String>());

    private String myIdFor(String peer) { return peerPrefs(peer).getString("myId", ""); }

    /** Which id this phone has with a partner: it's in every payload this phone sends ("from"). */
    private void learnMyId(String peer, String payloadJson) {
        String id = fromOf(payloadJson);
        if (id == null || id.equals(peer) || !isPeer(peer) || id.equals(myIdFor(peer))) return;
        peerPrefs(peer).edit().putString("myId", id).apply();
        updateLines();
    }

    /** The "from" of a sync payload, read without parsing all of it (it comes near the start). */
    public static String fromOf(String json) {
        if (json == null) return null;
        int i = json.indexOf("\"from\":\"");
        if (i < 0 || i > 400) return null;
        int start = i + 8, end = json.indexOf('"', start);
        if (end < 0) return null;
        String id = json.substring(start, end);
        return ID.matcher(id).matches() ? id : null;
    }

    /**
     * What a payload holds, leaving out what changes every time it's made (when it was sent, when each profile was
     * last stamped, the notification texts): two payloads with the same hash need no sync between them.
     */
    public static String contentHash(String payloadJson) {
        try {
            JSONObject o = new JSONObject(payloadJson);
            JSONObject d = o.optJSONObject("data");
            if (d == null) return null;
            JSONObject members = d.optJSONObject("members");
            if (members != null) {
                java.util.Iterator<String> it = members.keys();
                while (it.hasNext()) { JSONObject m = members.optJSONObject(it.next()); if (m != null) m.remove("updatedAt"); }
            }
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(d.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return RelayLine.hex(h, 0, 16);
        } catch (JSONException | java.security.NoSuchAlgorithmException | RuntimeException e) {
            return null;
        }
    }

    /** Open, close or update the lines to match the partners, their relays and whether internet sync runs. */
    private synchronized void updateLines() {
        Map<String, String> mine = new HashMap<>(), theirs = new HashMap<>();
        Map<String, List<String>> covering = new HashMap<>();
        Map<String, Interest> want = new java.util.LinkedHashMap<>();
        boolean on = remoteOn() && (checking || holdUntil > System.currentTimeMillis() || punchThread != null && punchThread.isAlive());
        Map<String, List<String>> ranked = new java.util.LinkedHashMap<>();
        Map<String, byte[][]> boxes = new HashMap<>(); // partner → {claim, my inbox, their inbox}
        if (on) for (String peer : peers()) {
            String me = myIdFor(peer);
            if (me.isEmpty()) continue;
            byte[] key = loadKey(peer);
            if (key == null) continue;
            try {
                List<String> rs = meetingOrder(key, relaysFor(peer, peerInfo(peer)));
                if (rs.isEmpty()) continue;
                byte[] claim = Mailbox.interest(key, me); // claim | who may post to it
                byte[] myIn = Mailbox.inbox(Mailbox.claim(key, me)), theirIn = Mailbox.inbox(Mailbox.claim(key, peer));
                ranked.put(peer, rs);
                boxes.put(peer, new byte[][]{claim, myIn, theirIn});
            } catch (java.security.GeneralSecurityException e) {
                Log.w(TAG, "no mailbox for a partner: " + e.getClass().getSimpleName());
            } finally {
                SyncCrypto.wipe(key);
            }
        }
        for (Map.Entry<String, List<String>> e : planLines(ranked, MAX_LINES).entrySet()) {
            Interest in = new Interest();
            want.put(e.getKey(), in);
            for (String peer : e.getValue()) {
                if (in.claims.size() >= RelayLine.MAX_INTEREST) break;
                byte[][] b = boxes.get(peer);
                in.claims.add(b[0]);
                in.watches.add(b[2]);
                in.sig.append(RelayLine.hex(b[1], 0, 32)).append(',');
                List<String> rs = covering.get(peer);
                if (rs == null) covering.put(peer, rs = new ArrayList<>());
                rs.add(e.getKey());
            }
        }
        for (Map.Entry<String, List<String>> e : ranked.entrySet()) {
            List<String> rs = covering.get(e.getKey());
            if (rs == null) continue;
            Collections.sort(rs, (a, b) -> e.getValue().indexOf(a) - e.getValue().indexOf(b)); // meeting relay first
            byte[][] b = boxes.get(e.getKey());
            mine.put(RelayLine.hex(b[1], 0, 32), e.getKey());
            theirs.put(RelayLine.hex(b[2], 0, 32), e.getKey());
        }
        myInboxes = mine;
        theirInboxes = theirs;
        lineRelays = covering;
        sendRelayNames();
        for (java.util.Iterator<Map.Entry<String, RelayLine>> it = lines.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, RelayLine> e = it.next();
            if (!want.containsKey(e.getKey())) { e.getValue().close(); lineSigs.remove(e.getKey()); it.remove(); }
        }
        for (Map.Entry<String, Interest> e : want.entrySet()) {
            final String relay = e.getKey();
            Interest in = e.getValue();
            RelayLine l = lines.get(relay);
            if (l == null) {
                l = new RelayLine(relay, () -> lineTargets(relay), LINE_PING_MINUTES, lineHandler);
                if (!netMemory.knowsNetwork()) netMemory.useNetwork(networkKey(), System.currentTimeMillis());
                l.setMemory(netMemory); // starts with the pings this network allowed before (2.15.0)
                lines.put(relay, l);
                l.setInterest(in.claims, in.watches);
                lineSigs.put(relay, in.sig.toString());
                l.start();
            } else if (!in.sig.toString().equals(lineSigs.get(relay))) {
                l.setInterest(in.claims, in.watches);
                lineSigs.put(relay, in.sig.toString());
            }
        }
        lineList = new ArrayList<>(lines.values());
        if (!want.isEmpty() || !covering.isEmpty()) emit("lineChanged", "lines", String.valueOf(want.size()));
    }

    // ----------------------------------------------------------------- checking the mailbox now and then (2.5.9)
    //
    // With Live notifications off, nothing listens while the app is closed. Background checks (MailCheckJob) open the
    // lines for a few seconds about every half hour, when Android lets the app run: the relay hands over whatever
    // letters wait for this phone, they're merged in the background as with Live notifications (notifications
    // included), the answers go back, and the lines close again. No permanent notification, but nothing is instant.

    private volatile boolean checking;
    static final long CHECK_QUIET_MS = 3000;

    /** Whether a background check could fetch anything: paired, internet sync on, and a relay for some partner. */
    public boolean canCheckMail() {
        if (!isPaired() || !remoteOn()) return false;
        for (String peer : peers()) if (!relaysFor(peer, peerInfo(peer)).isEmpty()) return true;
        return false;
    }

    /**
     * Open the lines, take the letters waiting at the relay, answer them, and close the lines again (unless the app
     * was opened or Live notifications started meanwhile). At most maxMs; never on the UI thread. Returns how many
     * lines were reached.
     */
    public int checkMail(long maxMs) {
        long end = System.currentTimeMillis() + maxMs;
        List<RelayLine> ls;
        synchronized (this) {
            if (foreground || background || checking || !canCheckMail()) return 0;
            checking = true;
            note(LineDiary.Kind.CHECKS);
            updateLines();
            ls = new ArrayList<>(lines.values());
        }
        int reached = 0;
        try {
            if (ls.isEmpty()) return 0;
            // Connected (or given up on), then quiet for a moment: the relay hands kept letters over at once.
            while (System.currentTimeMillis() < end) {
                boolean all = true;
                for (RelayLine l : ls) if (!l.isConnected()) all = false;
                if (all) break;
                Thread.sleep(250);
            }
            for (RelayLine l : ls) if (l.isConnected()) reached++;
            if (reached == 0) return 0;
            while (System.currentTimeMillis() < end) {
                long last = 0;
                for (RelayLine l : ls) last = Math.max(last, l.lastHeard());
                if (System.currentTimeMillis() - last >= CHECK_QUIET_MS) break;
                Thread.sleep(250);
            }
            // The letters are merged and answered on the letter thread: wait for it to finish them.
            java.util.concurrent.Future<?> f = letterWork.submit(() -> { });
            f.get(Math.max(1, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            Thread.sleep(1000); // acknowledgements and answers on their way out
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | RuntimeException e) {
            Log.w(TAG, "mail check: " + e.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                checking = false;
                if (!foreground && !background && holdUntil <= System.currentTimeMillis() && (punchThread == null || !punchThread.isAlive())) closeLines();
            }
        }
        return reached;
    }

    private volatile long holdUntil;

    /**
     * Home-screen widgets (2.5.11): with the app closed, open the lines to the relay computer for ms (longer if asked
     * again meanwhile), so a click or a finished task goes out as a letter at once. Blocks until then: call it on a
     * thread of its own. Nothing to do while the app is open or Live notifications listen (the lines are open).
     */
    public void holdLines(long ms) {
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (foreground || background || !canCheckMail()) return;
            boolean held = holdUntil > now;
            holdUntil = Math.max(holdUntil, now + ms);
            if (held) return; // the thread that opened them keeps them open until the new time
            updateLines();
        }
        try {
            while (true) {
                long left = holdUntil - System.currentTimeMillis();
                if (left <= 0) break;
                Thread.sleep(Math.min(left, 1000));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                // (Unless a new tap just asked for more time: its own thread holds them then.)
                if (holdUntil <= System.currentTimeMillis() && !foreground && !background && !checking && (punchThread == null || !punchThread.isAlive())) closeLines();
            }
        }
    }

    private synchronized void closeLines() {
        redeliverTries.clear();
        for (RelayLine l : lines.values()) l.close();
        lines.clear();
        lineList = Collections.emptyList();
        lineSigs.clear();
        myInboxes = new HashMap<>();
        theirInboxes = new HashMap<>();
        lineRelays = new HashMap<>();
    }

    /** The connected lines a partner's letters can go through, those where the partner is connected first. */
    private List<RelayLine> linesFor(String peer, boolean onlyWherePresent) {
        List<String> rs = lineRelays.get(peer);
        List<RelayLine> out = new ArrayList<>();
        if (rs == null) return out;
        String theirs = theirInbox(peer);
        synchronized (this) {
            for (String r : rs) {
                RelayLine l = lines.get(r);
                if (l == null || !l.isConnected()) continue;
                boolean here = theirs != null && l.isPresent(theirs);
                if (here) out.add(0, l); else if (!onlyWherePresent) out.add(l);
            }
        }
        return out;
    }

    private String theirInbox(String peer) {
        for (Map.Entry<String, String> e : theirInboxes.entrySet()) if (e.getValue().equals(peer)) return e.getKey();
        return null;
    }

    /** The partner's phone is connected to a relay this phone is connected to, right now. */
    private boolean partnerOnLine(String peer) { return !linesFor(peer, true).isEmpty(); }

    /**
     * Letters reach this partner: a line is up, and the partner is on it now or has sent letters before (then a letter
     * waits at the relay for their phone). Meeting slots on the clock aren't needed for them then.
     */
    private boolean covered(String peer) {
        List<RelayLine> ls = linesFor(peer, false);
        if (ls.isEmpty()) return false;
        if (partnerOnLine(peer) || peerPrefs(peer).getLong("mailInSeq", 0) > 0) return true;
        // Their phone was on one of these relays before (2.5.8): it reads letters, and the relay knows its inbox, so a
        // letter waits there for it. Before, that took a letter from them first, which never came when both phones
        // already held the same: a sync to their closed app then went nowhere.
        String seen = peerPrefs(peer).getString("lineSeen", "");
        for (RelayLine l : ls) if (seenOn(seen, l.name)) return true;
        return false;
    }

    private static boolean seenOn(String seen, String relay) { return ("\n" + seen + "\n").contains("\n" + relay + "\n"); }

    /** The partner's phone is on this relay now: remember it (see covered). */
    private void markSeen(String peer, String relay) {
        SharedPreferences p = peerPrefs(peer);
        String seen = p.getString("lineSeen", "");
        if (seenOn(seen, relay) || !isPeer(peer)) return;
        List<String> keep = new ArrayList<>();
        for (String r : seen.split("\n")) if (!r.isEmpty() && keep.size() < 2 * RemoteLink.MAX_RELAYS) keep.add(r);
        keep.add(relay);
        p.edit().putString("lineSeen", android.text.TextUtils.join("\n", keep)).apply();
    }

    private boolean allCovered() {
        List<String> ids = peers();
        if (ids.isEmpty()) return false;
        for (String id : ids) if (!covered(id)) return false;
        return true;
    }

    /** The next number for a letter to this partner: never smaller than one before, even after the app was reinstalled. */
    private synchronized long nextSeq(String peer) {
        SharedPreferences p = peerPrefs(peer);
        long n = Math.max(p.getLong("mailOutSeq", 0) + 1, System.currentTimeMillis());
        p.edit().putLong("mailOutSeq", n).apply();
        return n;
    }

    /**
     * Seal a letter for the partner and give it to the relay(s). Slot 0 letters go only where the partner is connected
     * now and are never kept. Returns the relay's answer (RelayLine.NOW and/or KEPT), or -1 when no relay took it.
     */
    private int postLetter(String peer, byte kind, int slot, String payload) {
        List<RelayLine> ls = linesFor(peer, slot == Mailbox.SLOT_NOW);
        String me = myIdFor(peer);
        if (ls.isEmpty() || me.isEmpty()) return -1;
        byte[] key;
        synchronized (this) { key = loadKey(peer); }
        if (key == null) return -1;
        int best = -1;
        try {
            byte[] inbox = Mailbox.inbox(Mailbox.claim(key, peer));
            byte[] pass = Mailbox.postPass(key, peer);
            byte[] blob = Mailbox.seal(key, inbox, slot, new Mailbox.Letter(kind, nextSeq(peer), System.currentTimeMillis(), me, peer, payload), random);
            if (blob.length > MAX_LETTER) return -1;
            for (RelayLine l : ls) {
                // A line quiet for a while may be gone without a word (mobile data): a quick ping first, and a new
                // connection if no answer comes, instead of waiting 20 seconds for the letter's answer (2.20.5).
                long conn0 = l.connection();
                if (!l.alive(PROBE_QUIET_MS, PROBE_WAIT_MS) && !l.awaitNewConnection(conn0, RECONNECT_WAIT_MS)) continue;
                for (int attempt = 0; attempt < 2; attempt++) {
                    long conn = l.connection();
                    try {
                        int st = l.post(inbox, pass, slot != Mailbox.SLOT_NOW, slot, blob, POST_WAIT_MS);
                        if (st > 0) best = Math.max(best, 0) | st;
                        long now = System.currentTimeMillis();
                        diary.add(LineDiary.Kind.OUT, 1, now);
                        diary.add(LineDiary.Kind.BYTES_OUT, blob.length, now);
                        break;
                    } catch (IOException e) {
                        Log.w(TAG, "letter not posted: " + e.getMessage());
                        // The connection was dead though it looked open (the line starts over by itself): once more on
                        // the fresh one, instead of leaving the letter for the next sync (2.5.15).
                        // Wait for a new connection: the dead one still looks open for a moment (2.20.4: the retry used
                        // to go straight back onto it, so a sync on mobile data whose connection a carrier had dropped
                        // failed both times).
                        if (attempt > 0 || !l.awaitNewConnection(conn, RECONNECT_WAIT_MS)) break;
                    }
                }
            }
        } catch (java.security.GeneralSecurityException e) {
            Log.w(TAG, "letter not sealed: " + e.getClass().getSimpleName());
        } finally {
            SyncCrypto.wipe(key);
        }
        return best;
    }

    // ----------------------------------------------------------------- location sharing (2.11)

    private static final int LOCATION_LAN_MS = 2_500;

    /**
     * Ask a partner's phone where it is. On the same Wi-Fi straight to it; otherwise as a relay letter that is never
     * kept (it reaches the partner only if their phone is on the line now). The answer comes as a "location" event
     * { peer, json, via }; "away" when the partner's phone can't be reached now. Whether to answer is the partner's
     * phone's own decision (its own sharing switch); nothing here can make it answer.
     */
    public boolean askLocation(final String peer, final String json) {
        if (json == null || json.length() > SyncProtocol.MAX_LOCATION_JSON) return false;
        final byte[] key;
        final InetAddress addr;
        final int port;
        synchronized (this) {
            if (!isPeer(peer)) return false;
            key = loadKey(peer);
            SharedPreferences p = peerPrefs(peer);
            addr = lanAddress(p.getString("peerHost", ""));
            port = p.getInt("peerPort", DEFAULT_PORT);
        }
        if (key == null) return false;
        locIo.execute(() -> {
            try {
                if (addr != null && !remoteTestMode) {
                    try (Socket s = connect(addr, port, LOCATION_LAN_MS * 2, LOCATION_LAN_MS)) {
                        byte[] k = useFresh(peer, false) ? SyncProtocol.freshKey(s.getInputStream(), s.getOutputStream(), key, random) : key;
                        String answer;
                        try { answer = SyncProtocol.location(s.getInputStream(), s.getOutputStream(), k, json, random); }
                        finally { if (k != key) SyncCrypto.wipe(k); }
                        emit("location", "peer", peer, "json", answer, "via", "wifi");
                        return;
                    } catch (Exception e) {
                        Log.w(TAG, "location over wifi failed: " + e.getClass().getSimpleName());
                    }
                }
                int st = covered(peer) ? postLetter(peer, Mailbox.LOCATION, Mailbox.SLOT_NOW, json) : -1;
                if (st <= 0 || (st & RelayLine.NOW) == 0) emit("location", "peer", peer, "json", "{\"away\":1}", "via", st > 0 ? "relay" : "none");
            } finally {
                SyncCrypto.wipe(key);
            }
        });
        return true;
    }

    /** Send a location answer to a partner who is looking (a newer fix): through the relay, never kept. */
    public void pushLocation(final String peer, final String json) {
        if (json == null || json.length() > SyncProtocol.MAX_LOCATION_JSON || !isPeer(peer)) return;
        locIo.execute(() -> { if (covered(peer)) postLetter(peer, Mailbox.LOCATION, Mailbox.SLOT_NOW, json); });
    }

    /** A location letter: a question (answered with a letter back) or an answer (told to the page). */
    private void takeLocationLetter(String peer, String payload) {
        if (payload == null || payload.length() > SyncProtocol.MAX_LOCATION_JSON) return;
        boolean ask;
        try { ask = new JSONObject(payload).optInt("ask", 0) == 1; } catch (JSONException e) { return; }
        if (ask) {
            String answer = listener.onLocationAsk(peer, payload);
            if (answer != null) postLetter(peer, Mailbox.LOCATION, Mailbox.SLOT_NOW, answer);
        } else {
            emit("location", "peer", peer, "json", payload, "via", "relay");
        }
    }

    /** syncNow's way through the relay: true when the letter is on its way (and the page was told). */
    private boolean syncByLetter(String peer, String payloadJson) {
        if (!covered(peer)) return false;
        String h = contentHash(payloadJson);
        long now = System.currentTimeMillis();
        if (h != null && h.equals(heardHash.get(peer))) {
            // Both phones hold the same already (the partner's last letter said so).
            emit("syncResult", "peer", peer, "ok", "true", "via", "relay", "same", "1");
            return true;
        }
        Long at = sentHashAt.get(peer);
        if (h != null && h.equals(sentHash.get(peer)) && at != null && now - at < 10 * 60_000) {
            emit("syncResult", "peer", peer, "ok", "true", "via", "relay", "queued", partnerOnLine(peer) ? "0" : "1");
            return true;
        }
        int st = postLetter(peer, Mailbox.SYNC, Mailbox.SLOT_SYNC, payloadJson);
        if (st <= 0) return false;
        if (h != null) { sentHash.put(peer, h); sentHashAt.put(peer, now); }
        lastRoutes.put(peer, "relay");
        lastActiveAt = now;
        emit("syncResult", "peer", peer, "ok", "true", "via", "relay", "queued", (st & RelayLine.NOW) != 0 ? "0" : "1");
        return true;
    }

    private PowerManager.WakeLock awake(String tag, long ms) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PupTracker:" + tag);
            wl.setReferenceCounted(false);
            wl.acquire(ms);
            return wl;
        } catch (RuntimeException e) { return null; }
    }

    private static void release(PowerManager.WakeLock wl) { if (wl != null) try { if (wl.isHeld()) wl.release(); } catch (RuntimeException ignored) { } }

    private final RelayLine.Handler lineHandler = new RelayLine.Handler() {
        @Override public void onState(RelayLine line, boolean connected, String problem) {
            emit("lineChanged", "relay", line.name, "ok", connected ? "true" : "false", "problem", problem);
            if (connected) note(LineDiary.Kind.CONNECTS);
            if (connected && line.name.equals(relayAdminRelay())) {
                synchronized (LanSync.this) { if (namesTooOld) { namesTooOld = false; namesSent = ""; } }
                sendRelayNames();
            }
            if (connected) {
                try { letterWork.execute(LanSync.this::sendAllWaiting); } catch (RuntimeException ignored) { }
                sendWaitingFilesSoon();
            }
        }

        @Override public void onPresence(RelayLine line, String inboxHex, boolean present) {
            final String peer = theirInboxes.get(inboxHex);
            if (peer == null) return;
            emit("lineChanged", "peer", peer, "online", present ? "1" : "0");
            if (present) {
                markSeen(peer, line.name);
                try { letterWork.execute(() -> { ringIfWaiting(peer); sendPlacesByLetter(peer); }); } catch (RuntimeException ignored) { }
            }
        }

        @Override public void onPing(RelayLine line) { note(LineDiary.Kind.PINGS); lineHeard(); }

        @Override public void onDiedInSilence(RelayLine line) { note(LineDiary.Kind.SILENT); }

        @Override public void onAlsoAt(RelayLine line, List<InetSocketAddress> where) { heardAlsoAt(line.name, where); }

        @Override public void onLetter(final RelayLine line, final String inboxHex, final byte[] id, final int slot, final byte[] blob) {
            final PowerManager.WakeLock wl = awake("line", 60_000);
            try {
                letterWork.execute(() -> {
                    try { takeLetter(line, inboxHex, id, slot, blob); }
                    catch (RuntimeException e) { Log.w(TAG, "letter failed: " + e.getClass().getSimpleName()); }
                    finally { release(wl); }
                });
            } catch (RuntimeException e) { release(wl); }
        }
    };

    /** A letter arrived (on the letter thread). Checked, then merged, answered or acted on. */
    private void takeLetter(RelayLine line, String inboxHex, byte[] id, int slot, byte[] blob) {
        String peer = myInboxes.get(inboxHex);
        if (peer == null) return;
        long arrived = System.currentTimeMillis();
        diary.add(LineDiary.Kind.IN, 1, arrived);
        diary.add(LineDiary.Kind.BYTES_IN, blob.length, arrived);
        boolean kept = slot != Mailbox.SLOT_NOW;
        byte[] key;
        synchronized (this) { key = loadKey(peer); }
        if (key == null) return;
        Mailbox.Letter l;
        try {
            l = Mailbox.open(key, RelayLine.unhex(inboxHex), slot, blob);
        } catch (java.security.GeneralSecurityException e) {
            if (kept) line.ack(id); // not sealed by the partner: nothing to keep it for
            return;
        } finally {
            SyncCrypto.wipe(key);
        }
        if (!peer.equals(l.from) || !myIdFor(peer).equals(l.to)) { if (kept) line.ack(id); return; }
        lastActiveAt = System.currentTimeMillis();
        if (!kept) {
            if (Math.abs(System.currentTimeMillis() - l.at) > LETTER_FRESH_MS || recentNow.put(peer + "|" + l.seq, l.at) != null) return;
            if (recentNow.size() > 64) recentNow.clear();
            if (l.kind == Mailbox.TEST) postLetter(peer, Mailbox.TEST_BACK, Mailbox.SLOT_NOW, "");
            else if (l.kind == Mailbox.TEST_BACK) { LinkedBlockingQueue<Boolean> q = testAnswers.get(peer); if (q != null) q.offer(true); }
            else if (l.kind == Mailbox.MEET) meetNow(peer);
            else if (l.kind == Mailbox.PLACES) { storePeerInfo(peer, l.payload, false); sendPlacesByLetter(peer); }
            else if (l.kind == Mailbox.LOCATION) takeLocationLetter(peer, l.payload);
            return;
        }
        if (l.kind == Mailbox.FILE) { takeFileLetter(peer, l.payload); line.ack(id); return; }
        SharedPreferences p = peerPrefs(peer);
        if (l.seq <= p.getLong("mailInSeq", 0) || (l.kind != Mailbox.SYNC && l.kind != Mailbox.REPLY)) { line.ack(id); return; }
        String reply;
        try {
            synchronized (mergeLock) { reply = listener.mergeFromPartner(peer, l.payload); }
        } catch (Exception e) {
            // Not taken (the app was still starting, say): the relay keeps it. Ask for it again in a little while instead
            // of at the next reconnection, which could be hours away (2.5.8).
            Log.w(TAG, "letter not merged: " + e.getClass().getSimpleName());
            letterMissed = true;
            // A few times only, further apart each time: a letter that can't be taken for good (until the app is
            // opened) mustn't be fetched again and again over mobile data. Opening the app starts over (onForeground).
            int n;
            synchronized (redeliverTries) { Integer was = redeliverTries.get(line); n = was == null ? 1 : was + 1; redeliverTries.put(line, n); }
            if (n <= 3) redeliverLater(line, REDELIVER_MS * n);
            return;
        }
        p.edit().putLong("mailInSeq", l.seq).putLong("lastSync", System.currentTimeMillis()).apply();
        line.ack(id);
        redeliverTries.remove(line);
        lastRoutes.put(peer, "relay");
        String theirs = contentHash(l.payload);
        if (theirs != null) heardHash.put(peer, theirs);
        if (reply == null || reply.indexOf("\"format\"") < 0) return; // the page couldn't read it: nothing to answer
        learnMyId(peer, reply);
        if (l.kind != Mailbox.SYNC) { emit("lineChanged", "peer", peer, "synced", "1"); return; }
        String ours = contentHash(reply);
        if (ours != null && ours.equals(theirs)) return; // nothing new on this side
        if (postLetter(peer, Mailbox.REPLY, Mailbox.SLOT_REPLY, reply) > 0 && ours != null) { sentHash.put(peer, ours); sentHashAt.put(peer, System.currentTimeMillis()); }
    }

    private static final long REDELIVER_MS = 45_000;
    private static final long POST_WAIT_MS = 20_000;     // the relay answers a letter within a second or two
    static long PROBE_QUIET_MS = 60_000;   // a line quiet this long gets a quick ping before a letter (2.20.5)
    static long PROBE_WAIT_MS = 6_000;     // a mobile radio waking up takes a second or two
    private static final long RECONNECT_WAIT_MS = 20_000;     // mobile data can take a while to connect again (2.20.4)
    private volatile boolean letterMissed; // a letter couldn't be taken: the relay still keeps it
    private final Map<RelayLine, Integer> redeliverTries = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<RelayLine> redelivering = Collections.synchronizedSet(new java.util.HashSet<RelayLine>());

    /** Ask the relay for the letters it keeps for this line once more, after ms (once at a time per line). */
    private void redeliverLater(final RelayLine line, final long ms) {
        if (!redelivering.add(line)) return;
        Thread t = new Thread(() -> {
            try { Thread.sleep(ms); letterMissed = false; line.redeliver(); }
            catch (InterruptedException ignored) { }
            finally { redelivering.remove(line); }
        }, "pup-relay-redeliver");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Tell a partner whose phone is on the line now where this phone is and the keys of its relays (2.7), when that
     * changed or wasn't told for a while. Partners who only ever meet through the relay learn a relay's key this way
     * (sealed with their pairing key like every letter). Older phones ignore the letter. On the letter thread.
     */
    private void sendPlacesByLetter(String peer) {
        if (!lettersAllowed() || !remoteOn() || !partnerOnLine(peer) || !needInfoSend(peer)) return;
        int st = postLetter(peer, Mailbox.PLACES, Mailbox.SLOT_NOW, RemoteLink.format(myInfoFor(peer)));
        if (st > 0 && (st & RelayLine.NOW) != 0) markInfoSent(peer);
    }

    /** Work waits for a partner whose phone is on the line now: start a meeting on both phones. */
    private void ringIfWaiting(String peer) {
        sendWaitingByLetter(peer);
        boolean waiting;
        synchronized (remoteLock) { waiting = pending.containsKey(peer); }
        if (waiting) ring(peer);
    }

    /**
     * A sync that was queued for a meeting (the line wasn't up yet, say) goes as a letter as soon as letters reach the
     * partner, instead of waiting for a meeting; photos, recordings and tests still need one.
     */
    private void sendWaitingByLetter(String peer) {
        String payload;
        synchronized (remoteLock) { Work w = pending.get(peer); payload = w == null ? null : w.payload; }
        if (payload == null || !lettersAllowed() || !covered(peer)) return;
        if (!syncByLetter(peer, payload)) return;
        synchronized (remoteLock) {
            Work w = pending.get(peer);
            if (w != null && w.payload == payload) w.payload = null;
            if (w != null && w.done()) pending.remove(peer);
        }
    }

    /** A line just came up: whatever waits for the partners it reaches goes now. */
    private void sendAllWaiting() {
        List<String> ids;
        synchronized (remoteLock) { ids = new ArrayList<>(pending.keySet()); }
        for (String id : ids) ringIfWaiting(id);
    }

    // ----------------------------------------------------------------- proof files by letter (2.24.7)

    /** Files waiting to go out: [{p: partner, id, at}] in prefs, so they still go after the app was closed. */
    private static final String FILES_OUT = "filesOut";
    private static final int MAX_FILES_OUT = 60;
    private static final long FILE_OUT_MS = 7L * 24 * 3600 * 1000;
    /** A partner can't fill this phone: files beyond this many aren't taken (the app lets go of old ones). */
    private static final int MAX_PROOF_FILES = 1000;
    private final ExecutorService fileWork = Executors.newSingleThreadExecutor();
    private final Object filesOutLock = new Object();

    /**
     * Send a hand-in's photos and recording to the partner who checks it, as sealed letters the relay keeps until
     * their phone collects them. Without a relay line now, they wait here and go when one comes up (for a week).
     */
    public boolean sendProofFiles(String peer, List<String> ids) {
        if (!isPeer(peer) || ids.isEmpty()) return false;
        ProofFiles files = proofFiles(ctx);
        synchronized (filesOutLock) {
            JSONArray q = filesOut();
            long now = System.currentTimeMillis();
            for (String id : ids) {
                if (!ProofFiles.validId(id) || !files.has(id)) continue;
                boolean there = false;
                for (int i = 0; i < q.length(); i++) { JSONObject o = q.optJSONObject(i); if (o != null && peer.equals(o.optString("p")) && id.equals(o.optString("id"))) there = true; }
                if (there) continue;
                try { q.put(new JSONObject().put("p", peer).put("id", id).put("at", now)); } catch (JSONException ignored) { }
            }
            while (q.length() > MAX_FILES_OUT) q.remove(0);
            prefs().edit().putString(FILES_OUT, q.toString()).apply();
        }
        sendWaitingFilesSoon();
        return true;
    }

    private JSONArray filesOut() {
        try { return new JSONArray(prefs().getString(FILES_OUT, "[]")); } catch (JSONException e) { return new JSONArray(); }
    }

    private void sendWaitingFilesSoon() {
        try { fileWork.execute(this::sendWaitingFiles); } catch (RuntimeException ignored) { }
    }

    /** One pass over the waiting files: each goes out if a line to that partner's relay is up. */
    private void sendWaitingFiles() {
        JSONArray q;
        synchronized (filesOutLock) { q = filesOut(); }
        if (q.length() == 0) return;
        ProofFiles files = proofFiles(ctx);
        long now = System.currentTimeMillis();
        java.util.Set<String> done = new java.util.HashSet<>();
        for (int i = 0; i < q.length(); i++) {
            JSONObject o = q.optJSONObject(i);
            if (o == null) continue;
            String peer = o.optString("p"), id = o.optString("id");
            String key = peer + "|" + id;
            if (!isPeer(peer) || !ProofFiles.validId(id) || !files.has(id) || now - o.optLong("at") > FILE_OUT_MS) { done.add(key); continue; }
            if (linesFor(peer, false).isEmpty()) continue; // no relay line now: when one comes up
            byte[] data = files.read(id);
            if (data == null || !ProofFiles.looksRight(id, data)) { done.add(key); continue; }
            int slot;
            synchronized (this) {
                SharedPreferences pp = peerPrefs(peer);
                int n = pp.getInt("fileSlot", 0);
                slot = Mailbox.SLOT_FILE_FIRST + ((n % Mailbox.FILE_SLOTS) + Mailbox.FILE_SLOTS) % Mailbox.FILE_SLOTS;
                pp.edit().putInt("fileSlot", (n + 1) % Mailbox.FILE_SLOTS).apply();
            }
            int st = postLetter(peer, Mailbox.FILE, slot, Mailbox.fileLetter(id, data));
            if (st > 0) done.add(key); // kept at the relay, or handed to their phone right now
            if (com.puptracker.app.BuildConfig.DEBUG) Log.d(TAG, "proof file by letter: " + (st > 0 ? "sent" : "not now") + " (" + data.length + " bytes, slot " + slot + ")");
        }
        if (done.isEmpty()) return;
        synchronized (filesOutLock) {
            JSONArray now2 = filesOut(), keep = new JSONArray();
            for (int i = 0; i < now2.length(); i++) {
                JSONObject o = now2.optJSONObject(i);
                if (o != null && !done.contains(o.optString("p") + "|" + o.optString("id"))) keep.put(o);
            }
            prefs().edit().putString(FILES_OUT, keep.toString()).apply();
        }
    }

    /** A photo or recording from the partner. Never replaces a file this phone already has (the proof stays as it came). */
    private void takeFileLetter(String peer, String text) {
        Object[] f = Mailbox.readFileLetter(text);
        if (f == null) return;
        String id = (String) f[0];
        ProofFiles files = proofFiles(ctx);
        if (files.has(id) || files.list().size() >= MAX_PROOF_FILES) return;
        try { files.write(id, (byte[]) f[1]); }
        catch (IOException e) { Log.w(TAG, "proof file not saved: " + e.getClass().getSimpleName()); return; }
        emit("mediaArrived", "peer", peer, "id", id);
    }

    private void ring(String peer) {
        long now = System.currentTimeMillis();
        Long last = lastRing.get(peer);
        if (last != null && now - last < RING_EVERY_MS) return;
        if (!partnerOnLine(peer)) return;
        lastRing.put(peer, now);
        int st = postLetter(peer, Mailbox.MEET, Mailbox.SLOT_NOW, "");
        if (st > 0 && (st & RelayLine.NOW) != 0) meetNow(peer);
    }

    /** Meet the partner right now (they were asked at the same moment): photos and recordings, or a test. */
    private void meetNow(final String peer) {
        Thread t = new Thread(() -> {
            PowerManager.WakeLock wl = awake("meet", WINDOW_OPEN_MS + 45_000);
            try { runWindow(peer, System.currentTimeMillis() + WINDOW_OPEN_MS, true); }
            catch (RuntimeException e) { Log.w(TAG, "meeting failed: " + e.getClass().getSimpleName()); }
            finally { release(wl); }
        }, "pup-sync-meet");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Check lines that have been quiet a while (after the phone slept), or all of them (moved networks). A line that
     * missed the relay's ping and then doesn't answer was dropped in silence by the network: it asks for pings more
     * often from then on (RelayLine.diedInSilence), until the next change of network.
     */
    /** Another network became the default: every line connects again over it, starting with the usual pings (2.5.15). */
    private void moveLines() {
        List<RelayLine> ls;
        synchronized (this) { ls = new ArrayList<>(lines.values()); }
        RelayTransport.reset(); // a new network may let the plain way through again (2.8)
        for (RelayLine l : ls) { l.resetPing(); l.reconnect(); }
    }

    private void kickLines(boolean all) {
        List<RelayLine> ls;
        synchronized (this) { ls = new ArrayList<>(lines.values()); }
        long now = System.currentTimeMillis();
        for (RelayLine l : ls) {
            if (all) l.kick(false); // same network, new addresses: what it taught about pings still holds (2.15.0)
            else if (!l.isConnected()) l.kick(false);
            else if (now - l.lastHeard() > l.pingMinutes() * 60_000L + 60_000) l.kick(true);
        }
    }

    /** Test through the relay: a letter there and back. Null when the partner isn't on a line now. */
    private Boolean testByLetter(String peer) {
        if (!partnerOnLine(peer)) return null;
        LinkedBlockingQueue<Boolean> q = new LinkedBlockingQueue<>();
        testAnswers.put(peer, q);
        try {
            if (postLetter(peer, Mailbox.TEST, Mailbox.SLOT_NOW, "") <= 0) return null;
            return q.poll(15, TimeUnit.SECONDS) != null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            testAnswers.remove(peer, q);
        }
    }

    private JSONArray lineStatus() throws JSONException {
        JSONArray a = new JSONArray();
        synchronized (this) {
            for (RelayLine l : lines.values()) {
                JSONObject o = new JSONObject();
                o.put("relay", l.name); o.put("connected", l.isConnected()); o.put("problem", l.problem());
                a.put(o);
            }
        }
        return a;
    }

    // ----------------------------------------------------------------- remote pairing (see RemotePair)

    /** Start a remote pairing: returns { invite, expiresAt } to send by any messenger, or { error }. */
    public synchronized String createInvite(String infoJson, String endpoint) {
        JSONObject r = new JSONObject();
        try {
            if (peers().size() >= MAX_PEERS) { r.put("error", "You're paired with " + MAX_PEERS + " partners, the most this app allows. Unlink one first."); return r.toString(); }
            if (parsePeer(infoJson) == null) { r.put("error", "Invalid device info."); return r.toString(); }
            String ep = endpoint == null ? "" : endpoint.trim();
            if (!ep.isEmpty() && RemoteLink.parseEndpoint(ep, DEFAULT_PORT) == null) { r.put("error", "Use a public address like 203.0.113.5:47391 or home.example.net:47391, or leave it empty."); return r.toString(); }
            prefs().edit().putString("myEndpoint", ep).apply();
            stopNearbyLocked();
            joining = null;
            joinReply = null;
            myInfoJson = infoJson;
            if (!ensureServer()) { r.put("error", "Couldn't open a connection on this phone."); return r.toString(); }
            RemoteLink.Info mine = myInfoFor(null);
            if (mine.isEmpty()) {
                if (activePairingCode() == null) stopServer();
                r.put("error", !myRelays().isEmpty()
                        ? "This phone's relay computer belongs to " + relayOwnerName(myRelays().get(0)) + ", who hasn't allowed using it to pair with others (Settings → Stay in sync when apart, on their phone). Ask them to allow it, ask your new partner to make the invite instead, or pair on the same Wi-Fi or a phone hotspot."
                        : "This phone has no internet address your partner could reach (no IPv6 on this network). Add a relay computer below, ask your partner to make the invite instead, try another network, or pair on the same Wi-Fi or a phone hotspot.");
                return r.toString();
            }
            invite = RemotePair.Invite.create(RemoteLink.format(mine), System.currentTimeMillis(), random);
            clearTrace();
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
        stopNearbyLocked();
        invite = null;
        inviteReplyInfo = null;
        joining = null;
        joinReply = null;
        if (pendingSas != null) sasAnswer.offer(false);
        stopPairThread();
        if (!isPaired() && activePairingCode() == null) stopServer();
    }

    /**
     * A pairing from far away is open on this phone: its invite waits for the partner, or it's joining theirs. Android
     * freezes an app soon after the person switches to their messenger, and a frozen phone can't answer its partner
     * (2.5.4), so the app keeps itself awake with a notification while this is true (see LiveService).
     */
    /** Note one step of a pairing from far away for the person to see ("Details"). The same step again only counts up. */
    private void trace(String text) {
        String time = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
        synchronized (pairTrace) {
            Object[] last = pairTrace.peekLast();
            if (last != null && last[1].equals(text)) { last[0] = time; last[2] = (Integer) last[2] + 1; }
            else {
                pairTrace.addLast(new Object[]{time, text, 1});
                while (pairTrace.size() > 6) pairTrace.removeFirst();
            }
        }
        emit("pairTrace", "text", text);
    }

    private JSONArray traceJson() {
        JSONArray a = new JSONArray();
        synchronized (pairTrace) {
            for (Object[] t : pairTrace) a.put(t[0] + "  " + t[1] + ((Integer) t[2] > 1 ? " (×" + t[2] + ")" : ""));
        }
        return a;
    }

    private void clearTrace() { synchronized (pairTrace) { pairTrace.clear(); } }

    public synchronized boolean farPairingActive() {
        if (activeInvite() != null && !inviteNearby) return true;
        RemotePair.Invite j = joining;
        return j != null && nearbyJoin == null && !j.expired(System.currentTimeMillis());
    }

    private RemotePair.Invite activeInvite() {
        RemotePair.Invite i = invite;
        if (i == null) return null;
        if (i.expired(System.currentTimeMillis()) || inviteAttempts >= RemotePair.MAX_ATTEMPTS) { invite = null; return null; }
        return i;
    }

    /** The partner's phone couldn't reach this one directly and sent its addresses back: both now try to meet. */
    /** Whether {@code text} holds a reply to this phone's open invite (signed with its secret), so it can be used as is. */
    public boolean isReplyToMyInvite(String text) {
        RemotePair.Invite inv = activeInvite();
        return inv != null && inviteReplyInfo == null && RemotePair.decodeReply(inv, text) != null;
    }

    public String useInviteReply(String text) {
        RemotePair.Invite inv = activeInvite();
        if (inv == null) return "There's no invite waiting. Make a new one.";
        String info = RemotePair.decodeReply(inv, text);
        if (info == null) return "That isn't a reply to this invite. Paste the whole message your partner sent back.";
        RemoteLink.Info i = RemoteLink.parse(info, remoteTestMode);
        if (i == null || i.isEmpty()) return "That reply has no address in it. Ask your partner to try again.";
        inviteReplyInfo = info;
        trace("Got their reply: trying their phone directly too");
        startPairThread();
        emit("remotePairState", "stage", "meeting");
        return "";
    }

    /** Join a partner's invite. Returns an error message, or "" when it started (events follow). */
    /** Whether {@code text} holds this phone's own invite, or the one it's already joining (so it isn't offered again). */
    public synchronized boolean isOwnInvite(String text) {
        RemotePair.Invite inv = RemotePair.decodeInvite(text);
        return inv != null && ((invite != null && invite.sameAs(inv)) || (joining != null && joining.sameAs(inv)));
    }

    public String joinInvite(String text, String infoJson) {
        final RemotePair.Invite inv = RemotePair.decodeInvite(text);
        synchronized (this) {
            if (peers().size() >= MAX_PEERS) return "You're paired with " + MAX_PEERS + " partners, the most this app allows. Unlink one first.";
            if (parsePeer(infoJson) == null) return "Invalid device info.";
            if (inv == null) return "That isn't a Pup Tracker invite. Paste the whole message your partner sent.";
            if (inv.expired(System.currentTimeMillis())) return "That invite has expired. Ask your partner for a new one.";
            if (RemoteLink.parse(inv.info, remoteTestMode) == null) return "That invite couldn't be read. Ask your partner for a new one.";
            if (invite != null && invite.sameAs(inv)) return "That's this phone's own invite. Send it to your partner instead.";
            if (joining != null && joining.sameAs(inv)) return "";
            stopNearbyLocked();
            invite = null;
            inviteReplyInfo = null;
            myInfoJson = infoJson;
            joining = inv;
            joinReply = null;
            clearTrace();
        }
        io.execute(() -> joinFirstTry(inv));
        return "";
    }

    private void joinFirstTry(RemotePair.Invite inv) {
        emit("remotePairState", "stage", "connecting");
        if (tryJoinDirect(inv) || joining != inv) return;
        RemoteLink.Info host = RemoteLink.parse(inv.info, remoteTestMode);
        if (host != null && !host.relays.isEmpty()) {
            // The inviting phone goes to its relay every half minute: meet it there, no reply needed. A reply is
            // still offered as a second way (2.5.6): once the inviting phone has it, both phones also try to reach
            // each other directly at the same moments, the way pairing from afar worked before relays (1.11).
            try {
                RemoteLink.Info me = myInfoFor(null);
                joinReply = me.addrs.isEmpty() && me.endpoint.isEmpty() ? null : RemotePair.encodeReply(inv, RemoteLink.format(me)); // no address: nothing to try
            } catch (Exception e) { joinReply = null; }
            emit("remotePairState", "stage", "relay");
            startPairThread();
            return;
        }
        if (punchPairs(host).isEmpty() && myRelaysFor(null).isEmpty()) {
            joining = null;
            emit("pairResult", "ok", false, "error", "Couldn't reach your partner's phone, and this phone has no IPv6 address to meet it with. Try another network (many mobile networks have IPv6), add a relay computer, or pair on the same Wi-Fi or a phone hotspot.");
            return;
        }
        try {
            joinReply = RemotePair.encodeReply(inv, RemoteLink.format(myInfoFor(null)));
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
        if (forcedPunch()) return false; // debug: meet in a slot only
        List<InetSocketAddress> targets = directTargets(RemoteLink.parse(inv.info, remoteTestMode));
        if (!targets.isEmpty()) trace("Trying their phone directly (" + targets.size() + (targets.size() == 1 ? " address)" : " addresses)"));
        if (targets.isEmpty() || joining != inv) return joining != inv;
        // All addresses at once (2.5.7): one after another took up to 5 s each on networks that drop the attempts.
        Socket s = RemoteLink.connectFirst(targets, REMOTE_CONNECT_MS, c -> {
            try {
                c.setSoTimeout(15_000);
                RemoteLink.openInvite(c.getInputStream(), c.getOutputStream(), inv.secret, random);
                return true;
            } catch (Exception e) { return false; }
        });
        if (s == null) return joining != inv;
        try { return runJoin(Pipe.of(s), inv); } finally { closeQuietly(s); }
    }

    /** Joining phone's side of the exchange. True when finished (paired or stopped for good), false to keep trying. */
    private boolean runJoin(Pipe s, RemotePair.Invite inv) {
        sasShown = false;
        sasAnswer.clear(); // a stale answer from an earlier try must not count
        final boolean nearby = RemotePair.isNearby(inv);
        final Nearby nj = nearbyJoin;
        sasNearby = nearby;
        try {
            // Short until the number shows (a stalled connection mustn't hold up the next try for minutes), then long
            // enough for the people to compare it (sasConfirm.beforeNumber).
            s.setReadTimeout(PAIR_EXCHANGE_TIMEOUT_MS);
            pairPipe = s;
            emit("remotePairState", "stage", "connected");
            RemotePair.Result res = RemotePair.join(s.in(), s.out(), inv, myPairInfo(), sasConfirm, random);
            if (nj != null && nj.invite == inv) finishRemotePairing(res, true, nj.host.getHostAddress(), nj.port, nearby);
            else finishRemotePairing(res, true, null, DEFAULT_PORT, nearby);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (joining) failed: " + e.getClass().getSimpleName());
            remotePairFailed(e, false, nearby);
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
    private void hostInvite(Socket s, RemoteLink.Knock k, String lanHost) {
        RemotePair.Invite inv = activeInvite();
        if (inv == null || !pairingBusy.compareAndSet(false, true)) return;
        try {
            SyncProtocol.writeFrame(s.getOutputStream(), RemoteLink.inviteOk(inv.secret, k.nonce));
            runHostPairing(Pipe.of(s), inv, lanHost);
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (inviting) failed: " + e.getClass().getSimpleName());
        } finally {
            pairingBusy.set(false);
        }
    }

    private void runHostPairing(Pipe s, RemotePair.Invite inv, String lanHost) {
        inviteAttempts++;
        sasShown = false;
        sasAnswer.clear(); // a stale answer from an earlier try must not count
        final boolean nearby = RemotePair.isNearby(inv);
        sasNearby = nearby;
        try {
            // Short until the number shows (a stalled connection mustn't hold up the next try for minutes), then long
            // enough for the people to compare it (sasConfirm.beforeNumber).
            s.setReadTimeout(PAIR_EXCHANGE_TIMEOUT_MS);
            pairPipe = s;
            emit("remotePairState", "stage", "connected");
            RemotePair.Result res = RemotePair.host(s.in(), s.out(), inv, myPairInfo(), sasConfirm, random);
            finishRemotePairing(res, false, lanHost, DEFAULT_PORT, nearby);
        } catch (Exception e) {
            Log.w(TAG, "remote pairing (inviting) failed: " + e.getClass().getSimpleName());
            remotePairFailed(e, true, nearby);
        }
    }

    private String myPairInfo() throws JSONException {
        JSONObject o = new JSONObject(myInfoJson);
        o.put("net", RemoteLink.format(myInfoFor(null)));
        o.put("pairKeepalive", 1); // understands "still here" while the number shows (RemotePair.KEEPALIVE_FLAG)
        return o.toString();
    }

    // ----------------------------------------------------------------- pairing nearby (see RemotePair.encodeNearby)

    /**
     * "We're together": announce a pairing invite on the local network and look for other phones doing the same.
     * Returns { expiresAt } or { error }. Phones found arrive as "nearbyFound" events (see status().nearby).
     */
    public synchronized String startNearby(String infoJson) {
        JSONObject r = new JSONObject();
        try {
            if (peers().size() >= MAX_PEERS) { r.put("error", "You're paired with " + MAX_PEERS + " partners, the most this app allows. Unlink one first."); return r.toString(); }
            JSONObject me = parsePeer(infoJson);
            if (me == null) { r.put("error", "Invalid device info."); return r.toString(); }
            if (localAddresses().isEmpty()) { r.put("error", "Connect to Wi-Fi first, or turn on one phone's hotspot and connect the other to it."); return r.toString(); }
            stopNearbyLocked();
            joining = null;
            joinReply = null;
            stopPairThread();
            myInfoJson = infoJson;
            if (!ensureServer()) { r.put("error", "Couldn't open a local connection."); return r.toString(); }
            invite = RemotePair.nearbyInvite(System.currentTimeMillis(), random);
            inviteNearby = true;
            inviteReplyInfo = null;
            inviteAttempts = 0;
            inviteWrongKnocks = 0;
            announceNearby(me.optString("name", "Partner"));
            r.put("expiresAt", invite.expiresAt);
        } catch (JSONException ignored) { }
        return r.toString();
    }

    /** Stop announcing and looking (Cancel, or paired). */
    public synchronized void stopNearby() {
        boolean was = inviteNearby || nearbyJoin != null;
        if (was && pendingSas != null) sasAnswer.offer(false);
        stopNearbyLocked();
        if (was) { invite = null; joining = null; }
        if (!isPaired() && activePairingCode() == null && activeInvite() == null && joining == null) stopServer();
    }

    private synchronized void stopNearbyLocked() {
        if (nearbyReg != null) { try { nsdManager().unregisterService(nearbyReg); } catch (Exception ignored) { } }
        if (nearbyDisc != null) { try { nsdManager().stopServiceDiscovery(nearbyDisc); } catch (Exception ignored) { } }
        try { if (nearbyLock != null && nearbyLock.isHeld()) nearbyLock.release(); } catch (Exception ignored) { }
        if (nearbyResolver != null) nearbyResolver.interrupt();
        nearbyReg = null; nearbyDisc = null; nearbyLock = null; nearbyResolver = null;
        nearbyResolve.clear();
        nearbyFound.clear();
        if (inviteNearby) { inviteNearby = false; if (activeInvite() != null) invite = null; }
        nearbyJoin = null;
    }

    private NsdManager nsdManager() {
        if (nsd == null) nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        return nsd;
    }

    private void announceNearby(String name) {
        final RemotePair.Invite inv = invite;
        final String mine = RemotePair.nearbyServiceName(inv);
        try {
            NsdManager m = nsdManager();
            if (m == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(mine);
            info.setServiceType(SERVICE_TYPE);
            info.setPort(server.getLocalPort());
            info.setAttribute("n", name.length() > 32 ? name.substring(0, 32) : name);
            info.setAttribute("i", RemotePair.encodeNearby(inv));
            nearbyReg = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo i) { }
                @Override public void onRegistrationFailed(NsdServiceInfo i, int err) { Log.w(TAG, "nearby: announce failed " + err); }
                @Override public void onServiceUnregistered(NsdServiceInfo i) { }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int err) { }
            };
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, nearbyReg);

            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { nearbyLock = wm.createMulticastLock("pup-nearby"); nearbyLock.setReferenceCounted(false); nearbyLock.acquire(); }
            nearbyResolver = new Thread(this::resolveNearbyLoop, "pup-nearby");
            nearbyResolver.setDaemon(true);
            nearbyResolver.start();
            nearbyDisc = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "nearby: discovery failed " + e); }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onServiceFound(NsdServiceInfo i) {
                    String n = i.getServiceName();
                    // Android may add " (2)" to a name that's taken; ours is unique anyway.
                    if (n != null && n.startsWith(RemotePair.NEARBY_PREFIX) && !n.startsWith(mine)) nearbyResolve.offer(i);
                }
                @Override public void onServiceLost(NsdServiceInfo i) {
                    String n = i.getServiceName();
                    boolean gone;
                    synchronized (LanSync.this) { gone = n != null && nearbyFound.remove(n) != null; }
                    if (gone) emit("nearbyFound", "count", "-1");
                }
            };
            m.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, nearbyDisc);
        } catch (Exception e) {
            Log.w(TAG, "nearby: " + e.getClass().getSimpleName());
        }
    }

    /** Older Android resolves one service at a time, so phones found are resolved in turn. */
    @SuppressWarnings("deprecation")
    private void resolveNearbyLoop() {
        Thread me = Thread.currentThread();
        while (!me.isInterrupted()) {
            final NsdServiceInfo found;
            try { found = nearbyResolve.poll(30, TimeUnit.SECONDS); } catch (InterruptedException e) { return; }
            if (found == null) continue;
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            try {
                nsdManager().resolveService(found, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo i, int e) {
                        // Busy resolving something else (older Android does one at a time): try again shortly.
                        if (e == NsdManager.FAILURE_ALREADY_ACTIVE) new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> nearbyResolve.offer(found), 1000);
                        done.countDown();
                    }
                    @Override public void onServiceResolved(NsdServiceInfo i) {
                        try { addNearby(i); } finally { done.countDown(); }
                    }
                });
                done.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) { }
        }
    }

    private void addNearby(NsdServiceInfo i) {
        InetAddress h = i.getHost();
        if (h == null || !isAllowedPeer(h) || localAddresses().contains(h.getHostAddress())) return;
        if (!(h instanceof Inet4Address)) return;
        Map<String, byte[]> a = i.getAttributes();
        byte[] nb = a == null ? null : a.get("n"), ib = a == null ? null : a.get("i");
        if (nb == null || ib == null) return;
        RemotePair.Invite inv = RemotePair.decodeNearby(new String(ib, java.nio.charset.StandardCharsets.US_ASCII));
        if (inv == null || inv.expired(System.currentTimeMillis()) || !i.getServiceName().startsWith(RemotePair.nearbyServiceName(inv))) return;
        String name = new String(nb, java.nio.charset.StandardCharsets.UTF_8).replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) name = "Partner";
        if (name.length() > 32) name = name.substring(0, 32);
        synchronized (this) {
            if (!inviteNearby) return;
            nearbyFound.put(i.getServiceName(), new Nearby(i.getServiceName(), name, h, i.getPort(), inv));
        }
        emit("nearbyFound", "count", "1");
    }

    /** Debug builds only: a phone "found nearby" by hand, for emulators (mDNS doesn't cross their networks). */
    public synchronized boolean debugAddNearby(String host, int port, String name, String inviteText) {
        if (!allowLoopback || !inviteNearby) return false;
        InetAddress h = parseAllowedHost(host);
        RemotePair.Invite inv = RemotePair.decodeNearby(inviteText);
        if (h == null || inv == null) return false;
        String key = RemotePair.nearbyServiceName(inv);
        nearbyFound.put(key, new Nearby(key, name, h, port, inv));
        emit("nearbyFound", "count", "1");
        return true;
    }

    /** Pair with a phone found nearby. Returns an error message, or "" when it started (events follow). */
    public String joinNearby(String key, String infoJson) {
        final Nearby n;
        synchronized (this) {
            if (peers().size() >= MAX_PEERS) return "You're paired with " + MAX_PEERS + " partners, the most this app allows. Unlink one first.";
            if (parsePeer(infoJson) == null) return "Invalid device info.";
            // Already showing the number for this pairing (the other person tapped first): nothing more to do.
            if (pairingBusy.get() || pendingSas != null) return "";
            n = nearbyFound.get(key);
            if (n == null || n.invite.expired(System.currentTimeMillis())) return "That phone isn't looking any more. Ask them to tap \"We're together\" again.";
            // This phone stops announcing its own invite: only one of the two joins the other.
            if (nearbyReg != null) { try { nsdManager().unregisterService(nearbyReg); } catch (Exception ignored) { } nearbyReg = null; }
            invite = null;
            myInfoJson = infoJson;
            nearbyJoin = n;
            joining = n.invite;
            joinReply = null;
        }
        io.execute(() -> {
            emit("remotePairState", "stage", "connecting");
            Socket s = null;
            try {
                s = connect(n.host, n.port, 15_000);
                RemoteLink.openInvite(s.getInputStream(), s.getOutputStream(), n.invite.secret, random);
            } catch (Exception e) {
                if (s != null) closeQuietly(s);
                synchronized (LanSync.this) {
                    if (nearbyJoin != n) return;
                    joining = null;
                    nearbyJoin = null;
                    if (pairingBusy.get()) return; // the other person tapped first: that pairing carries on
                    stopNearbyLocked();
                }
                emit("pairResult", "ok", "false", "nearby", "true", "error", "Couldn't connect to " + n.name + "'s phone. If you both tapped each other's name, tap \"We're together\" again and let just one of you pick the other.");
                return;
            }
            try { runJoin(Pipe.of(s), n.invite); } finally { closeQuietly(s); }
        });
        return "";
    }

    /** Show both people the check number and wait for this person's answer. */
    private boolean askSas(String number, String peerInfo) throws Exception {
        JSONObject peer = parsePeer(peerInfo);
        if (peer == null) return false;
        sasShown = true;
        JSONObject d = new JSONObject();
        d.put("number", number); d.put("peer", peer); d.put("nearby", sasNearby);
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
        @Override public void beforeNumber() {
            Pipe p = pairPipe;
            if (p != null) try { p.setReadTimeout(RemotePair.CONFIRM_TIMEOUT_MS + 60_000); } catch (IOException ignored) { }
        }
    };

    /** The person's answer to "do both phones show this number?". */
    public void confirmRemotePair(boolean yes) { if (pendingSas != null) sasAnswer.offer(yes); }

    private void remotePairFailed(Exception e, boolean hosting, boolean nearby) {
        pendingSas = null;
        if (nearby) {
            // Nearby: nothing to wait for. Say what happened; the person can simply search again.
            boolean partner = e instanceof RemotePair.NotConfirmed && ((RemotePair.NotConfirmed) e).byPartner;
            synchronized (this) { invite = null; joining = null; stopNearbyLocked(); }
            emit("pairResult", "ok", "false", "nearby", "true", "error", sasShown || e instanceof RemotePair.NotConfirmed
                    ? (partner ? "The other phone said no, or the connection dropped. Nothing was saved." : "The number wasn't confirmed on both phones, so nothing was saved.")
                    + " If the numbers were different, someone else on this network tried to pair: try again, or use a phone's hotspot."
                    : "The connection dropped before the number came up. Tap the button again on both phones.");
            return;
        }
        trace("The connection dropped while pairing (" + e.getClass().getSimpleName() + ")");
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

    /** lanHost: the partner's local address when the pairing ran over the local network, else null. */
    private void finishRemotePairing(RemotePair.Result res, boolean initiator, String lanHost, int lanPort, boolean nearby) throws Exception {
        JSONObject peer = parsePeer(res.peerInfo);
        if (peer == null) throw new IOException("bad peer info");
        String net = new JSONObject(res.peerInfo).optString("net", "");
        String id = peer.optString("deviceId");
        synchronized (this) {
            if (!roomFor(id)) throw new IOException("too many partners");
            storePairing(res.key, peer, lanHost == null ? "" : lanHost, lanHost == null ? DEFAULT_PORT : lanPort);
            if (!nearby) prefs().edit().putBoolean("remoteOn", true).apply(); // paired from afar: they'll need internet sync
            stopNearbyLocked();
            invite = null;
            inviteReplyInfo = null;
            joining = null;
            joinReply = null;
            pendingSas = null;
            if (foreground || background) { ensureServer(); startNsd(); if (remoteOn()) startRemote(); }
        }
        SyncCrypto.wipe(res.key);
        RemoteLink.Info netInfo = RemoteLink.parse(net, remoteTestMode);
        if (netInfo != null) adoptRelays(netInfo.relays, id, peer.optString("name"));
        storePeerInfo(id, net, true);
        rememberKnown(id, myInfoFor(id));
        stopPairThread();
        JSONObject d = new JSONObject();
        d.put("ok", true); d.put("initiator", initiator); d.put("peer", peer); d.put("remote", !nearby); d.put("nearby", nearby);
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
        boolean first = true;
        try {
            while (!me.isInterrupted()) {
                long now = System.currentTimeMillis();
                long start = now - now % WINDOW_MS;
                if (now - start > 1500) start += WINDOW_MS;
                // Joining an invite with a relay: the inviting phone waits there nearly all the time (see below), so go
                // right away instead of at the next half minute. It was just tried directly (joinFirstTry). And a phone
                // that just made an invite goes to its relay right away too, so a partner who taps the invite within
                // seconds finds it there instead of waiting up to half a minute for the clock (2.5.7).
                RemotePair.Invite j0 = joining;
                boolean now1 = first && (j0 != null ? hasRelays(j0) : activeInvite() != null && !myRelaysFor(null).isEmpty());
                if (now1) start = now;
                first = false;
                try { if (start > now) Thread.sleep(start - now); } catch (InterruptedException e) { return; }
                synchronized (this) { if (pairThread != me) return; }
                RemotePair.Invite hosting = activeInvite(), join = joining;
                if (hosting == null && join == null) return;
                if (join != null && join.expired(System.currentTimeMillis())) {
                    joining = null;
                    emit("pairResult", "ok", false, "error", "The invite expired before the phones could reach each other. Ask your partner for a new one.");
                    return;
                }
                // Inviting, with no reply yet: only the relay can work, so wait there for (almost) the whole half minute
                // instead of 12 s (2.5.7). The partner then meets this phone the moment they join, and a few seconds'
                // difference between the phones' clocks, or a slow first try, no longer makes them miss each other.
                long open = hosting != null && join == null && inviteReplyInfo == null ? WINDOW_MS - 2500 : WINDOW_OPEN_MS;
                try { pairWindow(hosting, join, start + open, now1); }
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

    private boolean hasRelays(RemotePair.Invite inv) {
        RemoteLink.Info i = RemoteLink.parse(inv.info, remoteTestMode);
        return i != null && !i.relays.isEmpty();
    }

    private void pairWindow(RemotePair.Invite hosting, RemotePair.Invite join, long deadline, boolean skipDirect) {
        RemoteLink.Info peer;
        if (join != null) {
            if (!skipDirect && tryJoinDirect(join)) return;
            peer = RemoteLink.parse(join.info, remoteTestMode);
        } else {
            String reply = inviteReplyInfo;
            // Without a reply: wait for the partner to connect directly, and meet them at our relay if we have one.
            if (reply == null && myRelaysFor(null).isEmpty()) return;
            peer = reply == null ? null : RemoteLink.parse(reply, remoteTestMode);
        }
        RemotePair.Invite inv = join != null ? join : hosting;
        Punched met = punchBoth(null, peer, inv.secret, deadline);
        if (met == null) {
            String rs = relayState;
            trace("alone".equals(rs) ? "At the relay computer; their phone didn't come this time"
                    : "unreachable".equals(rs) ? "Couldn't reach the relay computer"
                    : "Couldn't reach their phone this time");
            return;
        }
        trace("Met their phone (" + ("relay".equals(met.via) ? "through the relay computer" : "punch".equals(met.via) ? "direct, TCP" : "direct, UDP") + ")");
        Pipe s = met.pipe;
        try {
            s.setReadTimeout(15_000);
            int role = RemoteLink.negotiate(s.in(), s.out(), inv.secret, join != null, replay, random);
            trace(role == RemoteLink.ROLE_NONE ? "Both phones are waiting for an invite: one of you should join instead" : "Connected: getting the number ready");
            if (join != null && role == RemoteLink.ROLE_CLIENT) runJoin(s, join);
            else if (join == null && role == RemoteLink.ROLE_HOST && pairingBusy.compareAndSet(false, true)) {
                try { runHostPairing(s, hosting, null); } finally { pairingBusy.set(false); }
            }
        } catch (Exception e) {
            Log.w(TAG, "pairing punch failed: " + e.getClass().getSimpleName());
            trace("Their phone didn't answer (" + e.getClass().getSimpleName() + ")");
            // We met (at the relay, say) but the other phone never spoke: most often its app was closed or asleep.
            if (join != null && joining == join && (e instanceof java.net.SocketTimeoutException || e instanceof java.io.EOFException || "connection closed".equals(e.getMessage()))) emit("remotePairState", "stage", "noAnswer");
        } finally {
            s.close();
        }
    }

    // ----------------------------------------------------------------- helpers

    private Socket connect(InetAddress addr, int port) throws IOException { return connect(addr, port, TIMEOUT_MS); }

    private Socket connect(InetAddress addr, int port, int readTimeoutMs) throws IOException { return connect(addr, port, readTimeoutMs, LAN_CONNECT_MS); }

    private Socket connect(InetAddress addr, int port, int readTimeoutMs, int connectMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(addr, port), connectMs);
        s.setSoTimeout(readTimeoutMs);
        return s;
    }

    private static void closeQuietly(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    /** Only IPv4 literals on the local network: never a hostname, never a public address. */
    /**
     * The partner's remembered Wi-Fi address, unless it is now this phone's own (2.24.6): the network may have given
     * us the address the partner had before, and this phone would then answer its own requests with the partner's key
     * (a proof file "not on their phone any more", a sync that never left, our own location as theirs).
     */
    InetAddress lanAddress(String host) {
        InetAddress a = parseAllowedHost(host);
        return a != null && localAddresses().contains(a.getHostAddress()) ? null : a;
    }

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

    /** Add a partner (or replace the pairing with someone paired before). */
    private void storePairing(byte[] key, JSONObject peer, String host, int port) {
        String wrapped = wrap(key);
        if (wrapped == null) return;
        String id = peer.optString("deviceId");
        stopNsd(); // announced again, with this pairing too, by the caller
        lastRoutes.remove(id); lastSentInfo.remove(id); lastSentInfoAt.remove(id);
        peerPrefs(id).edit().clear()
                .putString("key", wrapped)
                .putString("peerDeviceId", peer.optString("deviceId"))
                .putString("peerName", peer.optString("name"))
                .putString("peerRole", peer.optString("role"))
                .putString("peerHost", host)
                .putInt("peerPort", port)
                .putLong("pairedAt", System.currentTimeMillis())
                .commit();
        List<String> ids = peers();
        if (!ids.contains(id)) { ids.add(id); setPeers(ids); }
        sentHash.remove(id); heardHash.remove(id);
        // This phone's id as the partner knows it (for the relay mailbox, see Mailbox).
        try {
            String me = new JSONObject(myInfoJson).optString("deviceId", "");
            if (ID.matcher(me).matches() && !me.equals(id)) peerPrefs(id).edit().putString("myId", me).apply();
        } catch (JSONException ignored) { }
        updateLines();
    }

    private void emit(String type, String... kv) {
        try {
            JSONObject d = new JSONObject();
            for (int i = 0; i + 1 < kv.length; i += 2) d.put(kv[i], kv[i + 1]);
            if (d.has("ok")) d.put("ok", "true".equals(d.optString("ok")));
            listener.onSyncEvent(type, d);
        } catch (JSONException ignored) { }
    }

    /** A failed sync, test or fetch with one partner. */
    private void emitFail(String peer, String type, String error) {
        try {
            JSONObject d = new JSONObject();
            d.put("ok", false); d.put("error", error); d.put("peer", peer);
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

    private byte[] loadKey(String peer) {
        byte[] k = unwrap(peerPrefs(peer).getString("key", null));
        return k != null && k.length == SyncCrypto.KEY_BYTES ? k : null;
    }

    /** Undoes {@link #wrap}; null if it can't. */
    private byte[] unwrap(String s) {
        if (s == null || s.indexOf(':') < 0) return null;
        try {
            String[] parts = s.split(":", 2);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, wrappingKey(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            return c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP));
        } catch (Exception e) { return null; }
    }
}
