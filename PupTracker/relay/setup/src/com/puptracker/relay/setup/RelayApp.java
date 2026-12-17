package com.puptracker.relay.setup;

import com.puptracker.relay.PupRelay;
import com.puptracker.relay.RouterSetup;

import java.awt.AWTException;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;

/**
 * PupRelay.exe: the relay with a setup window, for people who'd rather not touch PowerShell or router settings.
 *
 * <p>"Set it up for me" lets the relay through the Windows firewall (one Windows "allow changes?" prompt; the rule is
 * only for this program and only TCP 48400), asks the router to forward the port (UPnP, see {@link RouterSetup}),
 * learns the home's addresses from the router and Windows (no outside service), and can start with Windows and keep
 * the computer awake while it runs. After that it lives as an icon by the clock. "Remove setup" undoes all of it.
 *
 * <p>Everything it keeps (the mailbox, its settings and a log) is in a "data" folder next to PupRelay.exe, or in
 * %LOCALAPPDATA%\PupTrackerRelay when that folder can't be written to. Run with --background to start without the
 * window (that's how Windows starts it at sign-in), --data DIR for another data folder, --port N for another port,
 * --bind ADDRESS to listen on one address only.
 */
public final class RelayApp {
    static final String RULE = "Pup Tracker relay";          // firewall rule and router forward description
    static final String RUN_NAME = "PupTrackerRelay";
    static final String RUN_KEY = System.getProperty("puprelay.runKey", "HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Run");
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    static final long REFRESH_MINUTES = 20;
    static final Color OK = new Color(0x2E7D32), WARN = new Color(0xB26A00), BAD = new Color(0xC62828), DIM = new Color(0x666666);

