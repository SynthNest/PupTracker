package com.puptracker.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Lets the phone's camera app write one photo straight into this app's private cache, so a proof
 * picture never lands in the gallery. Not exported: the camera only gets a one-off grant for the
 * single URI below while it is taking the picture.
 */
public final class CaptureProvider extends ContentProvider {
    static Uri shotUri(android.content.Context c) { return Uri.parse("content://" + c.getPackageName() + ".capture/shot.jpg"); }

    static File shotFile(android.content.Context c) {
        File dir = new File(c.getCacheDir(), "capture");
        dir.mkdirs();
        return new File(dir, "shot.jpg");
    }

    @Override public boolean onCreate() { return true; }

    private File fileFor(Uri uri) throws FileNotFoundException {
        if (getContext() == null || !shotUri(getContext()).equals(uri)) throw new FileNotFoundException("no such file");
        return shotFile(getContext());
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.parseMode(mode));
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f;
        try { f = fileFor(uri); } catch (FileNotFoundException e) { return null; }
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{"shot.jpg", f.length()});
        return c;
    }

    @Override public String getType(Uri uri) { return getContext() != null && shotUri(getContext()).equals(uri) ? "image/jpeg" : null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
