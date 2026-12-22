package com.finevolume;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fine Volume's media volume: the phone's own step plus one always-on system-wide gain.
 *
 * Every change runs on one background thread ("fine-volume"), in order, so there are no locks
 * and the main thread (which answers the volume buttons) never waits. Other threads only read
 * the volatile fields. The arithmetic lives in LevelMath; this class does the Android side.
 */
final class VolumeEngine {
    static final String TAG = "FineVolume";
    private static final int STREAM = AudioManager.STREAM_MUSIC;

    /** Gain changes move the sound's level by at most this fraction per tick. */
    private static final double RAMP_STEP = 0.06;
    private static final long TICK_MS = 10;
    private static final int RAMP_TICKS = 8;
    /** The glide that carries a change of the phone's step (10 ms ticks). */
    private static final int CROSS_TICKS = 10;
    private static final int DOWN_WAIT_TICKS = 4;
    private static final int UP_LEAD_TICKS = 2;
    /** With Bluetooth absolute volume the headphones apply the step, more slowly. */
    private static final long DEVICE_SETTLE_MS = 250;
    /** A ±1 step change this soon after this app's own is the phone adjusting it. */
    private static final long NUDGE_WINDOW_MS = 1200;
    /**
     * Some phones (Raymond's Motorola on Android 17) also move their own step by one for a
     * volume button press that this app took. A step change this soon after a press, in
     * the press's direction, is part of that press, not a separate change.
     */
    private static final long KEY_ECHO_WINDOW_MS = 2000;
    /** After a button press the phone's step is read again at these times, so its own
     *  move is undone within a moment instead of whenever Android sends a notice. */
    private static final long[] KEY_CHECKS_MS = {40, 120, 250, 450, 750, 1100, 1500};
    private static final Object KEY_CHECK = new Object();
    /** A change that no press explains is looked at again this much later before following it. */
    private static final long OUTSIDE_RECHECK_MS = 300;

    interface Listener {
        void onVolumeChanged();
    }

    interface ReportCallback {
        void onReport(String text);
    }

    private static VolumeEngine sInstance;

    static synchronized VolumeEngine get(Context c) {
        if (sInstance == null) sInstance = new VolumeEngine(c.getApplicationContext());
        return sInstance;
    }

    private final Context ctx;
    private final AudioManager am;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler worker;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private final AtomicInteger pendingPresses = new AtomicInteger();
    private static final int NO_LEVEL = Integer.MIN_VALUE;
    private final AtomicInteger pendingLevel = new AtomicInteger(NO_LEVEL);
    private static final AudioAttributes MEDIA =
            new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
    /** How often the output (speaker, headphones) is looked up again, at most. */
    private static final long OUTPUT_CHECK_MS = 2000;
    /** The level is saved this long after the last change, not on every press. */
    private static final long SAVE_DELAY_MS = 1000;
    private static final Object SAVE = new Object();

    // Written only on the worker thread; read anywhere
    private volatile boolean active;
    private volatile int level = -1;
    private volatile float gain;
    private volatile String status = "Starting...";
    private volatile GainEffect effect;
    private volatile float[] curve;
    private volatile boolean volumeAtDevice;
    private volatile int outputType = -1;

    // Set by the button service, read on the worker
    private volatile long lastUpKeyAt;
    private volatile long lastDownKeyAt;

    // Worker thread only
    private int expectedStep = -1;
    private long lastOwnStepAt;
    private boolean reasserted;
    private boolean deferring;
    private boolean gainRefused;
    private int retries;
    private LevelMath math;
    private int minStep = -1;
    private int maxStep = -1;
    private long outputCheckedAt;

    private VolumeEngine(Context c) {
        ctx = c;
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        HandlerThread t = new HandlerThread("fine-volume");
        t.start();
        worker = new Handler(t.getLooper());
        Prefs.forgetOldScale(c);
    }

    // ---- Reading (any thread, never waits) -----------------------------------------------

    int level() {
        int l = level;
        return l >= 0 ? l : Math.max(0, Prefs.level(ctx));
    }

