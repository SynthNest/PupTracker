package com.puptracker.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reading aloud (2.20.0) with the phone's own text-to-speech voice (on a Samsung, Samsung's or Google's speech engine,
 * whichever the person chose in Android's settings). Only ever on a tap (or, on a walk, when the walker switched spoken
 * directions on). Text is handed to the phone's speech engine and nothing else.
 */
final class Speaker {
    interface Listener { void onSpeech(String state); }

    private static final String TAG = "PupSpeak";
    private final Context app;
    private final boolean navigation;
    private TextToSpeech tts;
    private boolean ready, failed;
    private final List<String> waiting = new ArrayList<>();
    private Listener listener;
    private int seq;

    /** navigation: speak as directions (a walk), so it ducks music instead of stopping it. */
    Speaker(Context c, boolean navigation) {
        this.app = c.getApplicationContext();
        this.navigation = navigation;
    }

    void setListener(Listener l) { listener = l; }

    private void init() {
        if (tts != null || failed) return;
        tts = new TextToSpeech(app, status -> {
            if (status != TextToSpeech.SUCCESS) { failed = true; Log.w(TAG, "no speech engine"); tell("error"); return; }
            ready = true;
            try {
                tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(navigation ? AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE : AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                Locale l = Locale.getDefault();
                if (tts.isLanguageAvailable(l) >= TextToSpeech.LANG_AVAILABLE) tts.setLanguage(l);
            } catch (RuntimeException ignored) { }
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                // ids: "run:index:last" (1 = the last piece); pauses between pieces are "run:gap"
                @Override public void onStart(String id) { String[] p = id.split(":"); if (p.length == 3 && "0".equals(p[1])) tell("start"); }
                @Override public void onDone(String id) { String[] p = id.split(":"); if (p.length == 3 && "1".equals(p[2])) tell("done"); }
                @SuppressWarnings("deprecation") @Override public void onError(String id) { tell("done"); }
            });
            List<String> todo = new ArrayList<>(waiting);
            waiting.clear();
            for (String t : todo) speakNow(t);
        });
    }

    private void tell(String state) { Listener l = listener; if (l != null) l.onSpeech(state); }

    /** Say it (replacing anything being said). False if this phone has no speech engine. */
    boolean speak(String text) {
        if (failed) return false;
        if (text == null || text.trim().isEmpty()) return true;
        init();
        if (!ready) { waiting.clear(); waiting.add(text); return true; }
        speakNow(text);
        return true;
    }

    private void speakNow(String text) {
        // One piece per line, with a short pause between, so a list is read like a list.
        String[] parts = text.trim().split("\\s*\\n+\\s*");
        int n = 0, run = ++seq;
        tts.stop();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty()) continue;
            if (p.length() > 3900) p = p.substring(0, 3900);
            String id = run + ":" + n + ":" + (i == parts.length - 1 ? 1 : 0);
            tts.speak(p, n == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, new Bundle(), id);
            if (i < parts.length - 1) tts.playSilentUtterance(350, TextToSpeech.QUEUE_ADD, run + ":gap" + i);
            n++;
        }
    }

    void stop() {
        waiting.clear();
        if (tts != null && ready) { tts.stop(); tell("done"); }
    }

    boolean speaking() { return tts != null && ready && tts.isSpeaking(); }

    void shutdown() {
        if (tts != null) try { tts.shutdown(); } catch (RuntimeException ignored) { }
        tts = null; ready = false;
    }
}
