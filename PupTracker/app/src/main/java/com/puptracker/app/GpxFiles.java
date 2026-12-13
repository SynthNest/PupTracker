package com.puptracker.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The GPX files on this phone (2.23.0), for the list both GPX buttons show. Android only lets an app see files other
 * apps saved after the person allows it ("All files access"; before Android 11 the storage permission). With it, this
 * only looks for names ending in .gpx, and reads those; it never changes a file, and nothing found leaves the phone.
 */
final class GpxFiles {
    static final int MAX_FILES = 500, MAX_BYTES = 10 * 1024 * 1024;
    static final long MAX_MS = 25_000;
    private static final int MAX_DEPTH = 14, HEAD = 16 * 1024;
    /** Kinds of files a phone has thousands of: never folders, so they aren't even looked at. */
    private static final Set<String> SKIP = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "dng",
            "mp4", "mov", "mkv", "3gp", "webm", "mp3", "m4a", "ogg", "opus", "aac", "wav", "flac", "pdf", "doc", "docx", "xls", "xlsx",
            "txt", "zip", "apk", "json", "db", "vcf", "thumb", "nomedia"));

    private GpxFiles() { }

    static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** The phone's storage and any SD card. */
    static List<File> roots(Context c) {
        List<File> out = new ArrayList<>();
        for (File f : c.getExternalFilesDirs(null)) { // …/Android/data/<app>/files on each of them
            if (f == null) continue;
            int at = f.getPath().indexOf("/Android/data/");
            if (at > 0) out.add(new File(f.getPath().substring(0, at)));
        }
        return out;
    }

    /** Every .gpx file under the roots, newest first; at most MAX_FILES, and it gives up looking at `until` (ms). */
    static List<File> find(List<File> roots, long until) {
        List<File> out = new ArrayList<>();
        for (File r : roots) walk(r, 0, out, until);
        final java.util.Map<File, Long> at = new java.util.HashMap<>(); // asked once: a file may change while sorting
        for (File f : out) at.put(f, f.lastModified());
        Collections.sort(out, (a, b) -> Long.compare(at.get(b), at.get(a)));
        return out.size() > MAX_FILES ? new ArrayList<>(out.subList(0, MAX_FILES)) : out;
    }

    private static void walk(File dir, int depth, List<File> out, long until) {
        if (depth > MAX_DEPTH || out.size() >= MAX_FILES * 4 || System.currentTimeMillis() > until) return;
        String[] names = dir.list();
        if (names == null) return;
        for (String n : names) {
            if (n.startsWith(".")) continue; // hidden: caches and the bin
            File f = new File(dir, n);
            // Other apps' private folders can't be opened by anyone; what they share is in Android/media.
            if (depth == 0 && n.equals("Android")) { walk(new File(f, "media"), depth + 2, out, until); continue; }
            int dot = n.lastIndexOf('.');
            String ext = dot < 0 ? "" : n.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (SKIP.contains(ext)) continue;
            if (ext.equals("gpx") && f.isFile()) { if (f.length() > 0) out.add(f); }
            else if (f.isDirectory()) walk(f, depth + 1, out, until);
        }
    }

    /** Where a file is, in words: "Download/Walks"; "SD card/Walks" when it isn't on the phone itself. */
    static String folder(File file, List<File> roots) {
        for (int i = 0; i < roots.size(); i++) {
            String root = roots.get(i).getPath() + "/", p = file.getPath();
            if (!p.startsWith(root)) continue;
            int end = p.lastIndexOf('/');
            String in = end < root.length() ? "" : p.substring(root.length(), end);
            return i == 0 ? in : in.isEmpty() ? "SD card" : "SD card/" + in;
        }
        return "";
    }

    /** The name a GPX file gives its route, from the start of the file, or "". */
    static String title(File f) {
        byte[] b = new byte[HEAD];
        int n = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            int k;
            while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k;
        } catch (IOException e) { return ""; }
        return titleIn(new String(b, 0, n, StandardCharsets.UTF_8));
    }

    // Whose file it is, and marked places, have names too: those aren't the route's.
    private static final Pattern OTHERS = Pattern.compile("<(author|wpt|rtept|trkpt)\\b[^>]*(?<!/)>.*?(</\\1>|\\z)", Pattern.DOTALL);
    private static final Pattern NAME = Pattern.compile("<name>\\s*(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?\\s*</name>", Pattern.DOTALL);

    static String titleIn(String xml) {
        Matcher m = NAME.matcher(OTHERS.matcher(xml).replaceAll(""));
        if (!m.find()) return "";
        String t = m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
                .replace("&amp;", "&").replaceAll("\\s+", " ").trim();
        return t.length() > 60 ? t.substring(0, 60).trim() : t;
    }

    /** A GPX file's text, or null when it can't be read or is larger than MAX_BYTES. */
    static String read(File f) {
        if (f.length() > MAX_BYTES) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) { buf.write(chunk, 0, n); if (buf.size() > MAX_BYTES) return null; }
            return buf.toString("UTF-8");
        } catch (IOException e) { return null; }
    }
}