    int total() {
        return Prefs.totalSteps(ctx);
    }

    int perPress() {
        return Prefs.perPress(ctx);
    }

    int stockIndex() {
        return am.getStreamVolume(STREAM);
    }

    int stockMax() {
        return am.getStreamMaxVolume(STREAM);
    }

    float gainDb() {
        return gain;
    }

    String effectStatus() {
        return status;
    }

    boolean isActive() {
        return active;
    }

    /** About how much one press changes the loudness, from the last curve read. */
    float dbPerPress(int total, int perPress) {
        float[] c = curve;
        GainEffect e = effect;
        if (c == null) return 0f;
        return new LevelMath(c, total, perPress, 0, e != null ? e.maxCutDb : 60f).dbPerPress();
    }

    // ---- Asking for changes (any thread) --------------------------------------------------

    /**
     * A volume button press (not the app's own + and - buttons): one press, plus quick
     * checks for the phone moving its own step for the same press.
     */
    void keyPressAsync(int dir, long eventTime) {
        // The time the button was pressed, not when the app heard of it: the phone may
        // already have moved its own step in between
        long at = eventTime > 0 ? Math.min(eventTime, SystemClock.uptimeMillis()) : SystemClock.uptimeMillis();
        if (dir > 0) lastUpKeyAt = at;
        else lastDownKeyAt = at;
        pressAsync(dir);
        worker.removeCallbacksAndMessages(KEY_CHECK);
        long now = SystemClock.uptimeMillis();
        for (long d : KEY_CHECKS_MS) {
            worker.postAtTime(new Runnable() {
                @Override
                public void run() {
                    if (!active) return;
                    int idx = stockIndex();
                    if (idx != expectedStep) outsideChange(idx);
                }
            }, KEY_CHECK, now + d);
        }
    }

    /** Presses that arrive while a change is still running are added together. */
    void pressAsync(int presses) {
        if (pendingPresses.getAndAdd(presses) != 0) return;
        worker.post(new Runnable() {
            @Override
            public void run() {
                int n = pendingPresses.getAndSet(0);
                if (n != 0) press(n);
            }
        });
    }

    /** Only the newest level counts: a slider drag never queues up old positions. */
    void setLevelAsync(int lvl) {
        if (pendingLevel.getAndSet(lvl) != NO_LEVEL) return;
        worker.post(new Runnable() {
            @Override
            public void run() {
                int l = pendingLevel.getAndSet(NO_LEVEL);
                if (l == NO_LEVEL) return;
                if (active) {
                    setLevel(l);
                } else {
                    // While off, the slider moves the phone's own step
                    LevelMath m = math();
                    setStockIndex(m.stepFor(LevelMath.clamp(l, 0, m.total)));
                    level = m.levelAtOrBelow(stockIndex());
                    notifyListeners();
                }
            }
        });
    }

    void changeStepsAsync(final int newTotal, final int newPerPress) {
        worker.post(new Runnable() {
            @Override
            public void run() {
                int oldTotal = total();
                // While off, the fine level kept for next time, not the phone's step
                int cur = active ? level() : Math.max(0, Prefs.level(ctx));
                Prefs.setSteps(ctx, newTotal, newPerPress);
                int lvl = LevelMath.rescale(cur, oldTotal, total(), perPress());
                if (active) {
                    setLevel(lvl);
                } else {
                    Prefs.setLevel(ctx, lvl);
                    level = math().levelAtOrBelow(stockIndex());
                    notifyListeners();
                }
            }
        });
    }

