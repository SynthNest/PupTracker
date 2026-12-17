package com.puptracker.app.sync;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Proof photos and voice recordings for tasks, kept in the app's private storage only (never the
 * gallery, never backups). Each file is named by its id: "ph-…" is a JPEG photo, "au-…" an AAC
 * (.m4a) recording. Plain Java on a directory, so it is unit tested on the JVM.
 */
public final class ProofFiles {
    /** ph: a JPEG photo, au: a recording, im (2.25.0): a chat picture as it came (GIF, PNG or WebP sticker, JPEG). */
    public static final Pattern ID = Pattern.compile("^(ph|au|im)-[A-Za-z0-9_-]{8,40}$");
    public static final int MAX_PHOTO_BYTES = 3 * 1024 * 1024;
    public static final int MAX_AUDIO_BYTES = 6 * 1024 * 1024;
    /** The largest chat picture (a keyboard GIF): one relay letter holds it (see RelayLineTest). */
    public static final int MAX_IMAGE_BYTES = 6 * 1024 * 1024;
    private static final Object LOCK = new Object();

    private final File dir;

    public ProofFiles(File dir) { this.dir = dir; }

    public static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }
    public static boolean isPhoto(String id) { return id.startsWith("ph-"); }

    public static String newId(String prefix, SecureRandom random) {
        byte[] b = new byte[12];
        random.nextBytes(b);
        StringBuilder s = new StringBuilder(prefix).append('-');
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        for (byte x : b) s.append(alphabet.charAt(x & 63));
        return s.toString();
    }

    public static boolean isImage(String id) { return id.startsWith("im-"); }

    public static String mime(String id) { return isPhoto(id) ? "image/jpeg" : "audio/mp4"; }

    /** The type of a stored file: from its bytes for a chat picture (several kinds share "im-"). */
    public static String mime(String id, byte[] b) {
        if (!isImage(id)) return mime(id);
        String m = imageType(b);
        return m == null ? "application/octet-stream" : m;
    }

    /** "image/gif", "image/png", "image/webp" or "image/jpeg" from the first bytes, or null for anything else. */
    public static String imageType(byte[] b) {
        if (b == null || b.length < 12) return null;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return "image/gif";
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "image/jpeg";
        return null;
    }

    /** True when the bytes look like what the id says (a JPEG, or an MP4/M4A container) and fit the limit. */
    public static boolean looksRight(String id, byte[] b) {
        if (!validId(id) || b == null || b.length < 12) return false;
        if (isPhoto(id)) return b.length <= MAX_PHOTO_BYTES && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
        if (isImage(id)) return b.length <= MAX_IMAGE_BYTES && imageType(b) != null;
        return b.length <= MAX_AUDIO_BYTES && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    public File file(String id) {
        if (!validId(id)) throw new IllegalArgumentException("bad id");
        return new File(dir, id);
    }

    public boolean has(String id) { return validId(id) && file(id).isFile(); }

    /** The file's bytes, or null when it isn't here. */
    public byte[] read(String id) {
        if (!has(id)) return null;
        File f = file(id);
        long len = f.length();
        if (len > MAX_AUDIO_BYTES) return null;
        byte[] b = new byte[(int) len];
        try (InputStream in = new FileInputStream(f)) {
            int o = 0, n;
            while (o < b.length && (n = in.read(b, o, b.length - o)) > 0) o += n;
            return o == b.length ? b : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Store bytes under an id, atomically. Refuses anything that doesn't look like the id's kind. */
    public void write(String id, byte[] b) throws IOException {
        if (!looksRight(id, b)) throw new IOException("not a proof file");
        synchronized (LOCK) {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no storage");
            File tmp = new File(dir, id + ".part");
            try (OutputStream out = new FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(file(id))) { tmp.delete(); throw new IOException("couldn't save"); }
        }
    }

    /** A fresh path for a recording in progress; call {@link #adopt} when it is finished. */
    public File scratch(String id) {
        dir.mkdirs();
        return new File(dir, id + ".part");
    }

    /** Make a finished scratch file real, if it is a sound file of a sane size. */
    public boolean adopt(String id) {
        File tmp = new File(dir, id + ".part");
        byte[] head = new byte[12];
        try (InputStream in = new FileInputStream(tmp)) {
            if (in.read(head) < 12) { tmp.delete(); return false; }
        } catch (IOException e) { tmp.delete(); return false; }
        if (tmp.length() > MAX_AUDIO_BYTES || !(head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p')) { tmp.delete(); return false; }
        synchronized (LOCK) { return tmp.renameTo(file(id)); }
    }

    public void delete(String id) { if (validId(id)) { file(id).delete(); new File(dir, id + ".part").delete(); } }

    /** Ids of files stored here. */
    public List<String> list() {
        List<String> out = new ArrayList<>();
        String[] names = dir.list();
        if (names != null) for (String n : names) if (validId(n)) out.add(n);
        return out;
    }

    /** Delete every file not in keep and older than minAgeMs (so a hand-in being put together survives). Returns how many. */
    public int prune(Set<String> keep, long minAgeMs, long now) {
        int n = 0;
        String[] names = dir.list();
        if (names == null) return 0;
        for (String name : names) {
            String id = name.endsWith(".part") ? name.substring(0, name.length() - 5) : name;
            if (keep.contains(id)) continue;
            File f = new File(dir, name);
            if (now - f.lastModified() >= minAgeMs && f.delete()) n++;
        }
        return n;
    }
}
