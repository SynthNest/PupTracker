package com.puptracker.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The GPX files on the phone (2.23.0): found wherever they are, nothing else looked at. */
public class GpxFilesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File put(File root, String path, String text, long at) throws IOException {
        File f = new File(root, path);
        assertTrue(f.getParentFile().isDirectory() || f.getParentFile().mkdirs());
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(text.getBytes(StandardCharsets.UTF_8)); }
        assertTrue(f.setLastModified(at));
        return f;
    }

    private static List<String> names(List<File> l) { List<String> o = new ArrayList<>(); for (File f : l) o.add(f.getName()); return o; }

    @Test public void findsGpxFilesEverywhereNewestFirst() throws IOException {
        File phone = tmp.newFolder("phone"), card = tmp.newFolder("card");
        put(phone, "Download/old.gpx", "<gpx/>", 1_000_000);
        put(phone, "Documents/Walks 2.0/Hill.GPX", "<gpx/>", 5_000_000);
        put(phone, "Android/media/com.example.chat/Documents/sent.gpx", "<gpx/>", 3_000_000);
        put(phone, "Android/data/com.example/files/private.gpx", "<gpx/>", 9_000_000);
        put(phone, ".Trash/gone.gpx", "<gpx/>", 9_000_000);
        put(phone, "Download/.trashed-1-bin.gpx", "<gpx/>", 9_000_000);
        put(phone, "Download/empty.gpx", "", 9_000_000);
        put(phone, "Download/notes.txt", "gpx", 9_000_000);
        put(phone, "trips.gpx/inside.gpx", "<gpx/>", 2_000_000); // a folder with a file's name
        put(card, "a.gpx", "<gpx/>", 4_000_000);
        List<File> roots = Arrays.asList(phone, card), found = GpxFiles.find(roots, Long.MAX_VALUE);
        assertEquals(Arrays.asList("Hill.GPX", "a.gpx", "sent.gpx", "inside.gpx", "old.gpx"), names(found));
        assertEquals(0, GpxFiles.find(roots, 0).size()); // no time left: stops
    }

    @Test public void saysWhereAFileIs() {
        List<File> roots = Arrays.asList(new File("/storage/emulated/0"), new File("/storage/1A2B-3C4D"));
        // (compared with / whatever the PC running the test uses)
        if (File.separatorChar != '/') return;
        assertEquals("Download/Walks", GpxFiles.folder(new File("/storage/emulated/0/Download/Walks/a.gpx"), roots));
        assertEquals("", GpxFiles.folder(new File("/storage/emulated/0/a.gpx"), roots));
        assertEquals("SD card/Walks", GpxFiles.folder(new File("/storage/1A2B-3C4D/Walks/a.gpx"), roots));
        assertEquals("SD card", GpxFiles.folder(new File("/storage/1A2B-3C4D/a.gpx"), roots));
    }

    @Test public void theRoutesOwnName() {
        assertEquals("River loop", GpxFiles.titleIn("<gpx><metadata><name>River loop</name></metadata><trk><name>x</name>"));
        assertEquals("Evening & back", GpxFiles.titleIn("<gpx><metadata><author><name>Some App</name></author></metadata><wpt lat=\"1\" lon=\"2\"><name>Bench</name></wpt><trk>\n<name> Evening &amp;\n back </name>"));
        assertEquals("Hill <3", GpxFiles.titleIn("<gpx><trk><name><![CDATA[Hill <3]]></name>"));
        assertEquals("After", GpxFiles.titleIn("<gpx><wpt lat=\"1\" lon=\"2\"/><trk><name>After</name>"));
        assertEquals("cut off inside a marked place", "", GpxFiles.titleIn("<gpx><wpt lat=\"1\" lon=\"2\"><name>Bench</name>"));
        assertEquals("", GpxFiles.titleIn("<gpx><trk><trkseg>"));
        assertEquals(60, GpxFiles.titleIn("<name>" + new String(new char[200]).replace('\0', 'a') + "</name>").length());
    }

    @Test public void readsAFileAndRefusesAHugeOne() throws IOException {
        File f = put(tmp.getRoot(), "a.gpx", "<gpx>é</gpx>", 1_000_000);
        assertEquals("<gpx>é</gpx>", GpxFiles.read(f));
        assertNull(GpxFiles.read(new File(tmp.getRoot(), "none.gpx")));
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "rw")) { r.setLength(GpxFiles.MAX_BYTES + 1L); }
        assertNull(GpxFiles.read(f));
    }
}
