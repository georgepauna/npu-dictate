package io.github.georgepauna.dictate;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

/**
 * Step one of the dictation app: read the sentences shown, one recording each (16 kHz mono WAV). The recordings are what the
 * recogniser is measured on and later fine-tuned with. They stay on the device, in the app's own folder:
 *   Android/data/io.github.georgepauna.dictate/files/recordings/<en|ro>/NNN.wav   and   recordings/metadata.tsv
 */
public final class MainActivity extends Activity {
    private static final int RATE = 16000;
    private static final String[] LANGS = {"en", "ro"};
    private static final String[] LANG_NAMES = {"English", "Română"};

    private SharedPreferences prefs;
    private boolean multilingual;          // the recogniser to use: English only, or English + Romanian
    private int lang;                      // index into LANGS
    private final List<List<String>> sentences = new ArrayList<>();
    private int index;
    private volatile boolean recording;
    private Thread recorder;
    private MediaPlayer player;

    private TextView modelNote, langLabel, counter, sentence, status, update;
    private Button modelEn, modelMulti, langEn, langRo, rec, play, prev, next;
    private LinearLayout langRow;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("dictate", MODE_PRIVATE);
        multilingual = prefs.getBoolean("multilingual", false);
        lang = multilingual ? prefs.getInt("lang", 0) : 0;
        for (String l : LANGS) sentences.add(readLines(l + ".txt"));
        build();
        index = firstMissing();
        show();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        Updater.check(this, t -> update.setText(t));
    }

    @Override protected void onPause() { super.onPause(); stopRecording(); stopPlaying(); }

    // ---------------------------------------------------------------- screen
    private void build() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.rgb(18, 22, 28));

        TextView title = text("Dictate " + version(), 20, Color.rgb(232, 238, 245));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        update = text("Checking for updates…", 13, Color.rgb(140, 150, 165));
        update.setOnClickListener(v -> { update.setText("Checking for updates…"); Updater.check(this, t -> update.setText(t)); });
        root.addView(update);

        root.addView(label("Recogniser"));
        LinearLayout modelRow = row();
        modelEn = button("English only", v -> setModel(false));
        modelMulti = button("English + Romanian", v -> setModel(true));
        modelRow.addView(modelEn, weight());
        modelRow.addView(modelMulti, weight());
        root.addView(modelRow);
        modelNote = text("", 13, Color.rgb(140, 150, 165));
        root.addView(modelNote);

        langLabel = label("Recording language");
        root.addView(langLabel);
        langRow = row();
        langEn = button(LANG_NAMES[0], v -> setLang(0));
        langRo = button(LANG_NAMES[1], v -> setLang(1));
        langRow.addView(langEn, weight());
        langRow.addView(langRo, weight());
        root.addView(langRow);

        counter = text("", 14, Color.rgb(140, 150, 165));
        counter.setPadding(0, dp(14), 0, 0);
        root.addView(counter);
        sentence = text("", 26, Color.WHITE);
        sentence.setPadding(0, dp(8), 0, dp(8));
        sentence.setMinLines(3);
        root.addView(sentence);
        status = text("", 14, Color.rgb(79, 209, 165));
        root.addView(status);

        LinearLayout actions = row();
        prev = button("Previous", v -> move(-1));
        rec = button("Record", v -> { if (recording) stopRecording(); else startRecording(); });
        play = button("Play", v -> playCurrent());
        next = button("Next", v -> move(1));
        actions.addView(prev, weight());
        actions.addView(rec, weight());
        actions.addView(play, weight());
        actions.addView(next, weight());
        actions.setPadding(0, dp(12), 0, 0);
        root.addView(actions);

        TextView hint = text("Read the sentence aloud the way you normally speak. Record again to replace a take.", 13, Color.rgb(140, 150, 165));
        hint.setPadding(0, dp(12), 0, 0);
        root.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(18, 22, 28));
        scroll.addView(root);
        setContentView(scroll);
    }

    private void show() {
        mark(modelEn, !multilingual); mark(modelMulti, multilingual);
        modelNote.setText(multilingual ? "One model for both languages." : "English model: a little more accurate for English, same size and speed.");
        langRow.setVisibility(multilingual ? View.VISIBLE : View.GONE);
        langLabel.setVisibility(multilingual ? View.VISIBLE : View.GONE);
        mark(langEn, lang == 0); mark(langRo, lang == 1);
        List<String> s = sentences.get(lang);
        int done = 0;
        for (int i = 0; i < s.size(); i++) if (wav(lang, i).exists()) done++;
        counter.setText("Sentence " + (index + 1) + " of " + s.size() + "   ·   " + done + " recorded in " + LANG_NAMES[lang]);
        sentence.setText(s.get(index));
        boolean have = wav(lang, index).exists();
        play.setEnabled(have && !recording);
        prev.setEnabled(!recording && index > 0);
        next.setEnabled(!recording && index < s.size() - 1);
        rec.setText(recording ? "Stop" : have ? "Record again" : "Record");
        mark(rec, recording);
        if (!recording) status.setText(have ? "Recorded (" + seconds(wav(lang, index)) + " s)" : "Not recorded yet");
    }

    private void setModel(boolean multi) {
        if (recording) return;
        multilingual = multi;
        if (!multi) lang = 0;
        prefs.edit().putBoolean("multilingual", multi).apply();
        index = firstMissing();
        show();
    }

    private void setLang(int l) {
        if (recording) return;
        lang = l;
        prefs.edit().putInt("lang", l).apply();
        index = firstMissing();
        show();
    }

    private void move(int d) {
        stopPlaying();
        index = Math.max(0, Math.min(sentences.get(lang).size() - 1, index + d));
        show();
    }

    private int firstMissing() {
        int n = sentences.get(lang).size();
        for (int i = 0; i < n; i++) if (!wav(lang, i).exists()) return i;
        return n - 1;
    }

    // ---------------------------------------------------------------- recording
    private File wav(int l, int i) {
        File d = new File(getExternalFilesDir(null), "recordings/" + LANGS[l]);
        d.mkdirs();
        return new File(d, String.format("%03d.wav", i + 1));
    }

    private void startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        stopPlaying();
        final File out = wav(lang, index);
        final File tmp = new File(out.getPath() + ".part");
        final int size = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), RATE / 5 * 2);
        final AudioRecord ar;
        try {
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2);
        } catch (SecurityException e) { status.setText("No microphone permission"); return; }
        if (ar.getState() != AudioRecord.STATE_INITIALIZED) { ar.release(); status.setText("The microphone could not be opened"); return; }
        recording = true;
        status.setText("Recording…");
        show();
        recorder = new Thread(() -> {
            long bytes = 0;
            int peak = 0;
            String error = null;
            try (RandomAccessFile f = new RandomAccessFile(tmp, "rw")) {
                f.setLength(0);
                f.write(new byte[44]);
                short[] buf = new short[size / 2];
                byte[] raw = new byte[size];
                ar.startRecording();
                while (recording) {
                    int n = ar.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    for (int i = 0; i < n; i++) {
                        int v = buf[i];
                        if (Math.abs(v) > peak) peak = Math.abs(v);
                        raw[2 * i] = (byte) v;
                        raw[2 * i + 1] = (byte) (v >> 8);
                    }
                    f.write(raw, 0, 2 * n);
                    bytes += 2L * n;
                }
                f.seek(0);
                f.write(header(bytes));
            } catch (Exception e) {
                error = e.getMessage();
            } finally {
                try { ar.stop(); } catch (Exception ignored) { }
                ar.release();
            }
            final String problem = error != null ? "Recording failed: " + error
                    : bytes < RATE ? "Too short: nothing saved"
                    : peak < 1000 ? "Too quiet (the microphone heard almost nothing): nothing saved" : null;
            if (problem == null) { out.delete(); tmp.renameTo(out); writeMetadata(); } else tmp.delete();
            runOnUiThread(() -> { show(); if (problem != null) status.setText(problem); });
        }, "recorder");
        recorder.start();
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        try { if (recorder != null) recorder.join(2000); } catch (InterruptedException ignored) { }
        show();
    }

    private static byte[] header(long data) {
        byte[] h = new byte[44];
        put(h, 0, "RIFF"); le(h, 4, data + 36, 4); put(h, 8, "WAVEfmt "); le(h, 16, 16, 4); le(h, 20, 1, 2); le(h, 22, 1, 2);
        le(h, 24, RATE, 4); le(h, 28, RATE * 2, 4); le(h, 32, 2, 2); le(h, 34, 16, 2); put(h, 36, "data"); le(h, 40, data, 4);
        return h;
    }
    private static void put(byte[] h, int at, String s) { for (int i = 0; i < s.length(); i++) h[at + i] = (byte) s.charAt(i); }
    private static void le(byte[] h, int at, long v, int n) { for (int i = 0; i < n; i++) h[at + i] = (byte) (v >> (8 * i)); }

    private String seconds(File f) { return String.format("%.1f", Math.max(0, f.length() - 44) / (2.0 * RATE)); }

    /** recordings/metadata.tsv: one line per recording: path, language, the sentence read. Rewritten after every take. */
    private synchronized void writeMetadata() {
        File f = new File(getExternalFilesDir(null), "recordings/metadata.tsv");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8")) {
            for (int l = 0; l < LANGS.length; l++)
                for (int i = 0; i < sentences.get(l).size(); i++)
                    if (wav(l, i).exists())
                        w.write(LANGS[l] + "/" + wav(l, i).getName() + "\t" + LANGS[l] + "\t" + sentences.get(l).get(i) + "\n");
        } catch (Exception ignored) { }
    }

    private void playCurrent() {
        stopPlaying();
        try {
            player = new MediaPlayer();
            player.setDataSource(wav(lang, index).getPath());
            player.prepare();
            player.start();
        } catch (Exception e) { status.setText("Cannot play: " + e.getMessage()); }
    }

    private void stopPlaying() {
        if (player != null) { try { player.release(); } catch (Exception ignored) { } player = null; }
    }

    // ---------------------------------------------------------------- small helpers
    private List<String> readLines(String asset) {
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open(asset), "UTF-8"))) {
            for (String s; (s = r.readLine()) != null; ) if (!s.trim().isEmpty()) out.add(s.trim());
        } catch (Exception e) { out.add("(" + asset + " is missing)"); }
        return out;
    }

    private String version() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return ""; }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        return t;
    }

    private TextView label(String s) {
        TextView t = text(s.toUpperCase(), 12, Color.rgb(140, 150, 165));
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(52), 1);
        p.setMargins(dp(3), 0, dp(3), 0);
        return p;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(15); b.setOnClickListener(l);
        mark(b, false);
        return b;
    }

    private void mark(Button b, boolean on) {
        b.setBackgroundColor(on ? Color.rgb(79, 209, 165) : Color.rgb(40, 48, 60));
        b.setTextColor(on ? Color.rgb(12, 20, 18) : Color.rgb(232, 238, 245));
    }
}
