package com.puptracker.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GpxFolderTest {
    @Test public void theFolderOfAPickedFile() {
        assertEquals("primary:Download/Walks", GpxFolder.of(GpxFolder.STORAGE, "primary:Download/Walks/river.gpx"));
        assertEquals("primary:Documents", GpxFolder.of(GpxFolder.STORAGE, "primary:Documents/a.b.gpx"));
        assertEquals("primary:", GpxFolder.of(GpxFolder.STORAGE, "primary:river.gpx"));
        assertEquals("1A2B-3C4D:GPX", GpxFolder.of(GpxFolder.STORAGE, "1A2B-3C4D:GPX/river.gpx")); // an SD card
        // Picked through "Downloads": by path when the id has one, else Downloads itself.
        assertEquals("primary:Download/Walks", GpxFolder.of(GpxFolder.DOWNLOADS, "raw:/storage/emulated/0/Download/Walks/river.gpx"));
        assertEquals(GpxFolder.FIRST, GpxFolder.of(GpxFolder.DOWNLOADS, "msf:1234"));
    }

    @Test public void unknownPlacesKeepTheOldFolder() {
        assertEquals("", GpxFolder.of("com.google.android.apps.docs.storage", "acc=1;doc=2"));
        assertEquals("", GpxFolder.of(GpxFolder.STORAGE, "nonsense"));
        assertEquals("", GpxFolder.of(null, "x"));
        assertEquals("", GpxFolder.of(GpxFolder.STORAGE, null));
    }
}
