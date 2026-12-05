package com.puptracker.app;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Turns a picture the user picked into a small square avatar: rotated upright, center-cropped
 * (a little above center for portraits, where faces usually are), 160 px, JPEG, as a data: URL.
 * Nothing leaves the phone except, later, inside the encrypted sync with the paired partner.
 */
final class PhotoCrop {
    static final int SIZE = 160;
    /** Must match LIMITS.photo in core.js. */
    static final int MAX_DATA_URL = 60000;
    private static final long MAX_DECODED_PIXELS = 16_000_000L;

    private PhotoCrop() { }

    // The framework ExifInterface is only used on API 24+ to read the orientation tag; any failure is ignored.
    @android.annotation.SuppressLint("ExifInterface")
    static String toDataUrl(ContentResolver cr, Uri uri) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("unreadable");
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IOException("not an image");
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
        Bitmap src;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("unreadable");
            src = BitmapFactory.decodeStream(in, null, opts);
        }
        if (src == null) throw new IOException("not an image");
        int orientation = 1;
        if (Build.VERSION.SDK_INT >= 24) {
            try (InputStream in = cr.openInputStream(uri)) {
                if (in != null) orientation = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            } catch (Exception ignored) { /* no EXIF: keep as is */ }
        }
        return encode(crop(src, orientation));
    }

    /** The largest power of two that still leaves the short side at least SIZE, within a pixel budget. */
    static int sampleSize(int w, int h) {
        int sample = 1;
        while (Math.min(w, h) / (sample * 2) >= SIZE) sample *= 2;
        while ((long) w * h / ((long) sample * sample) > MAX_DECODED_PIXELS) sample *= 2;
        return sample;
    }

    /** orientation is the EXIF orientation tag: 1 normal, 2 mirrored, 3 rotated 180, 6 rotated 90, 8 rotated 270, 4/5/7 mirrored too. */
    static Bitmap crop(Bitmap src, int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case 6: m.postRotate(90); break;
            case 3: m.postRotate(180); break;
            case 8: m.postRotate(270); break;
            case 2: m.postScale(-1, 1); break;
            case 4: m.postScale(1, -1); break;
            case 5: m.postRotate(90); m.postScale(-1, 1); break;
            case 7: m.postRotate(270); m.postScale(-1, 1); break;
            default: break;
        }
        Bitmap upright = m.isIdentity() ? src : Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
        int w = upright.getWidth(), h = upright.getHeight(), side = Math.min(w, h);
        int x = (w - side) / 2;
        int y = h > w ? Math.round((h - side) * 0.35f) : (h - side) / 2;
        Bitmap square = Bitmap.createBitmap(upright, x, y, side, side);
        return Bitmap.createScaledBitmap(square, SIZE, SIZE, true);
    }

    static String encode(Bitmap bmp) throws IOException {
        // An opaque background, so transparent PNGs don't turn black as JPEG.
        Bitmap out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(0xFF241A2D);
        c.drawBitmap(bmp, null, new android.graphics.Rect(0, 0, SIZE, SIZE), null);
        for (int q : new int[]{85, 70, 55, 40}) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, q, buf);
            String url = "data:image/jpeg;base64," + Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP);
            if (url.length() <= MAX_DATA_URL) return url;
        }
        throw new IOException("too large");
    }
}
