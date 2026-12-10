package com.puptracker.relay.setup;

import com.puptracker.relay.PupRelay;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * What PupRelay.exe runs first (2.13, relay 2.9.0). Updates are downloaded by RelayApp into the "app" folder in the data
 * folder: PupRelay-VERSION.jar with the signed relay-latest.txt it came with (PupRelay-VERSION.txt and .txt.sig). This
 * starts the newest of them that is newer than the relay built into the exe, after checking its signature and its
 * SHA-256 again; otherwise the built-in one. The program folder itself is never changed.
 *
 * <p>A version that never gets its relay going (RelayApp writes ok-VERSION once it listens) is marked bad-VERSION at the
 * next start and not used again: the computer goes back to the built-in relay and stays there until a newer release.
 */
public final class Launcher {
    /** Raised when the way updates are started changes; a release that needs more says so (minLauncher). */
    public static final int VERSION = 1;

    public static void main(String[] args) throws Exception {
        System.setProperty("puprelay.launcher", String.valueOf(VERSION));
        File data = null;
        for (int i = 0; i + 1 < args.length; i++) if ("--data".equals(args[i])) data = new File(args[i + 1]);
        File app = null;
        try { // anything at all goes wrong here: the built-in relay still starts
            if (data == null) data = RelayApp.defaultDataDir();
            app = new File(data, "app");
            if (runUpdate(app, args)) return;
        } catch (Throwable t) {
            if (app != null) note(app, "couldn't start an update: " + t);
        }
        RelayApp.main(args);
    }

    /** Start the newest good update, if there is one. True when it ran. */
    static boolean runUpdate(File app, String[] args) throws Exception {
        if (!app.isDirectory()) return false;
        String base = PupRelay.updateBase();
        PupRelay.Update best = null;
        File bestJar = null;
        File[] files = app.listFiles();
        if (files == null) return false;
        for (File f : files) {
            String n = f.getName();
            if (!n.startsWith("PupRelay-") || !n.endsWith(".jar")) continue;
            String v = n.substring("PupRelay-".length(), n.length() - 4);
            if (!v.matches("^[0-9]{1,4}(\\.[0-9]{1,4}){1,3}$") || PupRelay.compareVersions(v, PupRelay.VERSION) <= 0) continue;
            if (new File(app, "bad-" + v).exists()) continue;
            File txt = new File(app, "PupRelay-" + v + ".txt"), sig = new File(app, "PupRelay-" + v + ".txt.sig");
            if (!txt.isFile() || !sig.isFile()) continue;
            PupRelay.Update u = PupRelay.Update.parse(Files.readAllBytes(txt.toPath()), Files.readAllBytes(sig.toPath()), PupRelay.UPDATE_KEY, base);
            if (u == null || !v.equals(u.version) || u.minLauncher > VERSION || !u.matches(f)) { note(app, "skipped " + n + ": not a signed, matching update"); continue; }
            if (best == null || PupRelay.compareVersions(v, best.version) > 0) { best = u; bestJar = f; }
        }
        if (best == null) return false;
        String v = best.version;
        File ok = new File(app, "ok-" + v), trying = new File(app, "trying-" + v);
        if (!ok.exists()) {
            // Started before and never got its relay going (3 times: once could be a busy port): don't loop on a
            // version that doesn't work here.
            int tries = 0;
            try { tries = Integer.parseInt(new String(Files.readAllBytes(trying.toPath()), StandardCharsets.US_ASCII).trim()); } catch (IOException | NumberFormatException ignored) { }
            if (tries >= 3) {
                touch(new File(app, "bad-" + v));
                if (!trying.delete()) trying.deleteOnExit();
                note(app, "relay " + v + " didn't start 3 times: using the built-in " + PupRelay.VERSION);
                return false;
            }
            try { Files.write(trying.toPath(), String.valueOf(tries + 1).getBytes(StandardCharsets.US_ASCII)); } catch (IOException ignored) { }
        }
        cleanUp(app, v);
        System.setProperty("puprelay.okFile", ok.getAbsolutePath());
        System.setProperty("puprelay.tryingFile", trying.getAbsolutePath());
        note(app, "starting relay " + v);
        URLClassLoader loader = new URLClassLoader(new URL[]{bestJar.toURI().toURL()}, ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        try {
            loader.loadClass("com.puptracker.relay.setup.RelayApp").getMethod("main", String[].class).invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            touch(new File(app, "bad-" + v));
            note(app, "relay " + v + " failed: " + e.getCause());
            Thread.currentThread().setContextClassLoader(Launcher.class.getClassLoader());
            return false;
        }
        return true;
    }

    /** Older downloaded versions aren't needed any more. */
    static void cleanUp(File app, String keep) {
        File[] files = app.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (!n.startsWith("PupRelay-") || n.endsWith(".log")) continue;
            String v = n.substring("PupRelay-".length()).replaceFirst("\\.(jar|txt|txt\\.sig|jar\\.part)$", "");
            if (!v.matches("^[0-9]{1,4}(\\.[0-9]{1,4}){1,3}$")) continue;
            if (PupRelay.compareVersions(v, keep) < 0 && !f.delete()) f.deleteOnExit();
        }
    }

    static void touch(File f) {
        try { if (!f.exists()) Files.write(f.toPath(), new byte[0]); } catch (IOException ignored) { }
    }

    /** A short log of what the starter did, in the app folder (kept small). */
    static void note(File app, String what) {
        try {
            if (!app.isDirectory() && !app.mkdirs()) return;
            File log = new File(app, "launcher.log");
            boolean append = log.length() < 64 * 1024;
            try (OutputStream o = new FileOutputStream(log, append)) {
                o.write((LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "  " + what + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) { }
    }
}
