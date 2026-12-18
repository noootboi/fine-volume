package com.finevolume;

import android.content.Context;
import android.content.SharedPreferences;

/** The app's few settings, kept on the phone only. */
final class Prefs {
    static final int MODE_GLOBAL = 0;
    static final int MODE_PER_APP = 1;

    static final int MIN_TOTAL = 10;
    static final int MAX_TOTAL = 300;
    static final int DEFAULT_TOTAL = 105;
    static final int MIN_PER_PRESS = 1;
    static final int MAX_PER_PRESS = 20;
    static final int DEFAULT_PER_PRESS = 5;

    private Prefs() {}

    static SharedPreferences of(Context c) {
        return c.getApplicationContext().getSharedPreferences("fine_volume", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return of(c).getBoolean("enabled", true);
    }

    static void setEnabled(Context c, boolean on) {
        of(c).edit().putBoolean("enabled", on).apply();
    }

    /** How many levels there are from silent to full volume. */
    static int totalSteps(Context c) {
        int t = of(c).getInt("total", DEFAULT_TOTAL);
        return Math.max(MIN_TOTAL, Math.min(MAX_TOTAL, t));
    }

    /** How many levels one press of a volume button moves. */
    static int perPress(Context c) {
        int k = of(c).getInt("per_press", DEFAULT_PER_PRESS);
        return Math.max(MIN_PER_PRESS, Math.min(Math.min(MAX_PER_PRESS, totalSteps(c)), k));
    }

    static void setSteps(Context c, int total, int perPress) {
        SharedPreferences.Editor e = of(c).edit();
        int k = Math.max(MIN_PER_PRESS, Math.min(MAX_PER_PRESS, perPress));
        e.putInt("total", gridTotal(total, k));
        e.putInt("per_press", k);
        // Settings from before, when each stock step was split into parts, no longer apply
        if (of(c).contains("split")) {
            e.remove("split");
            e.remove("level");
        }
        e.commit();
    }

    /**
     * The total rounded to a whole number of presses, so the last press up is as big as
     * every other one.
     */
    static int gridTotal(int total, int k) {
        int t = Math.max(MIN_TOTAL, Math.min(MAX_TOTAL, total));
        int n = Math.max(1, Math.round(t / (float) k));
        t = n * k;
        while (t > MAX_TOTAL) t -= k;
        while (t < MIN_TOTAL) t += k;
        return t;
    }

    /** Clears a level saved on the old scale (stock steps split into parts), once. */
    static void forgetOldScale(Context c) {
        if (of(c).contains("split")) of(c).edit().remove("split").remove("level").commit();
    }

    static int level(Context c) {
        return of(c).getInt("level", -1);
    }

    static void setLevel(Context c, int level) {
        of(c).edit().putInt("level", level).apply();
    }

    static int mode(Context c) {
        return of(c).getInt("mode", MODE_GLOBAL);
    }

    static void setMode(Context c, int mode) {
        of(c).edit().putInt("mode", mode).apply();
    }

    static boolean panel(Context c) {
        return of(c).getBoolean("panel", true);
    }

    static void setPanel(Context c, boolean on) {
        of(c).edit().putBoolean("panel", on).apply();
    }
}
