package com.finevolume;

/**
 * All of Fine Volume's arithmetic, with no Android code in it: which loudness each level
 * means, which of the phone's own steps plays it, how much gain makes up the difference, how
 * a press moves the level, and how the sound is carried across a change of the phone's step.
 *
 * It only takes numbers and returns numbers, so it can be tested on its own and moved to
 * another language (see docs/rust-migration.md) without touching the rest of the app.
 */
final class LevelMath {
    /** How far below the phone's quietest step the quietest level goes, in dB. */
    static final float BELOW_FIRST_STEP_DB = 12f;

    /** The phone's loudness at each of its own steps, in dB below full volume; [0] is silent. */
    final float[] curve;
    /** Levels from silent to full volume. */
    final int total;
    /** Levels moved by one press. */
    final int perPress;
    /** The phone's lowest allowed step (usually 0). */
    final int minStep;
    /** How far the current gain effect can lower the sound, in dB (positive). */
    final float maxCut;

    LevelMath(float[] curve, int total, int perPress, int minStep, float maxCut) {
        this.curve = curve;
        this.total = Math.max(1, total);
        this.perPress = Math.max(1, perPress);
        this.minStep = Math.max(0, minStep);
        this.maxCut = maxCut;
    }

    int maxStep() {
        return curve.length - 1;
    }

    /** Loudness of the quietest level above silent's floor, in dB. */
    float floorDb() {
        return curve[1] - Math.min(BELOW_FIRST_STEP_DB, maxCut - 1f);
    }

    /**
     * Loudness wanted for a level, in dB. Levels are spread evenly in loudness from the floor
     * to the phone's full volume, so every press changes the sound by the same amount.
     */
    float targetDb(int lvl) {
        if (lvl <= 0) return curve[0];
        float lo = floorDb();
        float hi = curve[maxStep()];
        if (lvl >= total) return hi;
        return lo + (hi - lo) * lvl / total;
    }

    /** The quietest phone step at least as loud as level lvl. Level 0 is the lowest step. */
    int stepFor(int lvl) {
        if (lvl <= 0) return minStep;
        float t = targetDb(lvl);
        for (int i = Math.max(1, minStep); i <= maxStep(); i++) {
            if (curve[i] >= t - 0.01f) return i;
        }
        return maxStep();
    }

    /** The gain, in dB (0 or less), that brings phone step `step` down to level lvl. */
    float gainDb(int lvl, int step) {
        if (step <= 0) return 0f;
        float g = targetDb(lvl) - curve[Math.min(step, maxStep())];
        if (g > 0f) return 0f;
        return Math.max(g, -maxCut);
    }

    /** The loudest level that phone step `step` can play without gain above 0 dB. */
    int levelAtOrBelow(int step) {
        if (step <= 0) return 0;
        step = Math.min(step, maxStep());
        float lo = floorDb();
        float hi = curve[maxStep()];
        if (hi - lo < 0.1f) return total;
        int l = (int) Math.floor((curve[step] - lo) / (hi - lo) * total + 1e-3);
        return clamp(l, 1, total);
    }

    /** The level on the press grid at or below lvl (a multiple of the press size). */
    int onGrid(int lvl) {
        if (lvl <= 0) return 0;
        int g = (lvl / perPress) * perPress;
        return g <= 0 ? Math.min(lvl, perPress) : g;
    }

    /**
     * The level after `presses` presses from `cur` (negative goes down). A level between
     * grid points (from the slider) moves to the next grid point in that direction first.
     */
    int afterPresses(int cur, int presses) {
        int base = (cur / perPress) * perPress;
        int next;
        if (presses > 0) {
            next = base + presses * perPress;
        } else {
            next = (cur % perPress == 0 ? cur : base + perPress) + presses * perPress;
        }
        return clamp(next, 0, total);
    }

    /** About how much one press changes the loudness, in dB. */
    float dbPerPress() {
        return (curve[maxStep()] - floorDb()) * perPress / total;
    }

