package io.github.georgepauna.dictate;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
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
    private static boolean previewNpu;
    private static long preview;           // the small fast model for previews; 0 when it could not be loaded (the main one is used)
    private static String loaded;
    private static boolean npu;
    private static String npuWrong;        // what the NPU made of the check sentence, when that was not the sentence

    /** Set when the NPU was started but failed the self-check (it returned this text for a known sentence). */
    static synchronized String npuWrongText() { return npuWrong; }
    static boolean cpuChosen(Context c) { return prefs(c).getBoolean("use_cpu", false); }
    static void chooseCpu(Context c, boolean cpu) { prefs(c).edit().putBoolean("use_cpu", cpu).commit(); }

    private static native long nInit(String model, boolean npu);
    private static native byte[] nRun(long handle, float[] pcm, String lang, String prompt, int threads, int audioCtx, int beam, int maxTokens);
    private static native void nFree(long handle);
    private static native byte[] nLog();
    private static native void nLogClear();

    static synchronized boolean isLoaded() { return handle != 0; }
    static synchronized boolean onNpu() { return handle != 0 && npu; }
    /** True when the main model runs on the NPU but the preview model had to go to the CPU. */
    static synchronized boolean previewOnCpu() { return handle != 0 && npu && preview != 0 && !previewNpu; }

    /** whisper.cpp's own messages (newest last). */
    static String log() { return libs ? new String(nLog(), StandardCharsets.UTF_8) : ""; }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("dictate", Context.MODE_PRIVATE); }

    /** True when an earlier start on the NPU ended with the app dying; the CPU is used until npuRetry(). */
    static boolean npuGaveUp(Context c) { return prefs(c).getBoolean("npu_off", false); }

    static synchronized void npuRetry(Context c) {
        prefs(c).edit().putBoolean("npu_off", false).putBoolean("npu_trying", false).commit();
        unload();
    }

    private static void unload() {
        if (preview != 0) { nFree(preview); preview = 0; }
        if (handle != 0) { nFree(handle); handle = 0; }
        loaded = null;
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
            SharedPreferences p = prefs(c);
            boolean wantNpu = !p.getBoolean("use_cpu", false);
            String key = f.getPath() + (wantNpu ? "|npu" : "|cpu");
            if (handle != 0 && key.equals(loaded)) return null;
            unload();
            npuWrong = null;
            nLogClear();

            // A start on the NPU that kills the app must not repeat for ever: note the attempt, clear the note once a first
            // recognition has come back.
            if (p.getBoolean("npu_trying", false)) p.edit().putBoolean("npu_off", true).putBoolean("npu_trying", false).commit();
            boolean tryNpu = wantNpu && !p.getBoolean("npu_off", false);
            if (tryNpu) p.edit().putBoolean("npu_trying", true).commit();
            long h = nInit(f.getPath(), tryNpu);
            if (h == 0) { p.edit().putBoolean("npu_trying", false).commit(); return "The model could not be loaded"; }
            handle = h;
            loaded = key;
            npu = tryNpu && log().contains("backend_init_gpu: using");
            if (npu) {
                // An NPU can run and still compute wrongly. Have it recognise a sentence we know; if that comes back as
                // something else, use the CPU.
                String heard = check(c, handle, 1, 512, 5);
                p.edit().putBoolean("npu_trying", false).commit();
                if (!heard.toLowerCase().contains("fellow americans")) {
                    npuWrong = heard.isEmpty() ? "(nothing)" : heard;
                    nFree(handle);
                    handle = 0; npu = false;
                    handle = nInit(f.getPath(), false);
                    if (handle == 0) { loaded = null; return "The model could not be loaded"; }
                }
            }
            if (!npu) nRun(handle, new float[RATE], "en", null, 4, 512, 1, 8);    // one second of silence: first-use costs paid here
            // The preview model gets the same check, on its own: on the Odin 2 Portal the NPU is right with "small" and wrong
            // with "base". On the CPU two threads are enough for it (about 0.2 s a preview).
            String pf = Models.previewFile(c, multilingual).getPath();
            previewNpu = npu;
            preview = nInit(pf, npu);
            if (preview != 0 && npu && !check(c, preview, 1, 384, 1).toLowerCase().contains("fellow americans")) {
                nFree(preview);
                previewNpu = false;
                preview = nInit(pf, false);
            }
            if (preview != 0 && !previewNpu) nRun(preview, new float[RATE], "en", null, 2, 384, 1, 8);
            p.edit().putBoolean("npu_trying", false).commit();
            return null;
        } catch (Throwable t) {
            return "The recogniser could not start: " + t;
        }
    }

    /** Recognises the app's built-in check sentence (5 s, English) with the loaded model. */
    private static String check(Context c, long model, int threads, int ctx, int beam) throws Exception {
        byte[] raw = new byte[5 * RATE * 2 + 44];
        int n = 0;
        try (InputStream in = c.getAssets().open("check.wav")) {
            for (int k; n < raw.length && (k = in.read(raw, n, raw.length - n)) > 0; ) n += k;
        }
        int samples = (n - 44) / 2;
        float[] f = new float[samples + RATE / 5];
        for (int i = 0; i < samples; i++) f[i] = (short) ((raw[44 + 2 * i] & 0xff) | (raw[45 + 2 * i] << 8)) / 32768f;
        byte[] out = nRun(model, f, "en", null, threads, ctx, beam, 60);
        return out == null ? "" : clean(new String(out, StandardCharsets.UTF_8));
    }

    /** The last thing dictated, kept as files/last.wav so a wrong result can be looked at afterwards. */
    private static void keep(Context c, short[] pcm, int n) {
        try (FileOutputStream o = new FileOutputStream(new File(c.getExternalFilesDir(null), "last.wav"))) {
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + 2 * n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.put("RIFF".getBytes()).putInt(36 + 2 * n).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                    .putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(2 * n);
            for (int i = 0; i < n; i++) b.putShort(pcm[i]);
            o.write(b.array());
        } catch (Exception ignored) { }
    }

    /** Recognises n samples of 16 kHz speech. lang: "en", "ro", ... (the English-only model always uses "en"). */
    static Result run(Context c, short[] pcm, int n, boolean multilingual, String lang) {
        return run(c, pcm, n, multilingual, lang, null, false, true);
    }

    /**
     * before: text said just before this (or null), as context. quick: a preview, simplest decoding. keep: save the sound as
     * files/last.wav.
     */
    static synchronized Result run(Context c, short[] pcm, int n, boolean multilingual, String lang, String before, boolean quick, boolean keep) {
        Result r = new Result();
        r.seconds = n / (float) RATE;
        if (keep) keep(c, pcm, n);
        int peak = 0;
        for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(pcm[i]));
        if (n < RATE * 3 / 10 || peak < 300) return r;                     // nothing said
        r.error = load(c, multilingual);
        if (r.error != null) return r;
        r.npu = npu;

        int padded = Math.max(n + RATE / 5, RATE + RATE / 5);              // a little silence after the speech, at least 1.2 s
        float[] f = new float[padded];
        for (int i = 0; i < n; i++) f[i] = pcm[i] / 32768f;
        // Whisper's encoder works on a fixed 30 s window (1500 steps of 20 ms). Dictated sentences are short, so give it only
        // the steps the speech needs, which is most of the speed. Not fewer than 512 though: measured, with a window under
        // about 300 steps the model repeats a phrase over and over.
        int ctx = padded >= 25 * RATE ? 0 : Math.min(1500, Math.max(quick ? 384 : 512, padded / 320 + (quick ? 96 : 128)));
        int maxTokens = 24 + (int) (r.seconds * 10);                       // far more than anyone says in that time
        long t0 = System.nanoTime();
        boolean small = quick && preview != 0;
        byte[] out = nRun(small ? preview : handle, f, multilingual ? lang : "en", before == null || before.isEmpty() ? null : before,
                small ? (previewNpu ? 1 : 2) : npu ? 1 : 4, ctx, npu && !quick ? 5 : 1, maxTokens);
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
