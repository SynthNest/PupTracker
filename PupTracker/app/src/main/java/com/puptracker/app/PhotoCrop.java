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
 * Also makes the larger, uncropped photos used as task proof.
 */
final class PhotoCrop {
    static final int SIZE = 160;
    /** Must match LIMITS.photo in core.js. */
    static final int MAX_DATA_URL = 60000;
    private static final long MAX_DECODED_PIXELS = 16_000_000L;

    private PhotoCrop() { }

    static String toDataUrl(ContentResolver cr, Uri uri) throws IOException {
        int[] orientation = new int[1];
        Bitmap src = decode(cr, uri, sampleSize(dims(cr, uri)), orientation);
        return encode(crop(src, orientation[0]));
    }

    /** Longest side of a proof photo: plenty to see a tidied room, small enough to send quickly. */
    static final int PROOF_SIDE = 1600;

    /** A proof photo: upright, at most PROOF_SIDE px on its long side, as JPEG bytes under the size limit. */
    static byte[] toProofJpeg(ContentResolver cr, Uri uri) throws IOException {
        int[] d = dims(cr, uri);
        int sample = 1;
        while (Math.max(d[0], d[1]) / (sample * 2) >= PROOF_SIDE) sample *= 2;
        while ((long) d[0] * d[1] / ((long) sample * sample) > MAX_DECODED_PIXELS) sample *= 2;
        int[] orientation = new int[1];
        Bitmap src = decode(cr, uri, sample, orientation);
        Bitmap up = upright(src, orientation[0]);
        float scale = Math.min(1f, PROOF_SIDE / (float) Math.max(up.getWidth(), up.getHeight()));
        if (scale < 1f) up = Bitmap.createScaledBitmap(up, Math.round(up.getWidth() * scale), Math.round(up.getHeight() * scale), true);
        Bitmap out = Bitmap.createBitmap(up.getWidth(), up.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(0xFF241A2D);
        canvas.drawBitmap(up, 0, 0, null);
        for (int q : new int[]{82, 70, 55}) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, q, buf);
            if (buf.size() <= com.puptracker.app.sync.ProofFiles.MAX_PHOTO_BYTES) return buf.toByteArray();
        }
        throw new IOException("too large");
    }

    private static int[] dims(ContentResolver cr, Uri uri) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("unreadable");
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IOException("not an image");
        return new int[]{bounds.outWidth, bounds.outHeight};
    }

    private static int sampleSize(int[] d) { return sampleSize(d[0], d[1]); }

    // The framework ExifInterface is only used on API 24+ to read the orientation tag; any failure is ignored.
    @android.annotation.SuppressLint("ExifInterface")
    private static Bitmap decode(ContentResolver cr, Uri uri, int sample, int[] orientationOut) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap src;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("unreadable");
            src = BitmapFactory.decodeStream(in, null, opts);
        }
        if (src == null) throw new IOException("not an image");
        orientationOut[0] = 1;
        if (Build.VERSION.SDK_INT >= 24) {
            try (InputStream in = cr.openInputStream(uri)) {
                if (in != null) orientationOut[0] = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            } catch (Exception ignored) { /* no EXIF: keep as is */ }
        }
        return src;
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
        Bitmap upright = upright(src, orientation);
        int w = upright.getWidth(), h = upright.getHeight(), side = Math.min(w, h);
        int x = (w - side) / 2;
        int y = h > w ? Math.round((h - side) * 0.35f) : (h - side) / 2;
        Bitmap square = Bitmap.createBitmap(upright, x, y, side, side);
        return Bitmap.createScaledBitmap(square, SIZE, SIZE, true);
    }

    static Bitmap upright(Bitmap src, int orientation) {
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
        return m.isIdentity() ? src : Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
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
