package com.finevolume;

import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;

/**
 * The one system-wide gain: an audio effect on the phone's whole sound output (session 0),
 * always on, of which only the gain changes.
 *
 * It uses the phone's gain effect (DynamicsProcessing) when this app can control it. If
 * another app already holds that effect on the whole output (an equaliser app, say), the
 * two would fight, so it uses a plain loudness gain instead, and the equaliser as a last
 * resort.
 */
final class GainEffect {
    static final int GAIN = 0;
    static final int LOUDNESS = 1;
    static final int EQUALISER = 2;

    /** Effect priority: above the usual 0, below apps that insist (they keep theirs). */
    private static final int PRIORITY = 1000;
    /** Equal equaliser bands cut music by about this fraction less than they're set to. */
    private static final float EQ_COMP = 1.15f;

    interface LostListener {
        void onLost(GainEffect e);
    }

    final int kind;
    final float maxCutDb;
    private final AudioEffect effect;
    private float lastDb = Float.NaN;
    private boolean warned;
    /** Kept up to date by the effect's own notices, so a change needs no extra question. */
    private volatile boolean control = true;
    private int setsSinceCheck;
    private short eqMin;
    private short eqBands;

    private GainEffect(int kind, AudioEffect effect, float maxCutDb) {
        this.kind = kind;
        this.effect = effect;
        this.maxCutDb = maxCutDb;
    }

    /**
     * Makes the best effect this app can control. `skipGain` leaves out the gain effect
     * (another app took it earlier). Returns null if the phone gives none yet (just after an
     * install, Android may not know the app for a few seconds).
     */
    static GainEffect create(boolean skipGain, final LostListener lost) {
        GainEffect g = null;
        if (!skipGain) g = gain();
        if (g == null) g = loudness();
        if (g == null) g = equaliser();
        if (g != null && lost != null) {
            final GainEffect made = g;
            made.control = made.hasControl();
            g.effect.setControlStatusListener(new AudioEffect.OnControlStatusChangeListener() {
                @Override
                public void onControlStatusChange(AudioEffect e, boolean granted) {
                    made.control = granted;
                    if (!granted) lost.onLost(made);
                }
            });
        }
        return g;
    }

    private static GainEffect gain() {
        try {
            DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0, false, 0, false, 0, false).build();
            DynamicsProcessing dp = new DynamicsProcessing(PRIORITY, 0, cfg);
            if (!dp.hasControl()) {
                Diag.w("another app controls the system-wide gain effect");
                dp.release();
                return null;
            }
            dp.setInputGainAllChannelsTo(0f);
            dp.setEnabled(true);
            Diag.i("system-wide gain effect ready");
            return new GainEffect(GAIN, dp, 60f);
        } catch (Throwable t) {
            Diag.w("gain effect unavailable on the whole output: " + t.getMessage());
            return null;
        }
    }

    private static GainEffect loudness() {
        try {
            LoudnessEnhancer le = new LoudnessEnhancer(0);
            // It must be able to lower the sound, not only raise it
            le.setTargetGain(-600);
            if (le.hasControl() && le.getTargetGain() <= -599f) {
                le.setTargetGain(0);
                le.setEnabled(true);
                Diag.i("system-wide plain gain (loudness effect) ready");
                return new GainEffect(LOUDNESS, le, 40f);
            }
            Diag.w("loudness effect can't lower the sound here");
            le.release();
        } catch (Throwable t) {
            Diag.w("loudness effect unavailable on the whole output: " + t.getMessage());
        }
        return null;
    }

    private static GainEffect equaliser() {
        try {
            Equalizer eq = new Equalizer(PRIORITY, 0);
            if (!eq.hasControl()) Diag.w("another app also controls the equaliser");
            eq.setEnabled(true);
            float range = -eq.getBandLevelRange()[0] / 100f;
            Diag.i("system-wide equaliser ready, range " + Math.round(range) + " dB");
            GainEffect g = new GainEffect(EQUALISER, eq, Math.max(3f, range / EQ_COMP));
            g.eqMin = eq.getBandLevelRange()[0];
            g.eqBands = eq.getNumberOfBands();
            return g;
        } catch (Throwable t) {
            Diag.w("equaliser unavailable on the whole output: " + t);
            return null;
        }
    }

    /** The next change checks that the effect is still on (another app may switch it off). */
    void checkSoon() {
        setsSinceCheck = 0;
    }

    /** Sets the gain, in dB (0 or less). Skips repeats, and does nothing without control. */
    void set(float db) {
        float g = db < -0.05f ? db : 0f;
        if (g == lastDb) return;
        try {
            if (!control) {
                if (!warned) {
                    warned = true;
                    Diag.w("no control of the " + name() + "; the gain may not apply");
                }
                return;
            }
            switch (kind) {
                case GAIN:
                    ((DynamicsProcessing) effect).setInputGainAllChannelsTo(g);
                    break;
                case LOUDNESS:
                    ((LoudnessEnhancer) effect).setTargetGain(Math.round(g * 100f));
                    break;
                default:
                    setEqualiser(g);
            }
            // Always on: at 0 dB on the phone's own steps, never switched off. Checked now
            // and then, not on every 10 ms change
            if (setsSinceCheck++ % 64 == 0 && !effect.getEnabled()) effect.setEnabled(true);
            lastDb = g;
        } catch (RuntimeException ex) {
            Diag.w("gain change failed: " + ex);
        }
    }

    private void setEqualiser(float g) {
        Equalizer q = (Equalizer) effect;
        short lvl = (short) Math.max(eqMin, Math.min(0, Math.round(g * EQ_COMP * 100f)));
        // Every band in one call, so no half-changed shape is heard
        Equalizer.Settings st = new Equalizer.Settings();
        st.curPreset = -1;
        st.numBands = eqBands;
        st.bandLevels = new short[st.numBands];
        for (int b = 0; b < st.numBands; b++) st.bandLevels[b] = lvl;
        try {
            q.setProperties(st);
        } catch (RuntimeException ex) {
            for (short b = 0; b < st.numBands; b++) q.setBandLevel(b, lvl);
        }
    }

    boolean hasControl() {
        try {
            return effect.hasControl();
        } catch (RuntimeException e) {
            return false;
        }
    }

    boolean enabled() {
        try {
            return effect.getEnabled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Slower effects apply a new gain a moment later than the phone applies its step. */
    boolean slow() {
        return kind != GAIN;
    }

    String name() {
        switch (kind) {
            case GAIN:
                return "gain effect";
            case LOUDNESS:
                return "plain gain (loudness effect)";
            default:
                return "equaliser";
        }
    }

    void release() {
        try {
            effect.release();
        } catch (RuntimeException ignored) {
        }
    }
}
