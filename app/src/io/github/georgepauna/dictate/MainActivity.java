package io.github.georgepauna.dictate;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's one screen. Top: which recogniser, its model download, a button to dictate right here, and the two steps that put
 * the Dictate keyboard into other apps. Below: the voice samples: read the sentences shown, one recording each (16 kHz mono
 * WAV), for measuring the recogniser and later tuning it to the speaker. They stay on the device, in the app's own folder:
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

    // dictation
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Stream stream = new Stream();
    private String heard = "";            // what this dictation has produced so far
    private boolean working;
    private TextView modelState, result, engine;
    private Button download, talk, useNpu, useCpu;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            showDictation();
            if (Models.busy) ui.postDelayed(this, 400); else if (Models.error == null) preload();
        }
    };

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
        if (Models.busy) poll.run(); else preload();
        testFile(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); Log.i("dictate", "new intent " + i + " working=" + working); testFile(i); }

    @Override protected void onPause() { super.onPause(); stopRecording(); stopPlaying(); if (stream.isOn()) { stream.stop(); working = true; } showDictation(); }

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
        final TextView details = text("", 11, Color.rgb(140, 150, 165));     // the recogniser's own messages: tap the title
        details.setTypeface(Typeface.MONOSPACE);
        details.setVisibility(View.GONE);
        title.setOnClickListener(v -> {
            String log = Engine.log();
            details.setText(log.isEmpty() ? "(the recogniser has not started yet)" : log.substring(Math.max(0, log.length() - 4000)));
            details.setVisibility(details.getVisibility() == View.GONE ? View.VISIBLE : View.GONE);
        });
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

        modelState = text("", 14, Color.rgb(79, 209, 165));
        modelState.setPadding(0, dp(6), 0, dp(6));
        root.addView(modelState);
        download = button("Download the model", v -> { Models.download(this, multilingual); poll.run(); });
        root.addView(download, full());

        root.addView(label("Processor"));
        LinearLayout cpuRow = row();
        useNpu = button("NPU when it works", v -> setProcessor(false));
        useCpu = button("CPU always", v -> setProcessor(true));
        cpuRow.addView(useNpu, weight());
        cpuRow.addView(useCpu, weight());
        root.addView(cpuRow);

        root.addView(label("Dictate"));
        talk = button("Tap and speak", v -> toggleDictation());
        root.addView(talk, full());
        result = text("", 22, Color.WHITE);
        result.setPadding(0, dp(8), 0, dp(4));
        result.setTextIsSelectable(true);
        root.addView(result);
        engine = text("", 13, Color.rgb(140, 150, 165));
        engine.setOnClickListener(v -> { if (Engine.npuGaveUp(this)) { Engine.npuRetry(this); engine.setText("The NPU will be tried again."); preload(); } });
        root.addView(engine);

        root.addView(label("In other apps: the Dictate keyboard"));
        LinearLayout kbRow = row();
        kbRow.addView(button("1. Turn it on", v -> startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))), weight());
        kbRow.addView(button("2. Switch keyboard", v -> ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showInputMethodPicker()), weight());
        root.addView(kbRow);
        EditText field = new EditText(this);
        field.setHint("Try the keyboard here");
        field.setTextColor(Color.WHITE);
        field.setHintTextColor(Color.rgb(140, 150, 165));
        field.setTextSize(18);
        root.addView(field);

        root.addView(label("Voice samples, for tuning to your voice later"));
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

        root.addView(details);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(18, 22, 28));
        scroll.addView(root);
        setContentView(scroll);
    }

    private void show() {
        showDictation();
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
        if (recording || working || stream.isOn()) return;
        multilingual = multi;
        if (!multi) lang = 0;
        prefs.edit().putBoolean("multilingual", multi).apply();
        index = firstMissing();
        show();
        preload();
    }

    // ---------------------------------------------------------------- dictation
    private void setProcessor(boolean cpu) {
        if (working || stream.isOn()) return;
        Engine.chooseCpu(this, cpu);
        engine.setText("Loading the model…");
        showDictation();
        preload();
    }

    private void showDictation() {
        mark(useNpu, !Engine.cpuChosen(this)); mark(useCpu, Engine.cpuChosen(this));
        boolean ready = Models.ready(this, multilingual);
        boolean loading = Models.busy && Models.busyMultilingual == multilingual;
        long mb = Models.size(multilingual) / 1000000;
        modelState.setText(ready ? "Models ready (" + mb + " MB, on this device)"
                : loading ? "Downloading: " + Models.done / 1000000 + " of " + mb + " MB"
                : Models.busy ? "The other model is still downloading"
                : Models.error != null ? "Download failed: " + Models.error
                : "This recogniser needs a one-time download of " + (Models.missing(this, multilingual) + 999999) / 1000000 + " MB.");
        download.setVisibility(ready || Models.busy ? View.GONE : View.VISIBLE);
        download.setText(Models.error != null ? "Try the download again" : "Download");
        talk.setEnabled(ready && !working);
        talk.setText(working ? "Finishing…" : stream.isOn() ? "Listening  ·  tap to stop" : "Tap and speak");
        mark(talk, stream.isOn());
    }

    /** Loads the model in the background so the first sentence does not wait for it. */
    private void preload() {
        final boolean multi = multilingual;
        if (!Models.ready(this, multi) || working) return;
        showDictation();
        new Thread(() -> {
            final String problem = Engine.load(getApplicationContext(), multi);
            runOnUiThread(() -> { if (!stream.isOn()) engine.setText(problem != null ? problem : engineLine()); });
        }, "load").start();
    }

    private String engineLine() {
        String wrong = Engine.npuWrongText();
        return Engine.onNpu() ? (Engine.previewOnCpu() ? "Final text on the NPU, live preview on the CPU (this device's NPU fails the check with the preview model)." : "Running on the NPU.")
                : wrong != null ? "Running on the CPU: this device's NPU failed the check (a known sentence came back as “"
                        + (wrong.length() > 60 ? wrong.substring(0, 60) + "…" : wrong) + "”)."
                : Engine.cpuChosen(this) ? "Running on the CPU."
                : Engine.npuGaveUp(this) ? "Running on the CPU: the NPU start failed earlier. Tap here to try the NPU again."
                : "Running on the CPU: the NPU is not available on this device right now.";
    }

    /** One tap starts listening and keeps listening: text appears while talking. The next tap stops. */
    private void toggleDictation() {
        if (working || recording) return;
        if (stream.isOn()) { stream.stop(); working = true; showDictation(); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        stopPlaying();
        heard = "";
        result.setText("");
        String problem = stream.start(this, multilingual, LANGS[lang], listener);
        if (problem != null) engine.setText(problem);
        showDictation();
    }

    private final Stream.Listener listener = new Stream.Listener() {
        @Override public void partial(String text) { Log.i("dictate", "partial: " + text); result.setText(join(heard, text) + " …"); }
        @Override public void done(String text, Engine.Result r) {
            Log.i("dictate", "result: npu=" + r.npu + " ms=" + r.millis + " speech=" + r.seconds + " error=" + r.error + " text=" + r.text);
            heard = join(heard, text);
            result.setText(heard);
            engine.setText(r.error != null ? r.error
                    : String.format("%.1f s for the last %.1f s of speech.  ", r.millis / 1000f, r.seconds) + (r.millis > 0 ? engineLine() : ""));
        }
        @Override public void stopped() {
            working = false;
            if (heard.isEmpty()) result.setText("(heard nothing)");
            showDictation();
        }
    };

    private static String join(String a, String b) { return a.isEmpty() ? b : b.isEmpty() ? a : a + " " + b; }

    private void recognise(final short[] pcm) {
        final boolean multi = multilingual;
        final String l = LANGS[lang];
        working = true;
        showDictation();
        new Thread(() -> {
            final Engine.Result r = Engine.run(getApplicationContext(), pcm, pcm.length, multi, l);
            Log.i("dictate", "result: npu=" + r.npu + " ms=" + r.millis + " speech=" + r.seconds + " error=" + r.error + " text=" + r.text);
            runOnUiThread(() -> {
                working = false;
                result.setText(r.error != null ? "" : r.text.isEmpty() ? "(heard nothing)" : r.text);
                engine.setText(r.error != null ? r.error
                        : String.format("%.1f s for %.1f s of speech.  ", r.millis / 1000f, r.seconds) + (r.millis > 0 ? engineLine() : ""));
                showDictation();
            });
        }, "recognise").start();
    }

    /** For testing without speaking: start the app with --es wav <name> to recognise that WAV file (16 kHz mono) from the app's own folder. */
    private void testFile(Intent i) {
        String name = i == null ? null : i.getStringExtra("wav");
        if (name == null || name.contains("/") || name.contains("..")) return;
        File f = new File(getExternalFilesDir(null), name);
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] raw = new byte[(int) Math.min(f.length(), 2L * RATE * 120)];
            int n = 0;
            for (int k; n < raw.length && (k = in.read(raw, n, raw.length - n)) > 0; ) n += k;
            short[] pcm = new short[Math.max(0, (n - 44) / 2)];
            for (int s = 0; s < pcm.length; s++) pcm[s] = (short) ((raw[44 + 2 * s] & 0xff) | (raw[45 + 2 * s] << 8));
            if (!i.getBooleanExtra("stream", false)) { recognise(pcm); return; }
            heard = "";
            stream.begin(this, multilingual, LANGS[lang], listener);
            showDictation();
            new Thread(() -> {
                for (int at = 0; at < pcm.length; at += 1600) {
                    short[] b = java.util.Arrays.copyOfRange(pcm, at, Math.min(pcm.length, at + 1600));
                    stream.feed(b, b.length);
                    try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                }
                stream.feed(new short[16000], 16000);
                runOnUiThread(() -> { stream.finish(); working = true; showDictation(); });
            }, "test-stream").start();
        } catch (Exception e) { engine.setText("Cannot read " + name + ": " + e.getMessage()); }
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

    private LinearLayout.LayoutParams full() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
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
