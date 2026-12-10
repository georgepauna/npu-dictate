package io.github.georgepauna.dictate;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * The Whisper model files. They are too large for the app's page, so the app fetches them once from the whisper.cpp project's
 * files on Hugging Face and checks them against a known SHA-256. Kept in Android/data/<app>/files/models.
 * Each recogniser is two models: "small", which writes the final text, and "base", three times faster and a little less exact,
 * which writes the preview while a sentence is still being spoken.
 * The 8-bit versions on purpose: some NPUs of this chip family (seen on an Odin 2 Portal) compute the 16-bit float models
 * wrongly, the 8-bit ones are right on every device tried, as fast on the NPU, twice as fast on the CPU and half the size.
 */
final class Models {
    private static final String BASE = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";
    // English only: final, preview.  English + Romanian: final, preview.
    private static final String[] NAME = {"ggml-small.en-q8_0.bin", "ggml-base.en-q8_0.bin", "ggml-small-q8_0.bin", "ggml-base-q8_0.bin"};
    private static final long[] SIZE = {264477561L, 81781811L, 264464607L, 81768585L};
    private static final String[] SHA = {
            "67a179f608ea6114bd3fdb9060e762b588a3fb3bd00c4387971be4d177958067",
            "a4d4a0768075e13cfd7e19df3ae2dbc4a68d37d36a7dad45e8410c9a34f8c87e",
            "49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f",
            "c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9"};

    // The one download that may be running; the screen polls these.
    static volatile boolean busy;
    static volatile boolean busyMultilingual;
    static volatile long done;          // bytes of this recogniser's files on the device so far
    static volatile String error;

    private static File dir(Context c) {
        File d = new File(c.getExternalFilesDir(null), "models");
        d.mkdirs();
        for (String old : new String[]{"ggml-small.en.bin", "ggml-small.bin"}) new File(d, old).delete();   // versions before 0.2.3
        return d;
    }

    /** The model that writes the final text. */
    static File file(Context c, boolean multilingual) { return new File(dir(c), NAME[multilingual ? 2 : 0]); }
    /** The fast model that writes the preview. */
    static File previewFile(Context c, boolean multilingual) { return new File(dir(c), NAME[multilingual ? 3 : 1]); }

    static long size(boolean multilingual) { int k = multilingual ? 2 : 0; return SIZE[k] + SIZE[k + 1]; }

    private static boolean ready(Context c, int k) {
        File f = new File(dir(c), NAME[k]);
        return f.length() == SIZE[k] && c.getSharedPreferences("dictate", Context.MODE_PRIVATE).getBoolean("checked_" + f.getName(), false);
    }

    /** Both models downloaded and checked. */
    static boolean ready(Context c, boolean multilingual) { int k = multilingual ? 2 : 0; return ready(c, k) && ready(c, k + 1); }

    /** Bytes still to fetch for this recogniser. */
    static long missing(Context c, boolean multilingual) {
        long n = 0;
        for (int k = multilingual ? 2 : 0, end = k + 2; k < end; k++) if (!ready(c, k)) n += SIZE[k] - Math.min(SIZE[k], new File(dir(c), NAME[k] + ".part").length());
        return n;
    }

    static synchronized void download(Context context, final boolean multilingual) {
        if (busy) return;
        final Context c = context.getApplicationContext();
        busy = true; busyMultilingual = multilingual; error = null;
        done = size(multilingual) - missing(c, multilingual);
        new Thread(() -> {
            try {
                for (int k = multilingual ? 2 : 0, end = k + 2; k < end; k++) if (!ready(c, k)) fetchOne(c, k);
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                busy = false;
            }
        }, "model-download").start();
    }

    private static void fetchOne(Context c, int k) throws Exception {
        final File out = new File(dir(c), NAME[k]);
        final File part = new File(out.getPath() + ".part");
        if (out.length() != SIZE[k]) {
            out.delete();
            if (part.length() > SIZE[k]) part.delete();
            for (int stalls = 0; part.length() < SIZE[k]; ) {
                long before = part.length();
                Exception problem = null;
                try { fetch(BASE + NAME[k], part, SIZE[k]); } catch (Exception e) { problem = e; }
                if (part.length() > before) { stalls = 0; continue; }       // got further: carry on from there
                if (++stalls >= 5) throw problem != null ? problem : new Exception("the download stopped");
                Thread.sleep(2000);
            }
            if (!part.renameTo(out)) throw new Exception("could not store the file");
        } else {
            done += SIZE[k];                                                // a file put there by hand: only check it
        }
        if (!SHA[k].equals(sha256(out))) { out.delete(); done -= SIZE[k]; throw new Exception("the file arrived damaged; try again"); }
        c.getSharedPreferences("dictate", Context.MODE_PRIVATE).edit().putBoolean("checked_" + out.getName(), true).commit();
    }

    /** Continues the partial file where it stopped. */
    private static void fetch(String url, File part, long total) throws Exception {
        long have = part.length();
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(15000); h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "dictate-app");
        if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = h.getResponseCode();
            if (code == 200) { done -= have; have = 0; }
            else if (code != 206) throw new Exception("download failed (HTTP " + code + ")");
            try (InputStream in = h.getInputStream(); RandomAccessFile f = new RandomAccessFile(part, "rw")) {
                f.setLength(have);
                f.seek(have);
                byte[] buf = new byte[1 << 16];
                for (int n; have < total && (n = in.read(buf)) > 0; ) { f.write(buf, 0, n); have += n; done += n; }
            }
        } finally { h.disconnect(); }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        StringBuilder s = new StringBuilder();
        for (byte b : md.digest()) s.append(String.format("%02x", b));
        return s.toString();
    }
}
