package com.finevolume;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Logs a line and keeps the last few hundred in memory, so the report can show them
 * (Android may not let an app read its own log back). Nothing is written to storage.
 */
final class Diag {
    private static final int KEEP = 300;
    private static final ArrayDeque<String> lines = new ArrayDeque<String>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private Diag() {}

    static void i(String msg) {
        Log.i(VolumeEngine.TAG, msg);
        keep("I " + msg);
    }

    static void w(String msg) {
        Log.w(VolumeEngine.TAG, msg);
        keep("W " + msg);
    }

    private static synchronized void keep(String s) {
        lines.addLast(TIME.format(new Date()) + " " + s);
        while (lines.size() > KEEP) lines.removeFirst();
    }

    static synchronized String recent() {
        StringBuilder b = new StringBuilder();
        for (String s : lines) b.append(s).append('\n');
        return b.toString();
    }
}
