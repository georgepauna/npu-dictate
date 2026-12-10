package io.github.georgepauna.dictate;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;

/**
 * The dictation keyboard: one bar with a large microphone key. Tap and talk: the text goes into whatever field has the cursor
 * while you speak (underlined while it may still change, fixed at each pause). Tap again to stop. The small keys: back to the previous keyboard, language (two-language recogniser only), space, delete, enter.
 */
public final class DictateIme extends InputMethodService {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Stream stream = new Stream();
    private String lead;                   // " " or "" put before the stretch now being written; null between stretches
    private SharedPreferences prefs;
    private Button talk, language;
    private boolean working;
    private String note;

    @Override public View onCreateInputView() {
        prefs = getSharedPreferences("dictate", MODE_PRIVATE);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(18, 22, 28));
        int pad = dp(6);
        bar.setPadding(pad, pad, pad, pad);

        bar.addView(key("⌨", v -> previousKeyboard()), small());
        language = key("EN", v -> { prefs.edit().putInt("lang", 1 - prefs.getInt("lang", 0)).apply(); show(); });
        bar.addView(language, small());
        talk = key("", v -> toggle());
        talk.setTextSize(17);
        bar.addView(talk, new LinearLayout.LayoutParams(0, dp(64), 1));
        bar.addView(key("␣", v -> type(" ")), small());
        bar.addView(key("⌫", v -> sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DEL)), small());
        bar.addView(key("⏎", v -> sendKeyChar('\n')), small());
        show();
        return bar;
    }

    @Override public boolean onEvaluateFullscreenMode() { return false; }

    @Override public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        note = null;
        show();
        // Have the model in memory before the first sentence.
        final boolean multi = prefs.getBoolean("multilingual", false);
        if (!Engine.isLoaded() && Models.ready(this, multi)) new Thread(() -> Engine.load(getApplicationContext(), multi), "load").start();
    }

    @Override public void onFinishInputView(boolean finishing) {
        super.onFinishInputView(finishing);
        if (stream.isOn()) { stream.stop(); working = true; }
        show();
    }

    private void toggle() {
        if (working) return;
        final boolean multi = prefs.getBoolean("multilingual", false);
        if (stream.isOn()) { stream.stop(); working = true; show(); return; }
        lead = null;
        note = Models.ready(this, multi) ? stream.start(this, multi, prefs.getInt("lang", 0) == 1 ? "ro" : "en", listener)
                : "Open the Dictate app to download the model";
        show();
    }

    private final Stream.Listener listener = new Stream.Listener() {
        @Override public void partial(String text) {
            InputConnection ic = getCurrentInputConnection();
            if (ic == null || text.isEmpty()) return;
            if (lead == null) lead = spaceNeeded(ic) ? " " : "";
            ic.setComposingText(lead + text, 1);
        }
        @Override public void done(String text, Engine.Result r) {
            InputConnection ic = getCurrentInputConnection();
            if (r.error != null) note = r.error;
            if (ic != null) {
                if (lead == null) lead = spaceNeeded(ic) ? " " : "";
                ic.commitText(text.isEmpty() ? "" : lead + text, 1);          // replaces the underlined preview
            }
            lead = null;
            show();
        }
        @Override public void stopped() {
            working = false;
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) ic.finishComposingText();
            show();
        }
    };

    private static boolean spaceNeeded(InputConnection ic) {
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        return before != null && before.length() == 1 && !Character.isWhitespace(before.charAt(0));
    }

    /** Inserts text at the cursor. */
    private void type(String s) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ic.commitText(s, 1);
    }

    private void previousKeyboard() {
        stream.stop();
        if (!switchToPreviousInputMethod()) ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showInputMethodPicker();
    }

    private void show() {
        if (talk == null) return;
        boolean multi = prefs.getBoolean("multilingual", false);
        language.setVisibility(multi ? View.VISIBLE : View.GONE);
        language.setText(prefs.getInt("lang", 0) == 1 ? "RO" : "EN");
        boolean on = stream.isOn();
        talk.setText(working ? "Finishing…" : on ? "Listening  ·  tap to stop"
                : note != null ? note + "  ·  tap to dictate" : "Tap to dictate");
        talk.setBackgroundColor(on ? Color.rgb(79, 209, 165) : Color.rgb(40, 48, 60));
        talk.setTextColor(on ? Color.rgb(12, 20, 18) : Color.rgb(232, 238, 245));
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout.LayoutParams small() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(56), dp(64));
        p.setMargins(dp(3), 0, dp(3), 0);
        return p;
    }

    private Button key(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(20); b.setOnClickListener(l);
        b.setBackgroundColor(Color.rgb(40, 48, 60));
        b.setTextColor(Color.rgb(232, 238, 245));
        b.setPadding(0, 0, 0, 0);
        return b;
    }
}
