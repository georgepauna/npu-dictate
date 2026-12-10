package io.github.georgepauna.dictate;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** The microphone as a stream: 16 kHz mono samples handed to a sink as they arrive. */
final class Mic {
    interface Sink { void audio(short[] samples, int count); }

    private volatile boolean on;
    private Thread thread;

    boolean isOn() { return on; }

    /** Returns null when recording started, otherwise what went wrong. */
    synchronized String start(final Sink sink) {
        if (on) return null;
        final int size = Math.max(AudioRecord.getMinBufferSize(Engine.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), Engine.RATE / 5 * 2);
        final AudioRecord ar;
        try {
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Engine.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2);
        } catch (SecurityException e) { return "No microphone permission: open the Dictate app once"; }
        if (ar.getState() != AudioRecord.STATE_INITIALIZED) { ar.release(); return "The microphone could not be opened"; }
        try { ar.startRecording(); } catch (Exception e) { ar.release(); return "The microphone could not be started"; }
        on = true;
        thread = new Thread(() -> {
            short[] buf = new short[1600];                     // a tenth of a second at a time
            try {
                while (on) {
                    int n = ar.read(buf, 0, buf.length);
                    if (n > 0) sink.audio(buf, n);
                }
            } finally {
                try { ar.stop(); } catch (Exception ignored) { }
                ar.release();
            }
        }, "mic");
        thread.start();
        return null;
    }

    synchronized void stop() {
        if (!on) return;
        on = false;
        try { thread.join(2000); } catch (InterruptedException ignored) { }
    }
}
