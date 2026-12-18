package com.finevolume.meter;

import android.app.Activity;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Visualizer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.TextView;

/** Plays a 440 Hz tone and logs the loudness of the whole output mix every 200 ms. */
public class MeterActivity extends Activity {
    private static final int RATE = 48000;
    private AudioTrack track;
    private Visualizer vis;
    private TextView view;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (vis != null) {
                int r = vis.getMeasurementPeakRms(m);
                Log.i("FVMeter", "rms=" + m.mRms + " peak=" + m.mPeak + " status=" + r);
                view.setText("Meter\nrms " + m.mRms / 100f + " dB");
            }
            handler.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        view = new TextView(this);
        view.setTextSize(28);
        view.setPadding(40, 200, 40, 40);
        setContentView(view);
    }

    /** Stands in for an equaliser app that holds the gain effect on the whole output. */
    private static DynamicsProcessing held;

    @Override
    protected void onResume() {
        super.onResume();
        if (held == null && getIntent().getBooleanExtra("hold_gain", false)) {
            try {
                DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, 2,
                        true, 4, false, 0, false, 0, false).build();
                held = new DynamicsProcessing(1337, 0, cfg);
                held.setEnabled(true);
                Log.i("FVMeter", "holding the gain effect on the whole output, control=" + held.hasControl());
            } catch (Throwable t) {
                Log.i("FVMeter", "couldn't hold the gain effect: " + t);
            }
        }
        int frames = RATE;
        short[] data = new short[frames];
        for (int i = 0; i < frames; i++) {
            data[i] = (short) (Math.sin(2 * Math.PI * 440 * i / RATE) * 0.25 * Short.MAX_VALUE);
        }
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 2)
                .build();
        track.write(data, 0, frames);
        track.setLoopPoints(0, frames, -1);
        track.play();
        // Like a music player, announce the sound session so effect apps can attach to it
        Intent open = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        open.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
        open.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName());
        open.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
        sendBroadcast(open);
        Log.i("FVMeter", "session=" + track.getAudioSessionId());
        try {
            vis = new Visualizer(0);
            vis.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
            vis.setEnabled(true);
        } catch (Throwable t) {
            Log.e("FVMeter", "visualizer failed: " + t);
            vis = null;
        }
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        if (vis != null) {
            vis.release();
            vis = null;
        }
        if (track != null) {
            Intent close = new Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
            close.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
            close.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName());
            sendBroadcast(close);
            track.stop();
            track.release();
            track = null;
        }
        super.onPause();
    }
}