    void startAsync() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                start();
            }
        });
    }

    void stopAsync() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                stop();
            }
        });
    }

    /** Something may have moved the phone's volume: read the step itself, not a notice. */
    void checkOutsideChange() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (!active) return;
                int idx = stockIndex();
                if (idx != expectedStep) outsideChange(idx);
            }
        });
    }

    /** A device came or went: the next press looks up the output again at once. */
    void outputMayChangeAsync() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                outputCheckedAt = 0;
            }
        });
    }

    /** Headphones or a speaker came or went: the loudness of each step may be different. */
    void outputChangedAsync() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (!active) return;
                curve = null;
                resyncOutput();
                // The route can switch a moment after the device appears: look once more
                worker.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (active && currentOutput() != outputType) {
                            curve = null;
                            resyncOutput();
                        }
                    }
                }, 1500);
            }
        });
    }

    private void resyncOutput() {
        int idx = stockIndex();
        if (idx != expectedStep) outsideChange(idx);
        else setLevel(level());
    }

    void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : listeners) l.onVolumeChanged();
            }
        });
    }

    // ---- The work (worker thread) ---------------------------------------------------------

    private void start() {
        if (active) return;
        active = true;
        gainRefused = false;
        retries = 0;
        makeEffect();
        int idx = stockIndex();
        expectedStep = idx;
        LevelMath m = math();
        int saved = Prefs.level(ctx);
        // The saved fine level only if the phone is still on its step; if the volume was
        // changed while the app was off, start from the phone's step (never louder)
        int lvl = saved >= 0 && saved <= m.total && m.stepFor(saved) == idx
                ? saved : m.onGrid(m.levelAtOrBelow(idx));
        Diag.i("started, level " + lvl + " of " + m.total + ", phone step " + idx);
        setLevel(lvl);
    }

    private void stop() {
        if (!active) return;
        worker.removeCallbacksAndMessages(SAVE);
        Prefs.setLevel(ctx, level());
        active = false;
        worker.removeCallbacksAndMessages(RETRY);
        rampTo(0f, RAMP_TICKS);
        GainEffect e = effect;
        effect = null;
        if (e != null) e.release();
        // While off, the phone's own step is what plays; the fine level is kept for next time
        level = math().levelAtOrBelow(stockIndex());
        status = "Off";
        Diag.i("stopped");
        notifyListeners();
    }

    private static final Object RETRY = new Object();

    private void makeEffect() {
        GainEffect old = effect;
        if (old != null) old.release();
        // With no effect, or a new one, nothing is cut yet
        gain = 0f;
        math = null;
        effect = GainEffect.create(gainRefused, new GainEffect.LostListener() {
            @Override
            public void onLost(final GainEffect lost) {
                worker.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!active || effect != lost || lost.kind != GainEffect.GAIN) return;
                        // Another app took the gain effect: use another effect at once
                        Diag.w("another app took the system-wide gain effect; switching");
                        gainRefused = true;
                        float want = gain;
                        makeEffect();
                        GainEffect now = effect;
                        if (now != null) {
                            // The new effect starts uncut: cut at once, within its range,
                            // then play the level again with that range
                            applyGain(Math.max(want, -now.maxCutDb));
                            setLevel(level());
                        }
                        notifyListeners();
                    }
                });
            }
        });
        GainEffect e = effect;
        if (e == null) {
            status = "Starting... waiting for the phone's sound system";
            // Just after an install or update the sound system may not know the app yet
            if (retries < 12) {
                long delay = Math.min(30000, 1000L * (retries + 1) * (retries + 1));
                retries++;
                worker.postAtTime(new Runnable() {
                    @Override
                    public void run() {
                        if (!active || effect != null) return;
                        makeEffect();
                        if (effect != null) {
                            setLevel(level());
                            notifyListeners();
                        }
                    }
                }, RETRY, SystemClock.uptimeMillis() + delay);
            } else {
                status = "Couldn't get a sound effect on the phone's output. Restart the phone and try again.";
            }
            return;
        }
        if (e.kind == GainEffect.GAIN) {
            status = "Working: one system-wide gain, always on";
        } else {
            gainRefused = true;
            status = "Working with the " + e.name() + ". Another app is using the phone's gain "
                    + "effect; if steps aren't even, turn that app's sound effects off.";
        }
    }

    private void press(int presses) {
        if (!active) return;
        int idx = stockIndex();
        if (idx != expectedStep) {
            if (isKeyEcho(idx)) {
                // The phone already took its own step for this press: this press moves the
                // fine level once, from wherever the phone's step is now
                Diag.i("phone moved its own step to " + idx + " for this press (app had "
                        + expectedStep + "); counted once");
            } else {
                // The phone's step moved without this app (a new output, another app)
                outsideChange(idx);
            }
        }
        setLevel(math().afterPresses(level(), presses));
    }

    private void setLevel(int want) {
        LevelMath m = math();
        int lvl = LevelMath.clamp(want, 0, m.total);
        int oldStep = stockIndex();
        int step = m.stepFor(lvl);
        float g = m.gainDb(lvl, step);
        level = lvl;
        expectedStep = step;
        reasserted = false;
        if (step == oldStep) {
            rampTo(g, RAMP_TICKS);
        } else {
            crossTo(m, oldStep, step, g);
            int got = stockIndex();
            if (got != step) {
                // The phone didn't take the step (a volume limit, Do Not Disturb, the
                // headphones' own volume): play the level at the step it did take
                Diag.i("phone set step " + got + " instead of " + step);
                keepLevelAt(got);
            }
        }
        saveSoon();
        logState();
        notifyListeners();
    }

    private void saveSoon() {
        worker.removeCallbacksAndMessages(SAVE);
        worker.postAtTime(new Runnable() {
            @Override
            public void run() {
                if (active) Prefs.setLevel(ctx, level);
            }
        }, SAVE, SystemClock.uptimeMillis() + SAVE_DELAY_MS);
    }

    /**
     * True if the phone's step at idx is the phone's own move for the last button press:
     * soon after a press of that button, at most three steps away from this app's, in the press's direction.
     */
    private boolean isKeyEcho(int idx) {
        int d = idx - expectedStep;
        // Up to 6: while a button is held the phone may move its step several times between
        // two checks
        if (expectedStep < 0 || d == 0 || Math.abs(d) > 6) return false;
        long keyAt = d > 0 ? lastUpKeyAt : lastDownKeyAt;
        return keyAt != 0 && SystemClock.uptimeMillis() - keyAt < KEY_ECHO_WINDOW_MS;
    }

    /** Someone else (the stock panel, a headset, Bluetooth) moved the phone's step. */
    private void outsideChange(int idx) {
        int lvl = level();
        if (lvl > 0 && idx > 0 && Math.abs(idx - expectedStep) <= 1
                && SystemClock.uptimeMillis() - lastOwnStepAt < NUDGE_WINDOW_MS) {
            // Just after this app moved the step, the phone moved it one more (Bluetooth
            // headphones reporting their volume back, a volume limit): keep the fine level
            Diag.i("phone moved the step to " + idx + " right after this app set " + expectedStep
                    + "; keeping level " + lvl);
            keepLevelAt(idx);
            saveSoon();
            logState();
            notifyListeners();
            return;
        }
        if (lvl > 0 && isKeyEcho(idx)) {
            // The phone moved its own step for a button press this app already counted:
            // keep the fine level (play it at this step, or put this app's step back)
            Diag.i("phone moved its own step to " + idx + " for the last press (app had "
                    + expectedStep + "); keeping level " + lvl);
            undoPhoneStep(idx);
            saveSoon();
            logState();
            notifyListeners();
            return;
        }
        int d = Math.abs(idx - expectedStep);
        if (!deferring && lvl > 0 && d >= 1 && d <= 6) {
            // The phone may have moved its own step for a press the app hasn't heard of yet
            // (the press reaches the app a moment after the phone): look again shortly
            deferring = true;
            worker.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!active) {
                        deferring = false;
                        return;
                    }
                    int now = stockIndex();
                    if (now != expectedStep) outsideChange(now);
                    deferring = false;
                }
            }, OUTSIDE_RECHECK_MS);
            return;
        }
        Diag.i("outside change to step " + idx);
        LevelMath m = math();
        expectedStep = idx;
        // The nearest level on the press grid that this step can play, so later presses keep
        // moving by the same amount
        level = m.onGrid(m.levelAtOrBelow(idx));
        rampTo(m.gainDb(level, idx), RAMP_TICKS);
        saveSoon();
        logState();
        notifyListeners();
    }

    /**
     * The phone is at step idx, not the one this app chose. Plays the same level there if it
     * can; if the step is too low, puts this app's step back once. The level itself never
     * changes, so the next press still moves exactly one press from it.
     */
    private void keepLevelAt(int idx) {
        LevelMath m = math();
        expectedStep = idx;
        // Play the level at this step if the gain can reach it (a step too high may need
        // more cut than the effect has)
        if (idx >= m.stepFor(level) && idx > 0 && m.targetDb(level) - m.curve[idx] >= -m.maxCut) {
            rampTo(m.gainDb(level, idx), RAMP_TICKS);
        } else if (!reasserted) {
            reasserted = true;
            int want = m.stepFor(level);
            expectedStep = want;
            crossTo(m, idx, want, m.gainDb(level, want));
            int got = stockIndex();
            if (got != want) {
                Diag.i("phone kept step " + got + " instead of " + want + "; keeping level " + level);
                expectedStep = got;
                rampTo(m.gainDb(level, got), RAMP_TICKS);
            }
        } else {
            Diag.i("phone keeps step " + idx + "; keeping level " + level);
            rampTo(m.gainDb(level, idx), RAMP_TICKS);
        }
    }

    /**
     * The phone moved its own step for a press this app already counted: glide back to this
     * app's step for the same level, so the phone's step never drifts away from the level.
     */
    private void undoPhoneStep(int idx) {
        LevelMath m = math();
        int want = m.stepFor(level);
        expectedStep = want;
        crossTo(m, idx, want, m.gainDb(level, want));
        int got = stockIndex();
        if (got != want) {
            Diag.i("phone kept step " + got + " instead of " + want + "; keeping level " + level);
            keepLevelAt(got);
        }
    }

    /** Moves the phone's step and the gain together (see LevelMath.crossing). */
    private void crossTo(LevelMath m, int from, int to, float toGain) {
        GainEffect e = effect;
        if (e == null) {
            setStockIndex(to);
            return;
        }
        if (volumeAtDevice) {
            // The headphones apply the step themselves, after a delay of their own: never let
            // the sound jump up, at the cost of a short dip
            if (to > from) {
                // At the old step the new gain plays one step-gap quieter, never louder
                rampTo(toGain, RAMP_TICKS);
                SystemClock.sleep(DEVICE_SETTLE_MS);
                setStockIndex(to);
            } else {
                setStockIndex(to);
                SystemClock.sleep(DEVICE_SETTLE_MS);
                rampTo(toGain, RAMP_TICKS);
            }
            return;
        }
        LevelMath.Crossing c = LevelMath.crossing(gain, toGain, m.curve[from], m.curve[to],
                CROSS_TICKS, DOWN_WAIT_TICKS, e.slow() ? UP_LEAD_TICKS : 0);
        boolean up = to > from;
        for (int i = 0; i < c.gainDb.length; i++) {
            // Going up the gain drops before the step rises, going down the step drops
            // first: between the two calls the sound can only be a little quieter
            if (i == c.stepAt && !up) setStockIndex(to);
            applyGain(c.gainDb[i]);
            if (i == c.stepAt && up) setStockIndex(to);
            if (i < c.gainDb.length - 1) SystemClock.sleep(TICK_MS);
        }
    }

    /** Moves the gain to db in even steps of the sound's level, then sets it exactly. */
    private void rampTo(float db, int maxTicks) {
        GainEffect e = effect;
        if (e != null) e.checkSoon();
        float from = gain;
        int n = LevelMath.rampTicks(from, db, RAMP_STEP, maxTicks);
        if (n > 1) {
            double a0 = LevelMath.amp(from);
            double a1 = LevelMath.amp(db);
            for (int i = 1; i < n; i++) {
                applyGain(LevelMath.db(a0 + (a1 - a0) * i / n));
                SystemClock.sleep(TICK_MS);
            }
        }
        applyGain(db);
    }

    private void applyGain(float db) {
        GainEffect e = effect;
        if (e == null) return; // nothing is cut without an effect; gain stays 0
        gain = db;
        e.set(db);
    }

    private void setStockIndex(int idx) {
        if (am.getStreamVolume(STREAM) == idx) return;
        lastOwnStepAt = SystemClock.uptimeMillis();
        try {
            am.setStreamVolume(STREAM, idx, 0);
        } catch (SecurityException e) {
            // Do Not Disturb can block changes to some streams
            Diag.w("volume change refused: " + e.getMessage());
        }
    }

    private void logState() {
        Diag.i(String.format(Locale.US,
                "level=%d/%d step=%d cut=%.2fdB phoneStep=%d per=%d max=%d",
                level, total(), expectedStep, gain, stockIndex(), perPress(),
                maxStep > 0 ? maxStep : stockMax()));
    }

    // ---- The phone's own loudness per step ------------------------------------------------

    /** Kept until the curve, the step settings or the effect change. */
    private LevelMath math() {
        float[] c = curve();
        int t = total(), k = perPress();
        GainEffect e = effect;
        float cut = e != null ? e.maxCutDb : 60f;
        LevelMath m = math;
        if (m != null && m.curve == c && m.total == t && m.perPress == k && m.maxCut == cut) return m;
        if (minStep < 0) minStep = am.getStreamMinVolume(STREAM);
        m = new LevelMath(c, t, k, minStep, cut);
        math = m;
        return m;
    }

    /**
     * The phone's loudness for each step, in dB, for the speaker or headphones in use, kept
     * until the output changes. With no usable curve (Bluetooth with absolute volume, where
     * the headphones do the volume) the speaker's curve is used, and failing that an even one.
     */
    private float[] curve() {
        float[] c = curve;
        long now = SystemClock.uptimeMillis();
        if (c != null && now - outputCheckedAt < OUTPUT_CHECK_MS) return c;
        int out = currentOutput();
        outputCheckedAt = now;
        if (c != null && out == outputType) return c;
        int max = stockMax();
        maxStep = max;
        c = readCurve(out, max);
        volumeAtDevice = c == null && out != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        if (c == null) c = readCurve(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, max);
        if (c == null) {
            c = new float[max + 1];
            for (int i = 1; i <= max; i++) c[i] = max == 1 ? 0f : -48f * (max - i) / (max - 1);
        }
        c[0] = c[1] - 60f;
        curve = c;
        outputType = out;
        return c;
    }

    private float[] readCurve(int deviceType, int max) {
        if (max < 1) return null;
        float[] c = new float[max + 1];
        try {
            for (int i = 1; i <= max; i++) {
                c[i] = am.getStreamVolumeDb(STREAM, i, deviceType);
                if (Float.isNaN(c[i]) || Float.isInfinite(c[i])) return null;
                if (i > 1 && c[i] < c[i - 1]) return null;
            }
        } catch (RuntimeException e) {
            return null;
        }
        if (max > 1 && c[max] - c[1] < 12f) return null;
        return c;
    }

    /** Where media plays now (the speaker, headphones, Bluetooth). */
    private int currentOutput() {
        try {
            List<AudioDeviceInfo> route = am.getAudioDevicesForAttributes(MEDIA);
            if (route != null && !route.isEmpty()) return route.get(0).getType();
        } catch (RuntimeException ignored) {
        }
        return AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }

    // ---- Report ---------------------------------------------------------------------------

    /**
     * What the app sees on this phone, for finding out why something doesn't work. Made on
     * its own thread, so a slow system report never holds up a press. No personal data.
     */
    void reportAsync(final ReportCallback cb) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String text = report();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onReport(text);
                    }
                });
            }
        }, "fine-volume-report").start();
    }

    private String report() {
        StringBuilder b = new StringBuilder();
        String version = "?";
        try {
            version = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        b.append("Fine Volume ").append(version).append(", Android ").append(android.os.Build.VERSION.SDK_INT)
                .append(", ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n');
        GainEffect e = effect;
        b.append("on=").append(Prefs.enabled(ctx)).append(" active=").append(active)
                .append(" level=").append(level()).append('/').append(total())
                .append(" perPress=").append(perPress())
                .append(" phoneStep=").append(stockIndex()).append('/').append(stockMax())
                .append(String.format(Locale.US, " gain=%.2fdB", gain))
                .append(" volumeAtDevice=").append(volumeAtDevice)
                .append(" output=").append(outputType).append('\n');
        float[] c = curve;
        if (c != null) {
            b.append("curve dB:");
            for (float v : c) b.append(String.format(Locale.US, " %.1f", v));
            b.append('\n');
        }
        b.append("global: ").append(e == null ? "none" : e.name() + " enabled=" + e.enabled()
                + " control=" + e.hasControl()).append('\n');
        b.append("status: ").append(status).append('\n');
        // Other apps that can also catch the volume buttons
        try {
            android.view.accessibility.AccessibilityManager acc =
                    (android.view.accessibility.AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            StringBuilder others = new StringBuilder();
            for (android.accessibilityservice.AccessibilityServiceInfo i : acc.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (i.getId() == null || i.getId().startsWith(ctx.getPackageName() + "/")) continue;
                boolean keys = (i.getCapabilities()
                        & android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS) != 0;
                others.append(' ').append(i.getId()).append(keys ? "(keys)" : "");
            }
            b.append("other accessibility services:").append(others.length() == 0 ? " none" : others).append('\n');
        } catch (RuntimeException ignored) {
        }
        b.append("-- players --\n");
        for (String line : run("/system/bin/dumpsys", "audio")) {
            if (!line.contains("AudioPlaybackConfiguration piid:") || line.contains("state:released")) continue;
            StringBuilder p = new StringBuilder();
            for (String key : new String[]{"type:", "state:", "usage=", "sessionId:", "isSpatialized=", "deviceIds:"}) {
                int i = line.indexOf(key);
                if (i < 0) continue;
                int j = i + key.length();
                while (j < line.length() && " ,}".indexOf(line.charAt(j)) < 0) j++;
                p.append(line, i, j).append(' ');
            }
            b.append(p.toString().trim()).append('\n');
        }
        b.append("-- outputs --\n");
        boolean inTracks = false;
        for (String line : run("/system/bin/dumpsys", "media.audio_flinger")) {
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0)) && !line.startsWith("Output thread")) {
                inTracks = false;
                continue;
            }
            // No process or user numbers in the report
            String t = line.trim().replaceAll("\\b\\d+/\\s*\\d+\\b", "-");
            if (line.startsWith("Output thread") || t.startsWith("Output devices:")
                    || t.startsWith("AudioStreamOut:") || t.startsWith("Standby:")
                    || t.contains("effects for session") || t.startsWith("- name:")
                    || t.endsWith("Effect Chains")) {
                inTracks = false;
                b.append(t).append('\n');
            } else if (t.contains("Tracks of which") || t.endsWith(" Tracks")) {
                inTracks = true;
                b.append(t).append('\n');
            } else if (inTracks && !t.isEmpty() && !t.startsWith("Type")) {
                b.append("  ").append(t).append('\n');
            } else if (t.matches("\\d+\\s+\\d+\\s+(yes|no)\\s+(yes|no)\\s+\\d+\\s+\\d+")) {
                b.append("  client ").append(t).append('\n');
            }
            if (b.length() > 30000) break;
        }
        b.append("-- log --\n").append(Diag.recent());
        return b.toString();
    }

    /** Runs a system command and returns its lines, giving up after a few seconds. */
    private static List<String> run(String... cmd) {
        List<String> out = new ArrayList<String>();
        java.lang.Process p = null;
        Thread watchdog = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            final java.lang.Process proc = p;
            watchdog = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(6000);
                        proc.destroy();
                    } catch (InterruptedException ignored) {
                    }
                }
            });
            watchdog.setDaemon(true);
            watchdog.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null && out.size() < 20000) out.add(line);
        } catch (Exception e) {
            out.add("couldn't run " + cmd[0] + ": " + e);
        } finally {
            if (watchdog != null) watchdog.interrupt();
            if (p != null) p.destroy();
        }
        return out;
    }
}
