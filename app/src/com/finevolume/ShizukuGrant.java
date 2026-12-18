package com.finevolume;

import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;

/**
 * Grants Fine Volume the DUMP permission through Shizuku, so no computer is needed.
 * Shizuku runs the same "pm grant" command a computer would, once, and is not needed afterwards.
 */
final class ShizukuGrant {
    interface Callback {
        /** Called on the main thread with a message for the screen. */
        void onResult(boolean granted, String message);
    }

    private static final int REQUEST_CODE = 4217;
    private static HandlerThread worker;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final String packageName;
    private final Callback callback;
    private Shizuku.OnRequestPermissionResultListener listener;
    private Shizuku.OnBinderReceivedListener binderListener;

    ShizukuGrant(String packageName, Callback callback) {
        this.packageName = packageName;
        this.callback = callback;
    }

    /** True when the Shizuku app is installed and its service is running. */
    static boolean running() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Starts the grant. Shizuku hands its connection to the app a moment after the app comes
     * to the front, so if it isn't here yet, wait up to 3 seconds for it.
     */
    void start() {
        if (running()) {
            ask();
            return;
        }
        try {
            binderListener = new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    if (binderListener == null) return;
                    removeBinderListener();
                    main.removeCallbacks(notRunning);
                    ask();
                }
            };
            Shizuku.addBinderReceivedListenerSticky(binderListener, main);
        } catch (Throwable ignored) {
            binderListener = null;
        }
        if (binderListener != null) main.postDelayed(notRunning, 3000);
    }

    private final Runnable notRunning = new Runnable() {
        @Override
        public void run() {
            removeBinderListener();
            if (running()) {
                ask();
                return;
            }
            callback.onResult(false, "Shizuku isn't running. Open the Shizuku app, start it, "
                    + "then tap this button again.");
        }
    };

    private void removeBinderListener() {
        if (binderListener == null) return;
        try {
            Shizuku.removeBinderReceivedListener(binderListener);
        } catch (Throwable ignored) {
        }
        binderListener = null;
    }

    private void ask() {
        try {
            if (Shizuku.isPreV11()) {
                finish(false, "This Shizuku is too old. Update Shizuku, then try again.");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                runGrant();
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                finish(false, "Shizuku was told not to ask again for Fine Volume. Allow Fine "
                        + "Volume in the Shizuku app, then tap this button again.");
                return;
            }
            listener = new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (requestCode != REQUEST_CODE) return;
                    removeListener();
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        runGrant();
                    } else {
                        finish(false, "Shizuku access wasn't allowed, so nothing changed.");
                    }
                }
            };
            Shizuku.addRequestPermissionResultListener(listener);
            Shizuku.requestPermission(REQUEST_CODE);
        } catch (Throwable t) {
            removeListener();
            finish(false, "Shizuku didn't answer (" + t.getClass().getSimpleName()
                    + "). Restart Shizuku and try again.");
        }
    }

    /** Stops listening, for when the screen goes away. */
    void cancel() {
        main.removeCallbacks(notRunning);
        removeBinderListener();
        removeListener();
    }

    private void removeListener() {
        if (listener == null) return;
        try {
            Shizuku.removeRequestPermissionResultListener(listener);
        } catch (Throwable ignored) {
        }
        listener = null;
    }

    private static synchronized Handler workerHandler() {
        if (worker == null) {
            worker = new HandlerThread("fine-volume-shizuku");
            worker.start();
        }
        return new Handler(worker.getLooper());
    }

    /** Runs "pm grant" through Shizuku off the main thread. */
    private void runGrant() {
        workerHandler().post(new Runnable() {
            @Override
            public void run() {
                String error = null;
                try {
                    // Shizuku.newProcess is not public in this API version, so call it directly.
                    Method m = Shizuku.class.getDeclaredMethod("newProcess",
                            String[].class, String[].class, String.class);
                    m.setAccessible(true);
                    Process p = (Process) m.invoke(null, new Object[] {
                            new String[] {"pm", "grant", packageName, "android.permission.DUMP"},
                            null, null});
                    String err = readAll(p.getErrorStream());
                    int code = p.waitFor();
                    if (code != 0) {
                        error = "the grant command failed (code " + code + ")"
                                + (err.isEmpty() ? "" : ": " + err);
                    }
                    p.destroy();
                } catch (Throwable t) {
                    Throwable c = t.getCause() != null ? t.getCause() : t;
                    error = c.getClass().getSimpleName();
                }
                final String failure = error;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (failure == null) {
                            callback.onResult(true, "Done. Fine Volume can now find playing apps. "
                                    + "You can stop Shizuku if you like; this stays on.");
                        } else {
                            callback.onResult(false, "Shizuku couldn't give the permission ("
                                    + failure + ").");
                        }
                    }
                });
            }
        });
    }

    private static String readAll(java.io.InputStream in) {
        StringBuilder b = new StringBuilder();
        try {
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0 && b.length() < 400) b.append(new String(buf, 0, n, "UTF-8"));
            in.close();
        } catch (Throwable ignored) {
        }
        return b.toString().trim();
    }

    private void finish(final boolean ok, final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(ok, message);
            }
        });
    }
}
