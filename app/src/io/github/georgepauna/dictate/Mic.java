package io.github.georgepauna.dictate;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** Records speech into memory: 16 kHz mono, at most two minutes. */
final class Mic {
    private static final int MAX = Engine.RATE * 120;
    private final short[] data = new short[MAX];
    private volatile int count;
    private volatile boolean on;
    private Thread thread;

    boolean isOn() { return on; }
    float seconds() { return count / (float) Engine.RATE; }

    /** Returns null when recording started, otherwise what went wrong. */
    synchronized String start() {
        if (on) return null;
        int size = Math.max(AudioRecord.getMinBufferSize(Engine.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), Engine.RATE / 5 * 2);
        final AudioRecord ar;
        try {
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Engine.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2);
        } catch (SecurityException e) { return "No microphone permission: open the Dictate app once"; }
        if (ar.getState() != AudioRecord.STATE_INITIALIZED) { ar.release(); return "The microphone could not be opened"; }
        try { ar.startRecording(); } catch (Exception e) { ar.release(); return "The microphone could not be started"; }
        count = 0;
        on = true;
        thread = new Thread(() -> {
            short[] buf = new short[size / 2];
            try {
                while (on) {
                    int n = ar.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    int c = count, take = Math.min(n, MAX - c);
                    System.arraycopy(buf, 0, data, c, take);
                    count = c + take;
                }
            } finally {
                try { ar.stop(); } catch (Exception ignored) { }
                ar.release();
            }
        }, "mic");
        thread.start();
        return null;
    }

    /** Stops and returns the samples recorded (empty when not recording). */
    synchronized short[] stop() {
        if (!on) return new short[0];
        on = false;
        try { thread.join(2000); } catch (InterruptedException ignored) { }
        short[] out = new short[count];
        System.arraycopy(data, 0, out, 0, out.length);
        return out;
    }
}
