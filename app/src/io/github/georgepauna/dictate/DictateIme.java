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
 * while you speak (underlined while it may still change, fixed at each pause). Tap again to stop. The small keys: back to the previous keyboard, language (two-language recogniser only), space, enter, and at the far right the
 * correction key: while it is held dictation is paused; dragging it to the left selects the text before the cursor word by
 * word, and letting go deletes the selection and dictation goes on. A short tap deletes one character.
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
        bar.addView(key("⏎", v -> sendKeyChar('\n')), small());
        Button fix = key("⌫", null);
        fix.setOnTouchListener((v, e) -> hold(e));
        bar.addView(fix, small());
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
            if (ic != null && !(text.isEmpty() && lead == null)) {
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

    // ---------------------------------------------------------------- the correction key
    private boolean holding, held;         // finger down; and the text before the cursor has been read
    private float downX;
    private long downAt;
    private int words;                     // how many words the drag has selected
    private int cursor = -1;               // where the cursor is in the field, when the field tells us
    private int[] cuts = {0};              // cuts[k]: characters before the cursor that make up its last k words

    private final Runnable waitForText = new Runnable() {
        @Override public void run() {
            if (!holding) return;
            // What was being said when the key went down is still on its way into the field: read the field after that.
            if (stream.busy() || lead != null) { ui.postDelayed(this, 40); return; }
            readField();
            select();
        }
    };

    private boolean hold(android.view.MotionEvent e) {
        switch (e.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                holding = true; held = false; words = 0; downX = e.getRawX(); downAt = e.getEventTime();
                stream.pause();
                show();
                waitForText.run();
                return true;
            case android.view.MotionEvent.ACTION_MOVE: {
                if (!holding) return true;
                float left = downX - e.getRawX() - dp(16);                     // the first 16 dp are no drag yet
                int n = left <= 0 ? 0 : 1 + (int) (left / dp(22));             // then a word every 22 dp
                if (n != words) { words = n; select(); show(); }
                return true;
            }
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL: {
                if (!holding) return true;
                holding = false;
                InputConnection ic = getCurrentInputConnection();
                boolean cancelled = e.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL;
                int k = Math.min(words, cuts.length - 1);
                if (ic != null && held && k > 0) {
                    if (cancelled) { if (cursor >= 0) ic.setSelection(cursor, cursor); }
                    else if (cursor >= 0) { ic.setSelection(cursor - cuts[k], cursor); ic.commitText("", 1); }
                    else ic.deleteSurroundingText(cuts[k], 0);
                } else if (!cancelled && words == 0 && e.getEventTime() - downAt < 300) {
                    sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DEL);    // a tap: one character
                }
                words = 0;
                stream.resume();
                show();
                return true;
            }
        }
        return false;
    }

    /** Reads the text before the cursor and where its words begin. */
    private void readField() {
        InputConnection ic = getCurrentInputConnection();
        cuts = new int[]{0}; cursor = -1; held = true;
        if (ic == null) return;
        android.view.inputmethod.ExtractedText et = ic.getExtractedText(new android.view.inputmethod.ExtractedTextRequest(), 0);
        if (et != null && et.selectionEnd >= 0) cursor = et.startOffset + et.selectionEnd;
        CharSequence before = ic.getTextBeforeCursor(4000, 0);
        if (before == null) return;
        java.util.ArrayList<Integer> c = new java.util.ArrayList<>();
        c.add(0);
        int i = before.length();
        while (i > 0) {
            while (i > 0 && Character.isWhitespace(before.charAt(i - 1))) i--;     // the gap after the word
            while (i > 0 && !Character.isWhitespace(before.charAt(i - 1))) i--;    // the word, with its punctuation
            int j = i;
            while (j > 0 && Character.isWhitespace(before.charAt(j - 1))) j--;     // and the gap before it, so no double space stays
            c.add(before.length() - j);
        }
        cuts = new int[c.size()];
        for (int k = 0; k < cuts.length; k++) cuts[k] = c.get(k);
        if (cursor >= 0 && cursor < before.length()) cursor = -1;                  // the two do not fit together: do without selection
    }

    /** Shows the drag as a selection in the field. */
    private void select() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !held || cursor < 0) return;
        int k = Math.min(words, cuts.length - 1);
        ic.setSelection(cursor - cuts[k], cursor);
    }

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
        int k = Math.min(words, cuts.length - 1);
        talk.setText(holding ? (words == 0 ? (on ? "Paused  ·  drag left to select" : "Drag left to select")
                        : "Let go to delete " + (k == 1 ? "1 word" : k + " words"))
                : working ? "Finishing…" : on ? "Listening  ·  tap to stop"
                : note != null ? note + "  ·  tap to dictate" : "Tap to dictate");
        boolean lit = on && !holding;
        talk.setBackgroundColor(holding && words > 0 ? Color.rgb(214, 96, 96) : lit ? Color.rgb(79, 209, 165) : Color.rgb(40, 48, 60));
        talk.setTextColor(lit ? Color.rgb(12, 20, 18) : Color.rgb(232, 238, 245));
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout.LayoutParams small() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(56), dp(64));
        p.setMargins(dp(3), 0, dp(3), 0);
        return p;
    }

    private Button key(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(20); if (l != null) b.setOnClickListener(l);
        b.setBackgroundColor(Color.rgb(40, 48, 60));
        b.setTextColor(Color.rgb(232, 238, 245));
        b.setPadding(0, 0, 0, 0);
        return b;
    }
}
