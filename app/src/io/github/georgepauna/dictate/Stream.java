package io.github.georgepauna.dictate;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Continuous dictation. The microphone stays open; the sound is cut into stretches of speech at the pauses, and each stretch
 * is recognised when its pause comes (the "done" text). While a stretch is still being spoken it is recognised again and
 * again, so text shows up while talking (the "partial" text, replaced by the next partial or by the done text).
 */
final class Stream {
    interface Listener {
        void partial(String text);                     // the stretch being spoken, so far; may still change
        void done(String text, Engine.Result r);       // a finished stretch; text is "" when nothing was recognised
        void stopped();                                // after stop(), once everything said has been delivered
    }

    private static final int FRAME = 320;                              // 20 ms
    private static final int PRE = 20, START = 3, PAUSE = 25;          // frames: kept before speech, to start, silence that ends a stretch
    private static final int MIN_SPEECH = 12;                          // frames of speech a stretch needs to be worth recognising
    // Previews run back to back (the next starts as soon as the recogniser is free), so the text trails the voice by about
    // one recognition. Stretches are kept short because a preview recognises its whole stretch again.
    private static final int MAX = 10 * 50, PREVIEW_FROM = 30, PREVIEW_EVERY = 4;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Mic mic = new Mic();
    private final LinkedBlockingQueue<Runnable> jobs = new LinkedBlockingQueue<>();
    private final AtomicInteger waiting = new AtomicInteger();
    private Thread worker;
    private volatile boolean on;
    private volatile int doneUpTo;                                     // stretches up to this number are final: older partials are dropped

    private Context context;
    private boolean multilingual;
    private String lang;
    private Listener listener;
    private volatile String said = "";                                 // text so far, given to the recogniser as context

    // the stretch being collected (touched by the audio thread only)
    private final short[] seg = new short[(MAX + 100) * FRAME];
    private final float[] levels = new float[MAX + 100];
    private int frames, part, stretch, speechFrames, startRun, silence, sincePreview;
    private boolean speaking;
    private float level, floor;
    private final short[] frame = new short[FRAME];

    boolean isOn() { return on; }
    boolean isSpeaking() { return on && speaking; }
    /** Something said is still being recognised. */
    boolean busy() { return waiting.get() > 0; }

    private volatile boolean paused;

    /** Stops taking in sound until resume(). What was being said is recognised and delivered as usual. */
    synchronized void pause() {
        if (!on || paused) return;
        paused = true;
        if (speaking) {
            if (speechFrames >= MIN_SPEECH) emit(frames);
            else { doneUpTo = stretch; final Listener l = listener; ui.post(() -> l.done("", new Engine.Result())); }   // too short to be speech: only clears its preview
        }
        frames = 0; part = 0; speaking = false; startRun = 0;
    }

    synchronized void resume() { paused = false; }

    /** Returns null when listening started, otherwise what went wrong. */
    String start(Context c, boolean multilingual, String lang, Listener l) {
        if (on) return null;
        begin(c, multilingual, lang, l);
        String problem = mic.start(this::feed);
        if (problem != null) { on = false; jobs.add(() -> { }); }
        return problem;
    }

    /** For tests: as start(), but the sound comes from feed() calls instead of the microphone. */
    void begin(Context c, boolean multilingual, String lang, Listener l) {
        context = c.getApplicationContext(); this.multilingual = multilingual; this.lang = lang; listener = l;
        frames = part = speechFrames = startRun = silence = sincePreview = 0;
        speaking = false; level = 0; floor = 1e9f; said = ""; paused = false;
        on = true;
        worker = new Thread(() -> {
            try { while (on || !jobs.isEmpty()) jobs.take().run(); } catch (InterruptedException ignored) { }
        }, "stream-recognise");
        worker.start();
    }

    /** Stops listening. What was being said is still recognised and delivered, then stopped() is called. */
    void stop() {
        if (!on) return;
        mic.stop();
        finish();
    }

    synchronized void finish() {
        if (!on) return;
        if (speaking && speechFrames >= MIN_SPEECH) emit(frames);
        final Listener l = listener;
        jobs.add(() -> ui.post(l::stopped));
        on = false;
    }

    /** Sound from the microphone, any amount at a time. */
    synchronized void feed(short[] buf, int n) {
        if (paused) return;
        for (int i = 0; i < n; i++) {
            frame[part++] = buf[i];
            if (part == FRAME) { part = 0; if (on) frame(); }
        }
    }