    final File dir;
    final File cfgFile;
    final Properties cfg = new Properties();
    final int port;
    final String exe;
    final boolean background;
    final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relay-setup");
        t.setDaemon(true);
        return t;
    });

    volatile PupRelay relay;
    volatile String relayProblem = "";
    volatile RouterSetup router;
    volatile String v4 = "", v6 = "", localV4 = "", gateway = "";
    volatile boolean forwarded, v6Opened, busy;
    /** The relay also answers on port 443 (2.9.11): some home routers can only forward outside 443 to port 443. */
    volatile boolean web443;
    Process awake;

    JFrame frame;
    TrayIcon tray;
    JLabel status, fwState, routerState, address2, addressNote;
    JLabel whoList;         // 2.9.10: who's connected, opened with whoToggle
    JButton whoToggle;
    volatile boolean whoOpen;
    JButton setupButton, fwButton, routerButton, manualButton, copyButton, checkButton;
    JPanel typedRow;
    JButton remove;
    JTextField typedV4;
    JCheckBox autostartBox, awakeBox, privateBox, updateBox;
    JLabel updateState;
    JTextField address, keyField, adminField;
    JLabel accessState;
    JButton copyKeyButton, copyAdminButton, showAdminButton;
    volatile String adminCode = "";
    boolean toldAboutTray;

    RelayApp(File dir, int port, boolean background) {
        this.dir = dir;
        this.cfgFile = new File(dir, "setup.properties");
        this.port = port;
        this.background = background;
        String p = System.getProperty("jpackage.app-path");
        if (p == null) p = ProcessHandle.current().info().command().orElse("java");
        this.exe = p;
        try (InputStream in = new FileInputStream(cfgFile)) { cfg.load(in); } catch (IOException ignored) { /* first run */ }
    }

    boolean setupDone() { return "true".equals(cfg.getProperty("setupDone")); }

    void save() {
        try {
            File tmp = new File(dir, "setup.properties.tmp");
            try (OutputStream o = new FileOutputStream(tmp)) { cfg.store(o, "Pup Tracker relay setup"); }
            Files.move(tmp.toPath(), cfgFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { log("Couldn't save settings: " + e.getMessage()); }
    }

    // ================================================================= starting

    /** Where the relay listens: "::" is every address, IPv6 and IPv4 (--bind 127.0.0.1 for trying it out privately). */
    static String bind = "::";

    /** The options it was started with (besides --background and --after), for starting again after an update. */
    static final List<String> startArgs = new java.util.ArrayList<>();

    public static void main(String[] args) throws Exception {
        boolean bg = false;
        int port = PupRelay.DEFAULT_PORT;
        File data = null;
        long after = 0;
        for (int i = 0; i < args.length; i++) {
            if (("--data".equals(args[i]) || "--port".equals(args[i]) || "--bind".equals(args[i])) && i + 1 < args.length) { startArgs.add(args[i]); startArgs.add(args[i + 1]); }
            if ("--after".equals(args[i]) && i + 1 < args.length) { after = Long.parseLong(args[++i]); continue; }
            if ("--background".equals(args[i])) bg = true;
            else if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else if ("--data".equals(args[i]) && i + 1 < args.length) data = new File(args[++i]);
            else if ("--bind".equals(args[i]) && i + 1 < args.length) bind = args[++i];
            else if ("--make-icon".equals(args[i]) && i + 1 < args.length) { writeIco(new File(args[++i])); return; }
        }
        if (data == null) data = defaultDataDir();
        if (!data.isDirectory() && !data.mkdirs()) throw new IOException("Can't make " + data);
        PrintStream log = new PrintStream(new LogFile(new File(data, "relay.log")), true, "UTF-8");
        System.setOut(log);
        System.setErr(log);
        if (after > 0) { // started by an update (2.13): let the old relay finish closing first
            ProcessHandle old = ProcessHandle.of(after).orElse(null);
            if (old != null) try { old.onExit().get(60, TimeUnit.SECONDS); } catch (Exception ignored) { }
        }
        if (Instance.showOther(data)) return; // already running: its window was brought up
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
        RelayApp app = new RelayApp(data, port, bg);
        Instance.listen(data, () -> SwingUtilities.invokeLater(app::showWindow));
        app.start();
    }

    /** "data" next to PupRelay.exe when it can be written to, else %LOCALAPPDATA%\PupTrackerRelay. */
    static File defaultDataDir() {
        String p = System.getProperty("jpackage.app-path");
        if (p != null) {
            File d = new File(new File(p).getParentFile(), "data");
            if (writable(d)) return d;
        }
        String local = System.getenv("LOCALAPPDATA");
        if (local != null) return new File(local, "PupTrackerRelay");
        return new File(System.getProperty("user.home"), ".puptracker-relay");
    }

    static boolean writable(File d) {
        try {
            if (!d.isDirectory() && !d.mkdirs()) return false;
            File t = File.createTempFile("pup-write-test", ".tmp", d); // the prefix must be 3+ characters
            return t.delete();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    void start() {
        log("PupRelay " + PupRelay.VERSION + " starting (data in " + dir + ")");
        SwingUtilities.invokeLater(() -> {
            buildWindow();
            addTray();
            if (!background || tray == null || !setupDone()) showWindow();
        });
        if (setupDone()) {
            work.execute(() -> {
                startRelay();
                if ("true".equals(cfg.getProperty("keepAwake"))) keepAwake(true);
                refresh(false);
            });
        } else {
            work.execute(() -> { findAddresses(); checkFirewall(); ui(this::update); });
        }
        work.scheduleWithFixedDelay(() -> { if (setupDone() && !busy) refresh(false); }, REFRESH_MINUTES, REFRESH_MINUTES, TimeUnit.MINUTES);
        work.schedule(() -> checkForUpdate("start"), 3, TimeUnit.MINUTES);
    }

    // ================================================================= updates (2.13)
    //
    // About three times a day (and when a phone shows up with a newer app than this relay knows of) it asks GitHub for
    // the newest relay. An update is installed only if its file is signed with the Pup Tracker update key and the
    // download matches it (PupRelay.latestRelease, downloadRelease); then PupRelay starts again with it (Launcher).

    static final long UPDATE_EVERY_MS = 8 * 3600_000L;
    static final long UPDATE_SOONEST_MS = 5 * 60_000L; // a phone's hint doesn't make it ask more often than this (2.9.2: was 30 min)
    volatile String updateNote = "";
    volatile long knownApp, lastCheck;
    java.util.concurrent.ScheduledFuture<?> nextCheck;

    boolean autoUpdate() { return !"false".equals(cfg.getProperty("autoUpdate")); }

    void newerApp(long version) {
        if (version <= knownApp || System.currentTimeMillis() - lastCheck < UPDATE_SOONEST_MS) return;
        log("A phone has a newer app (" + version + "): checking for a relay update");
        checkForUpdate("a phone has a newer app");
    }

    void checkForUpdate(String why) {
        if (nextCheck != null) nextCheck.cancel(false);
        nextCheck = work.schedule(() -> checkForUpdate("regular check"), UPDATE_EVERY_MS + (long) (Math.random() * 20 * 60_000L), TimeUnit.MILLISECONDS);
        lastCheck = System.currentTimeMillis();
        String launcher = System.getProperty("puprelay.launcher");
        try {
            PupRelay.Update u = PupRelay.latestRelease();
            knownApp = Math.max(knownApp, u.app);
            String when = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
            if (PupRelay.compareVersions(u.version, PupRelay.VERSION) <= 0) { updateNote = "Up to date (checked " + when + ")"; return; }
            File dir = new File(this.dir, "app");
            if (launcher == null) { updateNote = "Relay " + u.version + " is out: run PupRelay.exe to get it."; return; }
            if (u.minLauncher > Integer.parseInt(launcher)) {
                updateNote = "Relay " + u.version + " is out, but it needs a new PupRelay download: " + PupRelay.RELEASES;
                log(updateNote);
                return;
            }
            if (new File(dir, "bad-" + u.version).exists()) { updateNote = "Relay " + u.version + " didn't start on this computer, so it stays on " + PupRelay.VERSION + "."; return; }
            if (!autoUpdate()) { updateNote = "Relay " + u.version + " is out (automatic updates are off)."; return; }
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + dir);
            File jar = new File(dir, "PupRelay-" + u.version + ".jar");
            if (!u.matches(jar)) PupRelay.downloadRelease(u, jar);
            writeAtomically(new File(dir, "PupRelay-" + u.version + ".txt.sig"), u.signature);
            writeAtomically(new File(dir, "PupRelay-" + u.version + ".txt"), u.manifest);
            log("Downloaded relay " + u.version + " (" + why + ")" + (u.notes.isEmpty() ? "" : ": " + u.notes));
            if (!setupDone()) { updateNote = "Relay " + u.version + " is ready: it starts the next time PupRelay starts."; return; }
            restartForUpdate(u.version);
        } catch (IOException | RuntimeException e) {
            updateNote = "Couldn't check for updates (" + e.getMessage() + "). Trying again later.";
            log(updateNote);
        } finally {
            ui(this::update);
        }
    }

    static void writeAtomically(File f, byte[] b) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        Files.write(tmp.toPath(), b);
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Start PupRelay.exe again (it waits for this one to end), then stop this one. */
    void restartForUpdate(String version) {
        String exePath = System.getProperty("jpackage.app-path");
        if (exePath == null || !new File(exePath).isFile()) { updateNote = "Relay " + version + " is ready: it starts the next time PupRelay starts."; return; }
        for (int i = 0; i < 120 && busy; i++) { try { Thread.sleep(5000); } catch (InterruptedException e) { return; } } // not in the middle of setup
        boolean shown = frame != null && frame.isVisible(); // then the new one opens its window too
        List<String> cmd = new java.util.ArrayList<>(List.of(exePath, "--after", String.valueOf(ProcessHandle.current().pid())));
        if (!shown) cmd.add("--background");
        cmd.addAll(startArgs);
        try {
            new ProcessBuilder(cmd).directory(new File(exePath).getParentFile()).start();
        } catch (IOException e) {
            updateNote = "Relay " + version + " is ready, but PupRelay couldn't start again (" + e.getMessage() + "). Restart it by hand.";
            log(updateNote);
            return;
        }
        log("Restarting into relay " + version);
        PupRelay r = relay;
        if (r != null) r.close();
        keepAwake(false);
        if (tray != null) SystemTray.getSystemTray().remove(tray);
        System.exit(0);
    }

    synchronized void startRelay() {
        if (relay != null) return;
        try {
            PupRelay r = new PupRelay(new InetSocketAddress(InetAddress.getByName(bind), port));
            r.keepIn(new File(dir, "mailbox"));
            r.serveUpdatesFrom(new File(dir, "updates")); // app updates (2.5.12), put there by publish-update.ps1 -UpdatesDir
            // 2.7: the relay key (private relays) and the owner's remote control, both kept in the data folder.
            r.keyFile(new File(dir, "relay-key.txt"));
            adminCode = PupRelay.adminCodeFile(new File(dir, "admin-code.txt"));
            r.adminCode(adminCode);
            r.restartAction = () -> work.execute(this::restartRelay); // asked from the owner's phone: same window, new relay
            r.onNewerApp = v -> work.execute(() -> newerApp(v)); // a phone has a newer app than this relay knows of (2.13)
            relay = r.start();
            web443 = port != PupRelay.WEB_PORT && r.alsoListen(new InetSocketAddress(InetAddress.getByName(bind), PupRelay.WEB_PORT));
            String ok = System.getProperty("puprelay.okFile"); // started by Launcher as an update: it works here
            if (ok != null) {
                Launcher.touch(new File(ok));
                String trying = System.getProperty("puprelay.tryingFile");
                if (trying != null && !new File(trying).delete()) new File(trying).deleteOnExit();
            }
            relayProblem = "";
            log("Relay " + PupRelay.VERSION + " listening on port " + port + ("::".equals(bind) ? " (IPv6 and IPv4)" : " on " + bind + " only")
                    + (r.privateOnly ? ", private (only phones with the relay key)" : ", open to any Pup Tracker phone")
                    + (web443 ? "; also on port " + PupRelay.WEB_PORT : port == PupRelay.WEB_PORT ? "" : "; port " + PupRelay.WEB_PORT + " is used by another program, so not there"));
        } catch (BindException e) {
            relayProblem = "Port " + port + " is already in use on this computer. Is the relay already running another way (start-relay.ps1)? Stop that first.";
            log(relayProblem);
        } catch (IOException e) {
            relayProblem = "Couldn't start: " + e.getMessage();
            log(relayProblem);
        }
        ui(this::update);
    }

    /**
     * Restart without closing the window (asked from the owner's phone, or after the key file changed): the relay
     * stops, waits for its port, and starts again with the files as they are now. Letters waiting in the mailbox stay.
     */
    void restartRelay() {
        PupRelay old;
        synchronized (this) { old = relay; relay = null; }
        log("Restarting the relay");
        if (old != null) old.close();
        ui(this::update);
        for (int i = 0; i < 20 && relay == null; i++) {
            try { Thread.sleep(i == 0 ? 500 : 1000); } catch (InterruptedException e) { return; }
            relayProblem = "";
            startRelay();
            if (relay == null && !relayProblem.startsWith("Port ")) break;
        }
        ui(this::update);
    }

    /** Private on or off (from the window). */
    void setPrivate(boolean on) {
        PupRelay r = relay;
        if (r == null || !r.setPrivate(on)) return;
        ui(this::update);
    }

    // ================================================================= the setup steps

    /** "Set it up for me": firewall, relay, router, startup, awake. */
    void setUp() {
        busy = true;
        ui(this::update);
        try {
            if (WINDOWS && !"ok".equals(checkFirewall())) {
                say(fwState, WARN, "Asking Windows… click Yes on the prompt.");
                allowFirewall();
            }
            startRelay();
            cfg.setProperty("router", "auto");
            refresh(true);
            boolean auto = autostartBox.isSelected(), keep = awakeBox.isSelected();
            if (WINDOWS) setAutostart(auto);
            cfg.setProperty("keepAwake", "" + keep);
            keepAwake(keep);
            cfg.setProperty("setupDone", "true");
            save();
        } finally {
            busy = false;
            ui(this::update);
        }
    }

    /** Looks at the router and this computer's addresses again; renews the router forward. */
    void refresh(boolean byPerson) {
        findAddresses();
        RouterSetup r = null;
        try { r = RouterSetup.find(3000); } catch (IOException e) { log("Looking for the router: " + e.getMessage()); }
        if (r != null) router = r;
        forwarded = false;
        v6Opened = false;
        String routerNote = "";
        if (router != null) {
            try {
                v4 = router.externalAddress();
            } catch (IOException e) { log("Router didn't say its address: " + e.getMessage()); }
            if ("auto".equals(cfg.getProperty("router"))) {
                try {
                    int lease = router.forward(port, RULE);
                    forwarded = true;
                    if (lease > 0) log("Router forward lasts " + lease / 3600 + " h; renewed while running");
                } catch (RouterSetup.RouterError e) {
                    routerNote = e.code == 718 ? "conflict:" + e.getMessage().replaceFirst(".*forwarded to ", "") : "refused:" + e.code;
                    log("Router forward: " + e.getMessage());
                } catch (IOException e) {
                    routerNote = "refused:0";
                    log("Router forward: " + e.getMessage());
                }
                if (!v6.isEmpty() && router.canOpenIpv6()) {
                    try {
                        String id = cfg.getProperty("pinhole", "");
                        boolean renewed = false;
                        if (!id.isEmpty() && v6.equals(cfg.getProperty("pinholeFor"))) {
                            try { router.renewIpv6(id); renewed = true; } catch (IOException e) { /* gone: open a new one */ }
                        }
                        if (!renewed) {
                            cfg.setProperty("pinhole", router.openIpv6(v6, port));
                            cfg.setProperty("pinholeFor", v6);
                        }
                        v6Opened = true;
                    } catch (IOException e) { log("IPv6 opening: " + e.getMessage()); }
                }
            }
        }
        cfg.setProperty("routerNote", routerNote);
        if (WINDOWS) checkFirewall();
        String before = cfg.getProperty("address", "");
        String now = bestAddress();
        if (!now.isEmpty() && !now.equals(before)) {
            cfg.setProperty("address", now);
            if (!before.isEmpty() && !byPerson) notifyChange(now);
        }
        save();
        ui(this::update);
    }

    /**
     * Tell phones where else the relay answers (2.9.6): the public IPv4 (the router's, or the one typed in) and this
     * computer's lasting IPv6 address. A phone that has one of them may try the other and keep the one its network
     * leaves open longest.
     */
    void announce() {
        PupRelay r = relay;
        if (r == null) return;
        List<InetSocketAddress> at = new ArrayList<>();
        String four = RouterSetup.isPublicIpv4(v4) ? v4 : cfg.getProperty("publicV4", "");
        try {
            if (RouterSetup.isPublicIpv4(four)) at.add(new InetSocketAddress(InetAddress.getByName(four), port));
            if (!v6.isEmpty() && v6.matches("[0-9a-f:]+")) at.add(new InetSocketAddress(InetAddress.getByName(v6), port));
        } catch (IOException ignored) { /* literal addresses: can't happen */ }
        r.alsoAt(at);
    }

    /** The address to type into the app: the public IPv4 if the router has one, else this computer's IPv6. */
    String bestAddress() {
        if (RouterSetup.isPublicIpv4(v4)) return v4 + ":" + port;
        String typed = cfg.getProperty("publicV4", "");
        if (RouterSetup.isPublicIpv4(typed)) return typed + ":" + port;
        if (!v6.isEmpty()) return "[" + v6 + "]:" + port;
        return "";
    }

    /** Whether the relay answers at its address from here (works when the router allows it: many do, some don't). */
    void checkAddress() {
        String a = bestAddress();
        if (a.isEmpty()) return;
        int colon = a.lastIndexOf(':');
        String host = a.substring(0, colon).replace("[", "").replace("]", "");
        if (host.contains(":")) {
            // This computer reaching its own IPv6 address never goes through the router, so it proves nothing.
            ui(() -> address2.setText(html("An IPv6 address can't be checked from this computer itself. Check from a phone on mobile data: open "
                    + "http://" + a + "/ in its browser. \"Relay is running.\" means it works.", DIM)));
            return;
        }
        boolean ok = RouterSetup.relayAnswers(host, port, 4000);
        log("Check of " + (host.contains(":") ? "the IPv6 address" : "the IPv4 address") + ": " + (ok ? "answers" : "no answer from here"));
        ui(() -> address2.setText(html(ok ? "✓ The relay answers at this address." : "Couldn't reach it from this computer. That's normal for "
                + "some routers, so check from a phone on mobile data: open http://" + a + "/ in its browser. \"Relay is running.\" means it works.",
                ok ? OK : WARN)));
    }

    void findAddresses() {
        if (!WINDOWS) return;
        // The computer's lasting IPv6 address (not the temporary "privacy" ones, which change every day), and the router.
        String out = ps("$a = Get-NetIPAddress -AddressFamily IPv6 -AddressState Preferred -ErrorAction SilentlyContinue | "
                + "Where-Object { $_.IPAddress -match '^[23][0-9a-f]{3}:' -and $_.IPAddress -notmatch '^(2001:0?:|2002:)' -and $_.SuffixOrigin -ne 'Random' } | "
                + "Sort-Object @{e={ if ($_.SuffixOrigin -eq 'Dhcp') { 0 } else { 1 } }}, InterfaceMetric | Select-Object -First 1; "
                + "$g = Get-NetRoute -DestinationPrefix 0.0.0.0/0 -ErrorAction SilentlyContinue | Sort-Object RouteMetric | Select-Object -First 1; "
                + "'v6=' + $a.IPAddress; 'gw=' + $g.NextHop; "
                + "if ($g) { 'me=' + (Get-NetIPAddress -AddressFamily IPv4 -InterfaceIndex $g.InterfaceIndex -ErrorAction SilentlyContinue | Select-Object -First 1).IPAddress }", 20);
        for (String line : out.split("\r?\n")) {
            if (line.startsWith("v6=")) v6 = line.substring(3).trim().toLowerCase(Locale.ROOT);
            else if (line.startsWith("gw=")) gateway = line.substring(3).trim();
            else if (line.startsWith("me=")) localV4 = line.substring(3).trim();
        }
        if (router != null) {
            gateway = router.router.getHostAddress();
            localV4 = router.localAddress.getHostAddress();
        }
    }

    /** The ports the firewall rule should let in: the relay's, and 443 when the relay answers there too (2.9.11). */
    String firewallPorts() { return web443 ? port + "," + PupRelay.WEB_PORT : String.valueOf(port); }

    /**
     * "ok", "blocked" (Windows was told to block it), "ports" (allowed, but not on every port the relay answers on),
     * "none" or "" (can't tell).
     */
    String checkFirewall() {
        if (!WINDOWS) return "ok";
        StringBuilder all = new StringBuilder();
        for (String p : firewallPorts().split(",")) all.append(all.length() == 0 ? "" : " -and ").append("($p -contains '").append(p).append("')");
        String out = ps("$r = Get-NetFirewallApplicationFilter -Program " + q(exe) + " -ErrorAction SilentlyContinue | Get-NetFirewallRule | "
                + "Where-Object { $_.Direction -eq 'Inbound' -and $_.Enabled -eq 'True' }; "
                + "$a = @($r | Where-Object { $_.Action -eq 'Allow' }); "
                + "if ($r | Where-Object { $_.Action -eq 'Block' }) { 'blocked' } elseif ($a.Count -eq 0) { 'none' } "
                + "else { $p = @($a | Get-NetFirewallPortFilter | ForEach-Object { $_.LocalPort }); "
                + "if (($p -contains 'Any') -or (" + all + ")) { 'ok' } else { 'ports' } }", 20).trim();
        cfg.setProperty("firewall", out);
        return out;
    }

    /** Replaces any firewall rules for this program with one that allows only TCP on the relay's port (and 443). */
    boolean allowFirewall() {
        String script = "$ErrorActionPreference = 'Stop'; $p = " + q(exe) + "; "
                + "Get-NetFirewallApplicationFilter -Program $p -ErrorAction SilentlyContinue | Get-NetFirewallRule | Remove-NetFirewallRule; "
                + "Get-NetFirewallRule -DisplayName " + q(RULE) + " -ErrorAction SilentlyContinue | Remove-NetFirewallRule; "
                + "New-NetFirewallRule -DisplayName " + q(RULE) + " -Description 'Lets Pup Tracker phones reach the relay (TCP " + firewallPorts().replace(",", " and ") + " only).' "
                + "-Direction Inbound -Action Allow -Protocol TCP -LocalPort " + firewallPorts() + " -Program $p -Profile Any | Out-Null";
        int code = elevated(script);
        log("Firewall rule: " + (code == 0 ? "added" : code == 1223 ? "the Windows prompt was declined" : "failed (" + code + ")"));
        checkFirewall();
        ui(this::update);
        return code == 0;
    }

    boolean removeFirewall() {
        String script = "$p = " + q(exe) + "; "
                + "Get-NetFirewallApplicationFilter -Program $p -ErrorAction SilentlyContinue | Get-NetFirewallRule | Remove-NetFirewallRule; "
                + "Get-NetFirewallRule -DisplayName " + q(RULE) + " -ErrorAction SilentlyContinue | Remove-NetFirewallRule";
        return elevated(script) == 0;
    }

    void setAutostart(boolean on) {
        if (!WINDOWS) return;
        if (on) ps("New-Item -Path " + q(RUN_KEY) + " -Force -ErrorAction SilentlyContinue | Out-Null; "
                + "Set-ItemProperty -Path " + q(RUN_KEY) + " -Name " + q(RUN_NAME) + " -Value ('\"' + " + q(exe) + " + '\" --background')", 20);
        else ps("Remove-ItemProperty -Path " + q(RUN_KEY) + " -Name " + q(RUN_NAME) + " -ErrorAction SilentlyContinue", 20);
        cfg.setProperty("autostart", "" + on);
        log("Start with Windows: " + (on ? "on" : "off"));
    }

    boolean autostartOn() {
        if (!WINDOWS) return false;
        return ps("(Get-ItemProperty -Path " + q(RUN_KEY) + " -Name " + q(RUN_NAME) + " -ErrorAction SilentlyContinue)." + RUN_NAME, 20).contains(exe);
    }

    /**
     * While the relay runs, tells Windows not to go to sleep by itself (the screen can still turn off). A small hidden
     * helper holds that request and ends by itself when this program does.
     */
    synchronized void keepAwake(boolean on) {
        if (awake != null) { awake.destroy(); awake = null; }
        if (!on || !WINDOWS) return;
        String script = "$k = Add-Type -MemberDefinition '[DllImport(\"kernel32.dll\")] public static extern uint SetThreadExecutionState(uint f);' "
                + "-Name Awake -Namespace PupRelay -PassThru; [void]$k::SetThreadExecutionState([uint32]2147483649); "
                + "Wait-Process -Id " + ProcessHandle.current().pid();
        try {
            awake = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encode(script))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            log("Keeping the computer awake while the relay runs");
        } catch (IOException e) {
            log("Couldn't keep the computer awake: " + e.getMessage());
        }
    }

    /** Undo everything: startup, router forward, firewall rule; then stop. */
    void removeSetup() {
        busy = true;
        ui(this::update);
        StringBuilder done = new StringBuilder();
        setAutostart(false);
        keepAwake(false);
        if (router != null) {
            try { if (router.unforward(port)) done.append("• The router no longer forwards port ").append(port).append(" to this computer.\n"); }
            catch (IOException e) { log("Removing router forward: " + e.getMessage()); }
        }
        if (WINDOWS && !"none".equals(checkFirewall())) {
            if (removeFirewall()) done.append("• The Windows firewall rule is removed.\n");
            else done.append("• The Windows firewall rule is still there (the Windows prompt wasn't accepted).\n");
        }
        cfg.setProperty("setupDone", "false");
        cfg.setProperty("router", "");
        cfg.setProperty("pinhole", "");
        save();
        log("Setup removed");
        String text = "The relay is stopped and won't start with Windows.\n" + done
                + "\nYou can delete the PupRelay folder now. If you made a port forward on the router by hand, remove that in the router's settings.";
        ui(() -> {
            JOptionPane.showMessageDialog(frame, text, "Setup removed", JOptionPane.INFORMATION_MESSAGE);
            quit();
        });
    }

    void quit() {
        PupRelay r = relay;
        if (r != null) r.close();
        keepAwake(false);
        if (tray != null) SystemTray.getSystemTray().remove(tray);
        log("PupRelay stopped");
        System.exit(0);
    }

    // ================================================================= the window

    void buildWindow() {
        frame = new JFrame("Pup Tracker relay");
        frame.setIconImages(List.of(icon(16), icon(32), icon(48), icon(64), icon(128)));
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { closeWindow(); }
        });
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));

        JLabel title = new JLabel("Pup Tracker relay", new javax.swing.ImageIcon(icon(40)), JLabel.LEFT);
        title.setFont(title.getFont().deriveFont(Font.BOLD, title.getFont().getSize2D() + 8f));
        title.setIconTextGap(12);
        p.add(left(title));
        p.add(Box.createVerticalStrut(8));
        p.add(left(wrap("This computer passes your phones' messages along when you're apart. Everything is locked with your "
                + "phones' key: this computer can't read any of it. Leave it on.", DIM)));
        p.add(Box.createVerticalStrut(10));
        status = new JLabel(" ");
        status.setFont(status.getFont().deriveFont(Font.BOLD));
        p.add(left(status));
        whoToggle = new JButton("▸ Who's connected");
        whoToggle.setBorderPainted(false);
        whoToggle.setContentAreaFilled(false);
        whoToggle.setFocusPainted(false);
        whoToggle.setMargin(new Insets(2, 0, 2, 0));
        whoToggle.setForeground(new Color(0x1565C0));
        whoToggle.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        whoToggle.addActionListener(e -> {
            whoOpen = !whoOpen;
            whoToggle.setText((whoOpen ? "▾" : "▸") + " Who's connected");
            whoList.setVisible(whoOpen);
            updateStatus();
            frame.pack();
        });
        p.add(left(whoToggle));
        whoList = new JLabel(" ");
        whoList.setVisible(false);
        whoList.setBorder(BorderFactory.createEmptyBorder(2, 16, 4, 0));
        p.add(left(whoList));
        p.add(Box.createVerticalStrut(12));

        setupButton = new JButton("Set it up for me");
        setupButton.setFont(setupButton.getFont().deriveFont(Font.BOLD, setupButton.getFont().getSize2D() + 3f));
        setupButton.addActionListener(e -> work.execute(this::setUp));
        p.add(left(setupButton));
        p.add(Box.createVerticalStrut(14));

        JPanel steps = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.NORTHWEST;
        c.insets = new Insets(4, 0, 4, 10);
        fwState = new JLabel(" ");
        fwButton = small("Allow");
        fwButton.addActionListener(e -> work.execute(() -> { busy = true; ui(this::update); try { allowFirewall(); } finally { busy = false; ui(this::update); } }));
        row(steps, c, 0, "1", "Windows firewall", fwState, fwButton);
        routerState = new JLabel(" ");
        routerButton = small("Try again");
        routerButton.addActionListener(e -> work.execute(() -> {
            busy = true; ui(this::update);
            try { cfg.setProperty("router", "auto"); startRelay(); refresh(true); } finally { busy = false; ui(this::update); }
        }));
        manualButton = small("Do it myself…");
        manualButton.addActionListener(e -> showManual());
        JPanel rb = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        rb.add(routerButton);
        rb.add(Box.createHorizontalStrut(6));
        rb.add(manualButton);
        row(steps, c, 1, "2", "Your router", routerState, rb);
        autostartBox = new JCheckBox("Start when I sign in to Windows", WINDOWS && !"false".equals(cfg.getProperty("autostart")));
        autostartBox.setEnabled(WINDOWS);
        autostartBox.addActionListener(e -> { boolean on = autostartBox.isSelected(); if (setupDone()) work.execute(() -> { setAutostart(on); save(); }); });
        awakeBox = new JCheckBox("Keep this computer from sleeping while the relay runs", WINDOWS && !"false".equals(cfg.getProperty("keepAwake")));
        awakeBox.setEnabled(WINDOWS);
        awakeBox.addActionListener(e -> {
            boolean on = awakeBox.isSelected();
            if (setupDone()) work.execute(() -> { cfg.setProperty("keepAwake", "" + on); keepAwake(on); save(); });
        });
        JPanel boxes = new JPanel();
        boxes.setLayout(new BoxLayout(boxes, BoxLayout.Y_AXIS));
        boxes.add(autostartBox);
        boxes.add(awakeBox);
        updateBox = new JCheckBox("Keep the relay up to date by itself", autoUpdate());
        updateBox.addActionListener(e -> {
            boolean on = updateBox.isSelected();
            work.execute(() -> { cfg.setProperty("autoUpdate", "" + on); save(); if (on) checkForUpdate("switched on"); });
        });
        boxes.add(updateBox);
        updateState = new JLabel(" ");
        boxes.add(updateState);
        row(steps, c, 2, "3", "Keep it running", boxes, null);
        p.add(left(steps));
        p.add(Box.createVerticalStrut(12));

        JLabel a = new JLabel("Address for the app");
        a.setFont(a.getFont().deriveFont(Font.BOLD));
        p.add(left(a));
        p.add(Box.createVerticalStrut(4));
        address = new JTextField(26);
        address.setEditable(false);
        address.setFont(new Font(Font.MONOSPACED, Font.BOLD, address.getFont().getSize() + 3));
        checkButton = new JButton("Check");
        checkButton.addActionListener(e -> { address2.setText(html("Checking…", DIM)); work.execute(this::checkAddress); });
        copyButton = new JButton("Copy");
        copyButton.addActionListener(e -> {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(address.getText()), null);
            copyButton.setText("Copied ✓");
            Timer t = new Timer(2000, ev -> copyButton.setText("Copy"));
            t.setRepeats(false);
            t.start();
        });
        JPanel ar = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        ar.add(address);
        ar.add(Box.createHorizontalStrut(6));
        ar.add(copyButton);
        ar.add(Box.createHorizontalStrut(6));
        ar.add(checkButton);
        p.add(left(ar));
        typedRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        typedRow.add(new JLabel("Your home's public IPv4 address (from the router's page):  "));
        typedV4 = new JTextField(cfg.getProperty("publicV4", ""), 14);
        typedRow.add(typedV4);
        typedRow.add(Box.createHorizontalStrut(6));
        JButton useTyped = new JButton("Use it");
        useTyped.addActionListener(e -> {
            String t = typedV4.getText().trim();
            if (!t.isEmpty() && !RouterSetup.isPublicIpv4(t)) {
                JOptionPane.showMessageDialog(frame, "\"" + t + "\" isn't a public IPv4 address (it looks like 203.0.113.5, and isn't one starting "
                        + "with 10., 192.168. or 172.16–31.). Look for \"WAN IP\", \"Public IP\" or \"Internet IP\" on the router's status page.");
                return;
            }
            cfg.setProperty("publicV4", t);
            cfg.setProperty("address", bestAddress());
            work.execute(this::save);
            update();
        });
        typedRow.add(useTyped);
        p.add(left(typedRow));
        address2 = wrap(" ", DIM);
        p.add(left(address2));
        p.add(Box.createVerticalStrut(6));
        addressNote = wrap("On one phone: Settings → Stay in sync when apart → Relay computer. Paste the address, tap Save, then "
                + "Check relay (try it on mobile data, not your home Wi-Fi). Your partner's phone gets it by itself when you pair.", null);
        p.add(left(addressNote));
        p.add(Box.createVerticalStrut(14));

        // Who may use it (2.7): the relay key, private mode, and the owner's remote-control code.
        JLabel who = new JLabel("Who may use it");
        who.setFont(who.getFont().deriveFont(Font.BOLD));
        p.add(left(who));
        p.add(Box.createVerticalStrut(4));
        privateBox = new JCheckBox("Private: only phones that know this relay's key");
        privateBox.addActionListener(e -> {
            boolean on = privateBox.isSelected();
            if (on) {
                PupRelay r = relay;
                int[] now = r == null ? new int[]{0, 0} : r.keyedAndPlainNow();
                int ok = JOptionPane.showConfirmDialog(frame, "<html><body style='width:380px'>Only phones that know the relay key may use it then. "
                        + "Phones on Pup Tracker 2.7 or newer learn the key by themselves: the owner's phone gets it with the remote-control code "
                        + "below, and partners' phones get it from each other when they sync."
                        + (now[1] > 0 ? "<br><br>" + now[1] + (now[1] == 1 ? " phone is" : " phones are") + " connected without the key right now. "
                            + "They're disconnected; ones that have learned the key come straight back, older apps can't until they update "
                            + "(app updates from this relay keep working)." : "")
                        + "</body></html>", "Make the relay private?", JOptionPane.OK_CANCEL_OPTION);
                if (ok != JOptionPane.OK_OPTION) { privateBox.setSelected(false); return; }
            }
            work.execute(() -> setPrivate(on));
        });
        p.add(left(privateBox));
        accessState = wrap(" ", DIM);
        p.add(left(accessState));
        p.add(Box.createVerticalStrut(6));

        JPanel kr = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        kr.add(new JLabel("Relay key:  "));
        keyField = new JTextField(19);
        keyField.setEditable(false);
        keyField.setFont(new Font(Font.MONOSPACED, Font.PLAIN, keyField.getFont().getSize() + 1));
        kr.add(keyField);
        kr.add(Box.createHorizontalStrut(6));
        copyKeyButton = new JButton("Copy address with key");
        copyKeyButton.addActionListener(e -> copy(copyKeyButton, "Copy address with key", bestAddress() + "#" + keyField.getText()));
        kr.add(copyKeyButton);
        p.add(left(kr));
        p.add(left(wrap("Give the address with the key only to people you'd let use this relay. Typed into the app's relay address box, "
                + "it lets that phone in when the relay is private. To change the key: delete relay-key.txt in the data folder and "
                + "restart the relay (phones then need the new one).", DIM)));
        p.add(Box.createVerticalStrut(8));

        JPanel cr = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        cr.add(new JLabel("Remote-control code:  "));
        adminField = new JTextField(19);
        adminField.setEditable(false);
        adminField.setFont(new Font(Font.MONOSPACED, Font.PLAIN, adminField.getFont().getSize() + 1));
        cr.add(adminField);
        cr.add(Box.createHorizontalStrut(6));
        showAdminButton = new JButton("Show");
        showAdminButton.addActionListener(e -> { boolean show = "Show".equals(showAdminButton.getText()); showAdminButton.setText(show ? "Hide" : "Show"); update(); });
        cr.add(showAdminButton);
        cr.add(Box.createHorizontalStrut(6));
        copyAdminButton = new JButton("Copy");
        copyAdminButton.addActionListener(e -> copy(copyAdminButton, "Copy", adminCode));
        cr.add(copyAdminButton);
        p.add(left(cr));
        p.add(left(wrap("For your own phone only: Settings → Stay in sync when apart → Set up or test a relay computer → Run this relay "
                + "yourself? Type it there once to check on the relay, restart it and make it private from your phone.", DIM)));
        p.add(Box.createVerticalStrut(14));

        JPanel bottom = new JPanel(new BorderLayout());
        remove = small("Remove setup…");
        remove.addActionListener(e -> {
            int ok = JOptionPane.showConfirmDialog(frame, "Stop the relay and undo the setup (startup, router forward, firewall rule)?\n"
                    + "Your phones won't be able to sync through this computer until it's set up again.", "Remove setup", JOptionPane.OK_CANCEL_OPTION);
            if (ok == JOptionPane.OK_OPTION) work.execute(this::removeSetup);
        });
        bottom.add(remove, BorderLayout.WEST);
        JButton hide = new JButton("Close window (keeps running)");
        hide.addActionListener(e -> closeWindow());
        bottom.add(hide, BorderLayout.EAST);
        p.add(left(bottom));

        frame.setContentPane(p);
        frame.pack();
        frame.setMinimumSize(new Dimension(frame.getWidth(), frame.getHeight()));
        frame.setLocationRelativeTo(null);
        new Timer(3000, e -> { if (frame.isVisible()) updateStatus(); }).start();
        update();
    }

    void update() {
        announce();
        if (frame == null) return;
        boolean done = setupDone();
        setupButton.setText(busy ? "Working…" : done ? "Run setup again" : "Set it up for me");
        setupButton.setEnabled(!busy);
        fwButton.setEnabled(!busy && WINDOWS);
        routerButton.setEnabled(!busy);
        updateStatus();
        if (updateState != null) updateState.setText(html("Relay " + PupRelay.VERSION + (updateNote.isEmpty() ? "" : " · " + updateNote), DIM));

        String fw = cfg.getProperty("firewall", "");
        if (!WINDOWS) say(fwState, DIM, "Not needed here");
        else if ("ok".equals(fw)) { say(fwState, OK, "✓ Allowed (only this program, only TCP " + firewallPorts().replace(",", " and ") + ")"); fwButton.setText("Allow again"); }
        else if ("ports".equals(fw)) {
            say(fwState, WARN, "Port " + PupRelay.WEB_PORT + " isn't allowed yet (for networks that block other ports). Click Allow, then Yes on the Windows prompt.");
            fwButton.setText("Allow");
        }
        else if ("blocked".equals(fw)) say(fwState, BAD, "✗ Windows is blocking the relay. Click Allow.");
        else if (done) say(fwState, WARN, "Not allowed yet. Click Allow, then Yes on the Windows prompt.");
        else say(fwState, DIM, "Not done yet");

        String note = cfg.getProperty("routerNote", "");
        if (forwarded) {
            say(routerState, OK, "✓ Forwards port " + port + " to this computer" + (v6Opened ? ", IPv6 opened too" : ""));
        } else if (reachedFromOutside()) {
            // No automatic setup, but phones get in from the internet: the port was forwarded by hand, and it works (2.9.5).
            say(routerState, OK, "✓ Phones reach the relay from the internet (port " + port + " is forwarded on the router)");
        } else if (note.startsWith("conflict:")) {
            say(routerState, BAD, "✗ Port " + port + " on the router already goes to another device (" + note.substring(9)
                    + "). Remove that forward in the router's settings, then Try again.");
        } else if (note.startsWith("refused:")) {
            say(routerState, WARN, "The router didn't allow automatic setup. Click \"Do it myself…\" for the steps.");
        } else if (done && router == null) {
            say(routerState, WARN, "Couldn't find automatic setup on your router (it may be switched off). Click \"Do it myself…\".");
        } else if (!done) {
            say(routerState, DIM, "Not done yet");
        } else {
            say(routerState, DIM, "Set up by hand");
        }

        String best = bestAddress();
        address.setText(best.isEmpty() ? (busy ? "…" : "") : best);
        copyButton.setEnabled(!best.isEmpty());
        checkButton.setEnabled(!best.isEmpty() && !busy && relay != null);
        // The router can't tell us the public address: let the person type it (it's on the router's status page).
        typedRow.setVisible(done && !RouterSetup.isPublicIpv4(v4));
        remove.setVisible(done);
        remove.setEnabled(!busy);
        boolean cgnat = router != null && !v4.isEmpty() && !RouterSetup.isPublicIpv4(v4);
        if (best.isEmpty()) {
            address2.setText(html(done ? "Couldn't find this home's public address. Type it in the box below: the router's status page shows it "
                    + "as \"WAN IP\", \"Public IP\" or \"Internet IP\"." : "It shows here after setup.", DIM));
        } else if (!best.startsWith("[")) {
            address2.setText(html(v6.isEmpty() ? " " : "Also works where IPv6 is allowed: [" + v6 + "]:" + port, DIM));
        } else if (cgnat) {
            address2.setText(html("Your internet provider doesn't give this home its own IPv4 address, so phones reach it over IPv6. "
                    + "If they can't, your router's IPv6 firewall needs to allow port " + port + " for this computer.", WARN));
        } else {
            address2.setText(html("This is the computer's IPv6 address. If you forwarded port " + port + " on the router by hand, type the "
                    + "home's public IPv4 address below instead: it works on more networks.", DIM));
        }
        frame.pack();
    }

    void copy(JButton b, String label, String text) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        b.setText("Copied ✓");
        Timer t = new Timer(2000, ev -> b.setText(label));
        t.setRepeats(false);
        t.start();
    }

    /** The private setting, key and code, and who's connected with and without the key. */
    void updateAccess() {
        if (privateBox == null) return;
        PupRelay r = relay;
        boolean on = r != null && r.privateOnly;
        String key = r == null ? "" : r.relayKeyCode();
        privateBox.setEnabled(r != null && !key.isEmpty());
        if (privateBox.isSelected() != on) privateBox.setSelected(on);
        if (!key.equals(keyField.getText())) keyField.setText(key);
        copyKeyButton.setEnabled(!key.isEmpty() && !bestAddress().isEmpty());
        boolean show = "Hide".equals(showAdminButton.getText());
        String code = adminCode == null ? "" : adminCode;
        String shown = code.isEmpty() ? "" : show ? code : "••••-••••-••••-••••";
        if (!shown.equals(adminField.getText())) adminField.setText(shown);
        copyAdminButton.setEnabled(!code.isEmpty());
        showAdminButton.setEnabled(!code.isEmpty());
        if (r == null) { accessState.setText(html(" ", DIM)); return; }
        int[] now = r.keyedAndPlainNow();
        String text = (on ? "Private. " : "Open to any Pup Tracker phone that knows the address (messages stay locked either way). ")
                + "Connected now: " + now[0] + " with the key, " + now[1] + " without.";
        accessState.setText(html(text, on ? OK : DIM));
    }

    /** How long a phone coming in from the internet counts as proof that the router forwards the port. */
    static final long OUTSIDE_PROOF_MS = 7L * 24 * 3600_000;
    private boolean shownReached;

    /**
     * Whether a phone's line came in from the internet in the last week (remembered across restarts in the settings,
     * written at most once an hour).
     */
    boolean reachedFromOutside() {
        PupRelay r = relay;
        long seen = r == null ? 0 : r.lastLineFromInternetV4, kept = 0;
        try { kept = Long.parseLong(cfg.getProperty("outsideAt", "0")); } catch (NumberFormatException ignored) { }
        if (seen > kept + 3600_000) { cfg.setProperty("outsideAt", String.valueOf(seen)); save(); kept = seen; }
        return System.currentTimeMillis() - Math.max(seen, kept) < OUTSIDE_PROOF_MS;
    }

    void updateStatus() {
        updateAccess();
        if (reachedFromOutside() != shownReached) { shownReached = !shownReached; update(); return; }
        PupRelay r = relay;
        if (!relayProblem.isEmpty()) say(status, BAD, "● Not running. " + relayProblem);
        else if (r == null) say(status, DIM, setupDone() ? "● Starting…" : "● Not set up yet");
        else {
            int lines = r.phoneLines(), kept = r.keptMessages(); // 2.9.10: left-over connections of the same phone don't count
            say(status, OK, "● Running · " + (lines == 0 ? "no phones connected right now" : lines + (lines == 1 ? " phone" : " phones") + " connected")
                    + (kept > 0 ? " · " + kept + (kept == 1 ? " message" : " messages") + " waiting for a phone" : ""));
        }
        if (tray != null) tray.setToolTip(r != null ? "Pup Tracker relay: running" : "Pup Tracker relay: not running");
        if (whoOpen && whoList != null) {
            final String html = whoHtml(r);
            ui(() -> whoList.setText(html));
        }
    }

    /** The "Who's connected" list (2.9.10): one row per phone connection, named by the owner's phone when it can. */
    public static String whoHtml(PupRelay r) {
        StringBuilder b = new StringBuilder("<html><div style='width:420px'>");
        if (r == null) return b.append("<span style='color:#666666'>The relay isn't running.</span></div></html>").toString();
        java.util.List<PupRelay.Connection> cs = r.connections();
        long now = System.currentTimeMillis();
        if (cs.isEmpty()) b.append("<span style='color:#666666'>No phones are connected right now.</span><br>");
        for (PupRelay.Connection c : cs) {
            String name = c.name.isEmpty() ? "A phone without a name" : esc(c.name);
            b.append(c.leftOver || c.waiting ? "<span style='color:#666666'>○ " : "<span style='color:#2E7D32'>● </span><span>")
                    .append("<b>").append(name).append("</b>")
                    .append(" · connected ").append(howLong(now - c.since)).append(" · from ").append(esc(c.from)).append("</span>");
            if (c.leftOver) b.append("<br><span style='color:#666666'>&nbsp;&nbsp;&nbsp;left over from an earlier connection of the same phone; it closes by itself</span>");
            else if (c.waiting) b.append("<br><span style='color:#B26A00'>&nbsp;&nbsp;&nbsp;not answering: its network may have dropped it (it's closed after 45 s)</span>");
            b.append("<br>");
        }
        b.append("<span style='color:#666666'>").append(r.namesKnown() == 0
                ? "Names show once the phone with this relay's remote-control code (saved in the app under <i>Run this relay yourself?</i>) "
                    + "opens Pup Tracker 2.20.6 or newer."
                : "Names come from the phone with the remote-control code, as its app shows them. A phone without a name isn't paired "
                    + "with that phone (or hasn't connected since).").append("</span>");
        return b.append("</div></html>").toString();
    }

    static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    static String howLong(long ms) {
        long m = Math.max(0, ms / 60_000);
        if (m < 1) return "just now";
        if (m < 60) return "for " + m + " min";
        long h = m / 60;
        if (h < 24) return "for " + h + " h " + (m % 60) + " min";
        return "for " + (h / 24) + " d " + (h % 24) + " h";
    }

    void showManual() {
        String gw = gateway.isEmpty() ? "your router's address" : "http://" + gateway + "/";
        String me = localV4.isEmpty() ? "this computer's address" : localV4;
        String text = "<html><body style='width:430px'>"
                + "<p><b>Forward the relay's port on your router</b></p>"
                + "<ol>"
                + "<li>Open your router's settings: in a web browser on this computer go to <b>" + gw + "</b>. The password is often on a sticker "
                + "on the router. Some internet providers do this in their phone app instead (look for <i>WiFi → Advanced settings</i>).</li>"
                + "<li>Find <b>Port forwarding</b> (sometimes under Advanced, NAT, Virtual servers or Firewall).</li>"
                + "<li>Add one: device <b>" + me + "</b> (or pick this computer from the list), protocol <b>TCP</b>, port <b>" + port
                + "</b> (outside and inside both " + port + ").</li>"
                + "<li>Save it. On the same router page, find this home's public IPv4 address (\"WAN IP\", \"Public IP\" or \"Internet IP\") "
                + "and type it into the box in this window, then click <b>Check</b>.</li>"
                + "</ol>"
                + "<p>Tip: if the router can \"always give this device the same address\" (a <i>reserved IP</i> or <i>DHCP reservation</i>), turn "
                + "that on for this computer so the forward keeps working.</p>"
                + "<p>IPv6: if your router has an IPv6 firewall, allow incoming TCP " + port + " to this computer"
                + (v6.isEmpty() ? "" : " (<b>" + v6 + "</b>)") + ".</p>"
                + "</body></html>";
        JOptionPane.showMessageDialog(frame, text, "Do it yourself", JOptionPane.INFORMATION_MESSAGE);
    }

    void showWindow() {
        if (frame == null) return;
        update();
        frame.setVisible(true);
        frame.setExtendedState(JFrame.NORMAL);
        frame.toFront();
        frame.requestFocus();
    }

    void closeWindow() {
        if (tray != null && relay != null) {
            frame.setVisible(false);
            if (!toldAboutTray) {
                toldAboutTray = true;
                tray.displayMessage("Pup Tracker relay", "Still running. Its paw icon is here by the clock.", TrayIcon.MessageType.INFO);
            }
        } else if (relay == null) {
            quit();
        } else {
            int ok = JOptionPane.showConfirmDialog(frame, "Stop the relay? Your phones can't sync through this computer while it's stopped.",
                    "Stop the relay", JOptionPane.OK_CANCEL_OPTION);
            if (ok == JOptionPane.OK_OPTION) quit();
        }
    }

    void addTray() {
        if (!SystemTray.isSupported()) return;
        PopupMenu menu = new PopupMenu();
        MenuItem open = new MenuItem("Open");
        open.addActionListener(e -> showWindow());
        MenuItem stop = new MenuItem("Stop the relay");
        stop.addActionListener(e -> {
            showWindow();
            int ok = JOptionPane.showConfirmDialog(frame, "Stop the relay? Your phones can't sync through this computer while it's stopped.\n"
                    + "Open PupRelay again to restart it.", "Stop the relay", JOptionPane.OK_CANCEL_OPTION);
            if (ok == JOptionPane.OK_OPTION) quit();
        });
        menu.add(open);
        menu.addSeparator();
        menu.add(stop);
        TrayIcon t = new TrayIcon(icon(64), "Pup Tracker relay", menu);
        t.setImageAutoSize(true);
        t.addActionListener(e -> showWindow());
        t.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getButton() == MouseEvent.BUTTON1 && e.getClickCount() == 1) showWindow(); }
        });
        try { SystemTray.getSystemTray().add(t); tray = t; } catch (AWTException e) { log("No tray icon: " + e.getMessage()); }
    }

    void notifyChange(String now) {
        log("The relay's address changed to " + now);
        ui(() -> {
            if (tray != null) tray.displayMessage("Pup Tracker relay: new address",
                    "Your home's internet address changed. Put " + now + " in the app (Settings → Relay computer) on one phone.", TrayIcon.MessageType.WARNING);
            else showWindow();
        });
    }

    // ================================================================= small helpers

    static void row(JPanel panel, GridBagConstraints c, int y, String n, String name, Component state, Component button) {
        c.gridy = y;
        c.gridx = 0; c.weightx = 0;
        JLabel num = new JLabel(n);
        num.setFont(num.getFont().deriveFont(Font.BOLD, num.getFont().getSize2D() + 4f));
        num.setForeground(new Color(0x8E4AA0));
        panel.add(num, c);
        c.gridx = 1;
        JPanel col = new JPanel();
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
        JLabel l = new JLabel(name);
        l.setFont(l.getFont().deriveFont(Font.BOLD));
        col.add(left(l));
        col.add(left((javax.swing.JComponent) state));
        if (button != null) { col.add(Box.createVerticalStrut(4)); col.add(left((javax.swing.JComponent) button)); }
        c.weightx = 1;
        panel.add(col, c);
    }

    static <T extends javax.swing.JComponent> T left(T comp) {
        comp.setAlignmentX(Component.LEFT_ALIGNMENT);
        return comp;
    }

    static JButton small(String text) {
        JButton b = new JButton(text);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    static JLabel wrap(String text, Color color) {
        return new JLabel(html(text, color));
    }

    static String html(String text, Color color) {
        String t = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String col = color == null ? "" : String.format("color:#%06x;", color.getRGB() & 0xFFFFFF);
        return "<html><div style='width:440px;" + col + "'>" + t + "</div></html>";
    }

    static void say(JLabel l, Color color, String text) {
        SwingUtilities.invokeLater(() -> { if (l != null) l.setText(html(text, color)); });
    }

    static void ui(Runnable r) { SwingUtilities.invokeLater(r); }

    static void log(String m) {
        System.out.println(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "  " + m);
    }

    /** A PowerShell single-quoted string. */
    static String q(String s) { return "'" + s.replace("'", "''") + "'"; }

    static String encode(String script) { return Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE)); }

    /** Runs a PowerShell script (passed encoded, so nothing in it is reinterpreted); returns what it printed. */
    static String ps(String script, int seconds) {
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand",
                    encode("$ProgressPreference = 'SilentlyContinue'; " + script))
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = p.getInputStream()) { in.transferTo(b); } catch (IOException ignored) { }
            });
            reader.start();
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); return ""; }
            reader.join(2000);
            return b.toString(java.nio.charset.Charset.defaultCharset());
        } catch (IOException | InterruptedException e) {
            return "";
        }
    }

    /** Runs a script as administrator (Windows asks the person first). 0 = done, 1223 = they said no. */
    static int elevated(String script) {
        String body = "try { " + script + "; exit 0 } catch { exit 2 }";
        String outer = "try { $p = Start-Process powershell.exe -Verb RunAs -Wait -PassThru -WindowStyle Hidden "
                + "-ArgumentList '-NoProfile','-NonInteractive','-ExecutionPolicy','Bypass','-EncodedCommand','" + encode(body) + "'; "
                + "'code=' + $p.ExitCode } catch { 'code=1223' }";
        String out = ps(outer, 600);
        int i = out.lastIndexOf("code=");
        if (i < 0) return -1;
        try { return Integer.parseInt(out.substring(i + 5).trim().split("\\s")[0]); } catch (NumberFormatException e) { return -1; }
    }

    // ================================================================= the icon (the app's paw)

    static Image icon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        double s = size / 72.0; // the app icon's visible 72 units (18..90 of 108)
        g.scale(s, s);
        g.translate(-18, -18);
        g.setColor(new Color(0x2B1C36));
        g.fill(new RoundRectangle2D.Double(18, 18, 72, 72, 18, 18));
        g.setColor(new Color(0x3A2550));
        g.fill(new Ellipse2D.Double(18, 18, 72, 72));
        g.setColor(new Color(0xE6A4EF));
        g.fill(new Ellipse2D.Double(40, 50, 28, 24));
        for (double[] t : new double[][] { { 38, 46 }, { 48, 37 }, { 60, 37 }, { 70, 46 } }) g.fill(new Ellipse2D.Double(t[0] - 6.5, t[1] - 6.5, 13, 13));
        if (size >= 32) {
            g.setColor(new Color(0xA9E8C2));
            g.setStroke(new BasicStroke(3f));
            g.fillRect(47, 73, 14, 3);
        }
        g.dispose();
        return img;
    }

    /** Writes a Windows .ico (PNG images inside, which Windows Vista and newer read) for the build. */
    static void writeIco(File f) throws IOException {
        int[] sizes = { 16, 24, 32, 48, 64, 128, 256 };
        List<byte[]> pngs = new ArrayList<>();
        for (int s : sizes) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            ImageIO.write((BufferedImage) icon(s), "png", b);
            pngs.add(b.toByteArray());
        }
        try (DataOutputStream o = new DataOutputStream(new FileOutputStream(f))) {
            o.write(le16(0)); o.write(le16(1)); o.write(le16(sizes.length));
            int offset = 6 + 16 * sizes.length;
            for (int i = 0; i < sizes.length; i++) {
                int s = sizes[i];
                o.write(s >= 256 ? 0 : s); o.write(s >= 256 ? 0 : s); o.write(0); o.write(0);
                o.write(le16(1)); o.write(le16(32));
                o.write(le32(pngs.get(i).length)); o.write(le32(offset));
                offset += pngs.get(i).length;
            }
            for (byte[] p : pngs) o.write(p);
        }
    }

    static byte[] le16(int v) { return new byte[] { (byte) v, (byte) (v >> 8) }; }
    static byte[] le32(int v) { return new byte[] { (byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24) }; }

    // ================================================================= one at a time, and the log

    /** Opening PupRelay again while it runs brings up its window instead of starting a second one. */
    static final class Instance {
        static boolean showOther(File dir) {
            File f = new File(dir, "running.txt");
            if (!f.isFile()) return false;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.US_ASCII))) {
                String[] parts = r.readLine().trim().split(" ");
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(parts[0])), 1000);
                    s.setSoTimeout(2000);
                    s.getOutputStream().write((parts[1] + "\n").getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    return s.getInputStream().read() == 'K';
                }
            } catch (IOException | RuntimeException e) {
                return false; // left over from before: nothing is running
            }
        }

        static void listen(File dir, Runnable show) {
            try {
                ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
                byte[] t = new byte[16];
                new SecureRandom().nextBytes(t);
                String token = Base64.getUrlEncoder().withoutPadding().encodeToString(t);
                Files.write(new File(dir, "running.txt").toPath(), (ss.getLocalPort() + " " + token + "\n").getBytes(StandardCharsets.US_ASCII));
                Thread th = new Thread(() -> {
                    while (true) {
                        try (Socket s = ss.accept()) {
                            s.setSoTimeout(2000);
                            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                            String line = r.readLine();
                            if (token.equals(line)) { s.getOutputStream().write('K'); show.run(); }
                        } catch (IOException ignored) { }
                    }
                }, "relay-instance");
                th.setDaemon(true);
                th.start();
            } catch (IOException e) {
                log("Couldn't watch for a second start: " + e.getMessage());
            }
        }
    }

    /** relay.log, moved to relay.old.log when it passes 1 MB, so it never grows without end. */
    static final class LogFile extends OutputStream {
        static final long MAX = 1 << 20;
        final File file;
        OutputStream out;
        long size;

        LogFile(File file) throws IOException {
            this.file = file;
            open();
        }

        private void open() throws IOException {
            out = new FileOutputStream(file, true);
            size = file.length();
        }

        @Override public synchronized void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            if (size + len > MAX) {
                out.close();
                File old = new File(file.getParentFile(), "relay.old.log");
                Files.move(file.toPath(), old.toPath(), StandardCopyOption.REPLACE_EXISTING);
                open();
            }
            out.write(b, off, len);
            size += len;
        }

        @Override public synchronized void flush() throws IOException { out.flush(); }
    }
}
