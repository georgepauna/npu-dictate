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
 * The 8-bit versions on purpose: some NPUs of this chip family (seen on an Odin 2 Portal) compute the 16-bit float models
 * wrongly, the 8-bit ones are right on every device tried, as fast on the NPU, twice as fast on the CPU and half the size.
 */
final class Models {
    private static final String BASE = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";
    private static final String[] NAME = {"ggml-small.en-q8_0.bin", "ggml-small-q8_0.bin"};
    private static final long[] SIZE = {264477561L, 264464607L};
    private static final String[] SHA = {
            "67a179f608ea6114bd3fdb9060e762b588a3fb3bd00c4387971be4d177958067",
            "49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f"};

    // The one download that may be running; the screen polls these.
    static volatile boolean busy;
    static volatile boolean busyMultilingual;
    static volatile long done;
    static volatile String error;

    private static int i(boolean multilingual) { return multilingual ? 1 : 0; }
    static long size(boolean multilingual) { return SIZE[i(multilingual)]; }

    static File file(Context c, boolean multilingual) {
        File d = new File(c.getExternalFilesDir(null), "models");
        d.mkdirs();
        for (String old : new String[]{"ggml-small.en.bin", "ggml-small.bin"}) new File(d, old).delete();   // versions before 0.2.3
        return new File(d, NAME[i(multilingual)]);
    }

    /** Downloaded and checked. */
    static boolean ready(Context c, boolean multilingual) {
        File f = file(c, multilingual);
        return f.length() == SIZE[i(multilingual)]
                && c.getSharedPreferences("dictate", Context.MODE_PRIVATE).getBoolean("checked_" + f.getName(), false);
    }

    static synchronized void download(Context context, boolean multilingual) {
        if (busy) return;
        final Context c = context.getApplicationContext();
        final int k = i(multilingual);
        busy = true; busyMultilingual = multilingual; error = null;
        final File out = file(c, multilingual);
        final File part = new File(out.getPath() + ".part");
        done = out.length() == SIZE[k] ? SIZE[k] : part.length();
        new Thread(() -> {
            try {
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
                }
                if (!SHA[k].equals(sha256(out))) { out.delete(); throw new Exception("the file arrived damaged; try again"); }
                c.getSharedPreferences("dictate", Context.MODE_PRIVATE).edit().putBoolean("checked_" + out.getName(), true).commit();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                busy = false;
            }
        }, "model-download").start();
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
            if (code == 200) have = 0;
            else if (code != 206) throw new Exception("download failed (HTTP " + code + ")");
            try (InputStream in = h.getInputStream(); RandomAccessFile f = new RandomAccessFile(part, "rw")) {
                f.setLength(have);
                f.seek(have);
                byte[] buf = new byte[1 << 16];
                for (int n; have < total && (n = in.read(buf)) > 0; ) { f.write(buf, 0, n); have += n; done = have; }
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