    private void frame() {
        double sum = 0;
        for (short s : frame) sum += s * s;
        float rms = (float) Math.sqrt(sum / FRAME);
        level = 0.7f * level + 0.3f * rms;
        floor = Math.max(8, Math.min(level, floor * 1.0005f + 0.01f));       // the room's own noise: follows drops at once, rises slowly
        boolean speech = level > Math.max(60, Math.max(2.5f * floor, floor + 40));

        System.arraycopy(frame, 0, seg, frames * FRAME, FRAME);
        levels[frames++] = level;
        if (!speaking) {
            startRun = speech ? startRun + 1 : 0;
            if (startRun >= START) {
                speaking = true; speechFrames = startRun; silence = 0; sincePreview = 0; stretch++;
            } else if (frames > PRE) {                                       // keep only a little sound from before the speech
                System.arraycopy(seg, FRAME, seg, 0, (frames - 1) * FRAME);
                System.arraycopy(levels, 1, levels, 0, frames - 1);
                frames--;
            }
            return;
        }
        if (speech) { silence = 0; speechFrames++; } else silence++;
        sincePreview++;
        if (silence >= PAUSE) {                                              // a pause: this stretch is complete
            if (speechFrames >= MIN_SPEECH) emit(frames - PAUSE + 10);
            frames = 0; speaking = false; startRun = 0;
        } else if (frames >= MAX) {                                          // talking without pauses: cut at the quietest recent moment
            int cut = frames - 1;
            for (int i = frames - 1; i >= frames - 200; i--) if (levels[i] < levels[cut]) cut = i;
            emit(cut);
            int rest = frames - cut;
            System.arraycopy(seg, cut * FRAME, seg, 0, rest * FRAME);
            System.arraycopy(levels, cut, levels, 0, rest);
            frames = rest; stretch++; sincePreview = 0; speechFrames = rest;
        } else if (speechFrames >= PREVIEW_FROM && silence < 8 && sincePreview >= PREVIEW_EVERY && waiting.get() == 0) {
            // (enough real speech to go on: from a fraction of a second of noise the model invents a stock phrase; and nothing new to show once the voice has stopped)
            sincePreview = 0;
            submit(frames, false);
        }
    }

    private void emit(int upToFrame) { doneUpTo = stretch; submit(upToFrame, true); }

    private void submit(int upToFrame, final boolean last) {
        final int n = upToFrame * FRAME, id = stretch;
        final short[] pcm = new short[n];
        System.arraycopy(seg, 0, pcm, 0, n);
        final Listener l = listener;
        waiting.incrementAndGet();
        jobs.add(() -> {
            try {
                if (!last && doneUpTo >= id) return;                         // the stretch ended meanwhile: its final text is coming
                final Engine.Result r = Engine.run(context, pcm, n, multilingual, lang, null, !last, last);   // no earlier text as context: with it a sentence once came back cut short
                if (last) {
                    if (r.error == null && !r.text.isEmpty()) said = tail(said + " " + r.text);
                    ui.post(() -> l.done(r.error == null ? r.text : "", r));
                } else if (r.error == null && doneUpTo < id) {
                    final String steady = agreed(id, r.text);
                    if (!steady.isEmpty()) ui.post(() -> { if (doneUpTo < id) l.partial(steady); });
                }
            } finally { waiting.decrementAndGet(); }
        });
    }

    // A preview of a sentence still being spoken tends to invent an ending for it ("send me the report by phone."), a
    // different one each time. So a preview shows only the words on which it and the preview before it agree.
    private int agreedStretch = -1;
    private String[] before = new String[0];

    private String agreed(int id, String text) {
        String[] now = text.trim().isEmpty() ? new String[0] : text.trim().split(" +");
        String[] old = agreedStretch == id ? before : new String[0];
        agreedStretch = id; before = now;
        int n = 0;
        while (n < now.length && n < old.length && plain(now[n]).equals(plain(old[n]))) n++;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(i == 0 ? "" : " ").append(now[i]);
        return b.toString().replaceAll("[.,!?…]+$", "");
    }

    private static String plain(String word) { return word.toLowerCase().replaceAll("[^\\p{L}\\p{N}']", ""); }

    private static String tail(String s) {
        s = s.trim();
        if (s.length() <= 120) return s;
        s = s.substring(s.length() - 120);
        int sp = s.indexOf(' ');
        return sp < 0 ? s : s.substring(sp + 1);
    }
}
