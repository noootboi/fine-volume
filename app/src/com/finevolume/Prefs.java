package com.finevolume;

import android.content.Context;
import android.content.SharedPreferences;

/** The app's few settings, kept on the phone only. */
final class Prefs {
    static final int MODE_GLOBAL = 0;
    static final int MODE_PER_APP = 1;

    static final int MIN_SPLIT = 1;
    static final int MAX_SPLIT = 20;
    static final int DEFAULT_SPLIT = 4;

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

    /** How many fine steps each of the phone's own media steps is split into. */
    static int split(Context c) {
        int s = of(c).getInt("split", DEFAULT_SPLIT);
        return Math.max(MIN_SPLIT, Math.min(MAX_SPLIT, s));
    }

    static void setSplit(Context c, int split) {
        of(c).edit().putInt("split", split).apply();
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