    /** The same loudness on another scale (when the number of levels changes). */
    static int rescale(int lvl, int oldTotal, int newTotal, int newPerPress) {
        int scaled = Math.round(lvl * (float) newTotal / Math.max(1, oldTotal));
        int k = Math.max(1, newPerPress);
        return clamp(Math.round(scaled / (float) k) * k, 0, newTotal);
    }

    /**
     * The total rounded to a whole number of presses, so the last press up is as big as
     * every other one.
     */
    static int gridTotal(int total, int perPress, int min, int max) {
        int k = Math.max(1, perPress);
        int t = clamp(total, min, max);
        t = Math.max(1, Math.round(t / (float) k)) * k;
        while (t > max) t -= k;
        while (t < min) t += k;
        return t;
    }

    // ---- Carrying the sound across a change of the phone's step ---------------------------

    /**
     * The gain for each tick of a glide across a change of the phone's step, and the tick at
     * which to ask the phone for the new step.
     *
     * Everything is worked out in the loudness of the sound itself (gain times step), which
     * glides in a straight line from where it is to where it's going. Before the step changes,
     * the gain alone carries it. The step changes at the moment the sound reaches what the new
     * step needs (going up: the old step's full loudness; going down: the new step's full
     * loudness), and from then on the gain carries it against the new step. So the step change
     * itself moves nothing.
     *
     * The phone applies a step a moment after it's asked. Going down, the gain waits
     * `downWaitTicks` before switching to the new step, so the sound can only dip, never jump
     * up. Going up with a slow effect, the gain switches `upLeadTicks` before the step is asked
     * for, for the same reason.
     */
    static final class Crossing {
        /** Gain in dB for each tick, the last being the final gain. */
        final float[] gainDb;
        /** The tick (index into gainDb) at which to ask for the new step, before that tick's gain. */
        final int stepAt;

        Crossing(float[] gainDb, int stepAt) {
            this.gainDb = gainDb;
            this.stepAt = stepAt;
        }
    }

    static Crossing crossing(float fromGainDb, float toGainDb, float oldStepDb, float newStepDb,
                             int ticks, int downWaitTicks, int upLeadTicks) {
        double r = amp(newStepDb - oldStepDb);
        double from = amp(fromGainDb);
        double to = amp(toGainDb) * r;
        boolean up = newStepDb > oldStepDb;
        int n = Math.max(2, ticks);
        int cross = n - 1;
        for (int i = 0; i < n; i++) {
            double o = from + (to - from) * (i + 1) / n;
            if (up ? o >= 1.0 - 1e-6 : o <= r + 1e-6) {
                cross = i;
                break;
            }
        }
        int extra = up ? 0 : downWaitTicks;
        float[] g = new float[n + extra];
        // Going up the gain switches to the new step's terms first (lowering it a little
        // early with a slow effect); going down it switches a little after the step
        int switchAt = up ? Math.max(0, cross - upLeadTicks) : cross + downWaitTicks;
        for (int i = 0; i < g.length; i++) {
            double o = from + (to - from) * Math.min(i + 1, n) / n;
            double gain = i >= switchAt ? o / r : o;
            g[i] = db(Math.min(1.0, gain));
        }
        g[g.length - 1] = toGainDb;
        return new Crossing(g, cross);
    }

    // ---- Small helpers --------------------------------------------------------------------

    static double amp(float db) {
        return Math.pow(10.0, db / 20.0);
    }

    static float db(double amp) {
        return amp <= 1e-4 ? -80f : (float) (20.0 * Math.log10(amp));
    }

    /** Number of ticks to move a gain smoothly: at most `step` of full level per tick. */
    static int rampTicks(float fromDb, float toDb, double step, int maxTicks) {
        return (int) Math.min(maxTicks, Math.ceil(Math.abs(amp(toDb) - amp(fromDb)) / step));
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
