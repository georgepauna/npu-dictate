package io.github.georgepauna.dictate;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * The recogniser: Whisper (whisper.cpp) on the NPU when the device lets us, otherwise on the CPU. One model stays loaded for the
 * life of the process; the screen and the keyboard share it. All calls block: use a background thread.
 */
final class Engine {
    static final int RATE = 16000;

    static final class Result {
        String text = "";      // what was said ("" when nothing was recognised)
        String error;          // set instead of text when it did not work
        boolean npu;
        long millis;           // time the recognition took
        float seconds;         // length of the speech
    }

    private static boolean libs;
    private static long handle;
    private static String loaded;
    private static boolean npu;

    private static native long nInit(String model, boolean npu);
    private static native byte[] nRun(long handle, float[] pcm, String lang, int threads, int audioCtx, int beam, int maxTokens);
    private static native void nFree(long handle);
    private static native byte[] nLog();

    static synchronized boolean isLoaded() { return handle != 0; }
    static synchronized boolean onNpu() { return handle != 0 && npu; }

    /** whisper.cpp's own messages (newest last). */
    static String log() { return libs ? new String(nLog(), StandardCharsets.UTF_8) : ""; }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("dictate", Context.MODE_PRIVATE); }

    /** True when an earlier start on the NPU ended with the app dying; the CPU is used until npuRetry(). */
    static boolean npuGaveUp(Context c) { return prefs(c).getBoolean("npu_off", false); }

    static synchronized void npuRetry(Context c) {
        prefs(c).edit().putBoolean("npu_off", false).putBoolean("npu_trying", false).commit();
        if (handle != 0) { nFree(handle); handle = 0; loaded = null; }
    }

    /** Loads the chosen model if it is not loaded yet. Returns null, or what went wrong. */
    static synchronized String load(Context c, boolean multilingual) {
        File f = Models.file(c, multilingual);
        if (!Models.ready(c, multilingual)) return "The model is not downloaded yet: open the Dictate app";
        try {
            if (!libs) {
                String dir = c.getApplicationInfo().nativeLibraryDir;
                Os.setenv("ADSP_LIBRARY_PATH", dir + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp", true);
                Os.setenv("GGML_HEXAGON_LIBHTP_DIR", dir, true);
                Os.setenv("GGML_HEXAGON_POWER_MODE", "high_performance", true);
                Os.setenv("GGML_HEXAGON_MM_FWHT", "1", true);
                System.loadLibrary("dictate");
                libs = true;
            }
            if (handle != 0 && f.getPath().equals(loaded)) return null;
            if (handle != 0) { nFree(handle); handle = 0; loaded = null; }

            // A start on the NPU that kills the app must not repeat for ever: note the attempt, clear the note once a first
            // recognition has come back.
            SharedPreferences p = prefs(c);
            if (p.getBoolean("npu_trying", false)) p.edit().putBoolean("npu_off", true).putBoolean("npu_trying", false).commit();
            boolean tryNpu = !p.getBoolean("npu_off", false);
            if (tryNpu) p.edit().putBoolean("npu_trying", true).commit();
            long h = nInit(f.getPath(), tryNpu);
            if (h == 0) { p.edit().putBoolean("npu_trying", false).commit(); return "The model could not be loaded"; }
            handle = h;
            loaded = f.getPath();
            npu = tryNpu && log().contains("backend_init_gpu: using");
            nRun(handle, new float[RATE], "en", npu ? 1 : 4, 512, 1, 8);      // one second of silence: first-use costs paid here
            p.edit().putBoolean("npu_trying", false).commit();
            return null;
        } catch (Throwable t) {
            return "The recogniser could not start: " + t;
        }
    }

    /** Recognises n samples of 16 kHz speech. lang: "en", "ro", ... (the English-only model always uses "en"). */
    static synchronized Result run(Context c, short[] pcm, int n, boolean multilingual, String lang) {
        Result r = new Result();
        r.seconds = n / (float) RATE;
        int peak = 0;
        for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(pcm[i]));
        if (n < RATE * 3 / 10 || peak < 700) return r;                     // nothing said
        r.error = load(c, multilingual);
        if (r.error != null) return r;
        r.npu = npu;

        int padded = Math.max(n + RATE / 5, RATE + RATE / 5);              // a little silence after the speech, at least 1.2 s
        float[] f = new float[padded];
        for (int i = 0; i < n; i++) f[i] = pcm[i] / 32768f;
        // Whisper's encoder works on a fixed 30 s window (1500 steps of 20 ms). Dictated sentences are short, so give it only
        // the steps the speech needs, which is most of the speed. Not fewer than 512 though: measured, with a window under
        // about 300 steps the model repeats a phrase over and over.
        int ctx = padded >= 25 * RATE ? 0 : Math.min(1500, Math.max(512, padded / 320 + 128));
        int maxTokens = 24 + (int) (r.seconds * 10);                       // far more than anyone says in that time
        long t0 = System.nanoTime();
        byte[] out = nRun(handle, f, multilingual ? lang : "en", npu ? 1 : 4, ctx, npu ? 5 : 1, maxTokens);
        r.millis = (System.nanoTime() - t0) / 1000000;
        if (out == null) { r.error = "Recognition failed"; return r; }
        r.text = clean(new String(out, StandardCharsets.UTF_8));
        return r;
    }

    /** Whisper marks silence and noises in brackets; those are not text to type. */
    private static String clean(String s) {
        s = s.replaceAll("\\[[^\\]]*\\]|\\([^)]*\\)|\\*[^*]*\\*", " ").replaceAll("\\s+", " ").trim();
        return s;
    }
}
