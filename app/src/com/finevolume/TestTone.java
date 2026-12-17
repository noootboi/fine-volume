package com.finevolume;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/** A soft, steady tone for hearing the fine steps without opening a music app. */
final class TestTone {
    private static final int RATE = 48000;
    private AudioTrack track;

    boolean isPlaying() {
        return track != null;
    }

    int sessionId() {
        return track == null ? 0 : track.getAudioSessionId();
    }

    void start() {
        if (track != null) return;
        int frames = RATE; // one second, looped; 440 Hz fits a whole number of waves
        short[] data = new short[frames];
        for (int i = 0; i < frames; i++) {
            data[i] = (short) (Math.sin(2 * Math.PI * 440 * i / RATE) * 0.25 * Short.MAX_VALUE);
        }
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 2)
                .build();
        t.write(data, 0, frames);
        t.setLoopPoints(0, frames, -1);
        t.play();
        track = t;
    }

    void stop() {
        if (track == null) return;
        try {
            track.stop();
        } catch (IllegalStateException ignored) {
        }
        track.release();
        track = null;
    }
}
