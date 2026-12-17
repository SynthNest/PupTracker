package com.puptracker.app;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;

/**
 * The app's page, able to take GIFs and stickers from the phone's own keyboard (2.25.0). Samsung Keyboard, Gboard
 * and others offer them through Android's "image keyboard" support (7.1+), but only to a text box that says it
 * accepts pictures. The page says so only while the chat's message box has the focus ({@link #setTakesImages}), so
 * other boxes stay plain text. The keyboard finds the GIF; this app only gets the finished file.
 */
public class KeyboardWebView extends WebView {
    /** Gets what the keyboard sent. Called on the main thread; must request and release the read permission. */
    public interface ImageListener { void onKeyboardImage(InputContentInfo info, int flags); }

    static final String[] TYPES = {"image/gif", "image/png", "image/webp", "image/jpeg"};

    private ImageListener listener;
    private volatile boolean takesImages;

    public KeyboardWebView(Context c) { super(c); }

    public void setImageListener(ImageListener l) { listener = l; }

    /** The chat's message box got or lost the focus: tell the keyboard again what it may send. */
    public void setTakesImages(boolean on) {
        if (takesImages == on) return;
        takesImages = on;
        if (Build.VERSION.SDK_INT < 25) return;
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.restartInput(this);
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection ic = super.onCreateInputConnection(outAttrs);
        if (ic == null || !takesImages || listener == null || Build.VERSION.SDK_INT < 25) return ic;
        return withImages(ic, outAttrs);
    }

    @TargetApi(25)
    private InputConnection withImages(InputConnection ic, EditorInfo outAttrs) {
        outAttrs.contentMimeTypes = TYPES.clone();
        return new InputConnectionWrapper(ic, false) {
            @Override public boolean commitContent(InputContentInfo info, int flags, Bundle opts) {
                ImageListener l = listener;
                if (l == null || !takesImages) return false;
                boolean known = false;
                for (String t : TYPES) if (info.getDescription().hasMimeType(t)) known = true;
                if (!known) return false;
                l.onKeyboardImage(info, flags);
                return true;
            }
        };
    }
}
