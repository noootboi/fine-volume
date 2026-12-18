package com.finevolume;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Equalizer;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns a fine volume level into the phone's own media step plus a small extra cut.
 *
 * Android can't change how many media steps the phone has without root, so the app keeps
 * the stock steps and adds levels between them: it sets the stock step just above the
 * wanted loudness and lowers the sound by the difference with an audio effect. The effect
 * stays on (at 0 dB on an exact stock step), because switching it on and off can move the
 * music between outputs on some phones, which pops.
 *
 * Changes run on the app's own "fine-volume" thread.
 *
 * Some phones play music on an output that the shared (session 0) effect doesn't reach.
 * With the one-time ADB permission (DUMP), the app reads which apps are playing and puts
 * the cut on each app's own sound session instead, like an equaliser app does.
 */
final class VolumeEngine {
    static final String TAG = "FineVolume";

    /** How far below the phone's quietest step the extra-quiet levels reach, in dB. */
    static final float BELOW_FIRST_STEP_DB = 12f;
    /** Effect priority: above the usual 0, so this app keeps control of its own effect. */
    private static final int PRIORITY = 1000;
    private static final int STREAM = AudioManager.STREAM_MUSIC;

    interface Listener {
        void onVolumeChanged();
    }

    private static VolumeEngine sInstance;

    static synchronized VolumeEngine get(Context c) {
        if (sInstance == null) sInstance = new VolumeEngine(c.getApplicationContext());
        return sInstance;
    }

    private final Context ctx;
    private final AudioManager am;
    private final List<Listener> listeners = new ArrayList<Listener>();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    /** Volume changes run here, so a button press is answered at once even if the audio
     *  system is slow (Android passes the press on to the phone if an answer takes too long). */
    private volatile android.os.Handler worker;

    private volatile int level = -1;
    /** The stock step this app last set, so its own change isn't mistaken for someone else's. */
    private int expectedIndex = -1;
    private volatile float attenuation = 0f;

    private AudioEffect globalEffect;
    private final Map<Integer, AudioEffect> sessionEffects = new HashMap<Integer, AudioEffect>();
    /** Effects on the sound sessions of playing apps, found with the DUMP permission. */
    private final Map<Integer, AudioEffect> foundEffects = new HashMap<Integer, AudioEffect>();
    private AudioManager.AudioPlaybackCallback playbackCallback;
    /** Whether a playing app has its own cut right now; then the shared cut stays off. */
    private boolean playingCovered;
    /** Reading the audio report can take a while, so it has its own thread. */
    private android.os.Handler scanner;
    private volatile String effectStatus = "Not started";
    private volatile boolean active;

    private VolumeEngine(Context c) {
        ctx = c;
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        Prefs.forgetOldScale(c);
    }

    // ---- Levels -------------------------------------------------------------------------

    int stockMax() {
        return am.getStreamMaxVolume(STREAM);
    }

    int stockMin() {
        return am.getStreamMinVolume(STREAM);
    }

    /** How many levels there are from silent to full, as chosen in the app. */
    int total() {
        return Prefs.totalSteps(ctx);
    }

    /** How many levels one press of a volume button moves. */
    int perPress() {
        return Prefs.perPress(ctx);
    }

    /** Read by the panel and screens without waiting for a volume change in progress. */
    int level() {
        int l = level;
        if (l >= 0) return l;
        // Not known yet (starting): the saved level, without waiting for the start
        return Math.max(0, Prefs.level(ctx));
    }

    int stockIndex() {
        return am.getStreamVolume(STREAM);
    }

    float attenuation() {
        return attenuation;
    }

    String effectStatus() {
        return effectStatus;
    }

    boolean isActive() {
        return active;
    }

    /**
     * The quietest stock step that is at least as loud as fine level lvl (level 0 is
     * silent, on the phone's lowest step).
     */
    int indexFor(int lvl) {
        int min = stockMin();
        if (lvl <= 0) return min;
        float[] c = curve();
        float t = targetDb(lvl, c);
        int max = c.length - 1;
        for (int i = Math.max(1, min); i <= max; i++) {
            if (c[i] >= t - 0.01f) return i;
        }
        return max;
    }

    /**
     * Loudness wanted for a fine level, in dB relative to full volume. The levels are spread
     * evenly in loudness from just above silent (below the phone's quietest step) to the
     * phone's full volume, so every press changes the sound by the same amount.
     */
    float targetDb(int lvl, float[] curve) {
        if (lvl <= 0) return curve[0];
        int n = Math.max(1, total());
        float lo = curve[1] - belowFirstStepDb();
        float hi = curve[curve.length - 1];
        if (lvl >= n) return hi;
        return lo + (hi - lo) * lvl / n;
    }

    /** The loudest fine level that stock step idx can play without a cut above 0 dB. */
    int levelAtOrBelow(int idx) {
        if (idx <= 0) return 0;
        float[] c = curve();
        if (idx >= c.length) idx = c.length - 1;
        int n = Math.max(1, total());
        float lo = c[1] - belowFirstStepDb();
        float hi = c[c.length - 1];
        if (hi - lo < 0.1f) return n;
        int l = (int) Math.floor((c[idx] - lo) / (hi - lo) * n + 1e-3);
        return Math.max(1, Math.min(n, l));
    }

    /** Loudness change of one press, in dB, from the last curve read (no waiting). */
    float dbPerPress(int total, int per) {
        float[] c = cachedCurve;
        if (c == null || c.length < 2) return 0f;
        float range = c[c.length - 1] - (c[1] - belowFirstStepDb());
        return range * per / Math.max(1, total);
    }

    /** A level on the grid of presses (a multiple of the press size), at or below lvl. */
    int onGrid(int lvl) {
        int k = Math.max(1, perPress());
        if (lvl <= 0) return 0;
        int g = (lvl / k) * k;
        return g <= 0 ? Math.min(lvl, k) : g;
    }

    /** Extra cut, in dB (0 or less), that brings stock step idx down to fine level lvl. */
    float attenuationFor(int lvl, int idx, float[] curve) {
        if (lvl <= 0 && idx <= 0) return 0f;
        if (idx <= 0) return 0f;
        float a = targetDb(lvl, curve) - curve[idx];
        return a > 0f ? 0f : a;
    }

    /**
     * The phone's own loudness for each stock step, in dB, for the speaker or headphones in
     * use. When the phone reports no usable curve (for example Bluetooth with absolute
     * volume, where the headphones do the volume), the speaker's curve is used, and failing
     * that an even spread.
     */
    private volatile float[] cachedCurve;
    private int cachedOut = -1;
    private long cachedAt;

    synchronized float[] curve() {
        int out = outputType();
        long now = android.os.SystemClock.uptimeMillis();
        if (cachedCurve != null && out == cachedOut && now - cachedAt < 10000) return cachedCurve;
        cachedCurve = readFullCurve(out);
        cachedOut = out;
        cachedAt = now;
        return cachedCurve;
    }

    private synchronized float[] readFullCurve(int out) {
        int max = stockMax();
        float[] c = readCurve(out, max);
        volumeAtDevice = c == null && out != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        if (c == null) c = readCurve(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, max);
        if (c == null) {
            c = new float[max + 1];
            for (int i = 1; i <= max; i++) c[i] = max == 1 ? 0f : -48f * (max - i) / (max - 1);
        }
        c[0] = c[1] - 60f;
        return c;
    }

    private synchronized float[] readCurve(int deviceType, int max) {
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

    private synchronized int outputType() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                List<AudioDeviceInfo> route = am.getAudioDevicesForAttributes(
                        new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build());
                if (route != null && !route.isEmpty()) return route.get(0).getType();
            } catch (RuntimeException ignored) {
            }
        }
        int best = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        int bestRank = 0;
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            int rank;
            switch (t) {
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case 26: // TYPE_BLE_HEADSET
                case 27: // TYPE_BLE_SPEAKER
                    rank = 3;
                    break;
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                    rank = 2;
                    break;
                default:
                    rank = 0;
            }
            if (rank > bestRank) {
                bestRank = rank;
                best = t;
            }
        }
        return best;
    }

    // ---- Changes ------------------------------------------------------------------------

    /** Matches the fine level to the phone's own step, keeping any in-between level. */
    synchronized void syncFromSystem() {
        resync(false);
    }

    /** force: re-match even if the current level looks right (used when the step moved). */
    private synchronized void resync(boolean force) {
        int idx = stockIndex();
        if (!force && level >= 0 && fits(level, idx)) return;
        int saved = Prefs.level(ctx);
        // At a start nothing is covered yet, so allow the full room: the level chosen before
        // stays, and the next change moves the step if it needs to
        level = (active && saved >= 0 && fits(saved, idx, SLACK_DB)) ? saved : onGrid(levelAtOrBelow(idx));
        expectedIndex = idx;
        rampTo(active ? attenuationFor(level, idx, curve()) : 0f, RAMP_TICKS);
        notifyListeners();
    }

    /** Someone else (the stock volume panel, a headset button, a Bluetooth device) changed it. */
    synchronized void onSystemVolumeChanged(int newIndex) {
        if (newIndex == expectedIndex) return;
        if (active && level > 0 && newIndex > 0 && Math.abs(newIndex - expectedIndex) <= 1
                && android.os.SystemClock.uptimeMillis() - lastOwnStepAt < ECHO_WINDOW_MS) {
            // Just after this app moved the step, the phone moved it one more (Bluetooth
            // headphones reporting their volume back, a volume limit). That's the phone
            // adjusting this app's change, not someone choosing a stock step, so keep the
            // fine level instead of jumping to the stock one.
            Diag.i("phone moved the step to " + newIndex + " right after this app set "
                    + expectedIndex + "; keeping level " + level);
            keepLevelAt(newIndex);
            return;
        }
        Diag.i("outside change to step " + newIndex);
        expectedIndex = newIndex;
        // The nearest level on the press grid that this step can play, so later presses
        // keep moving by the same amount
        level = active ? onGrid(levelAtOrBelow(newIndex)) : levelAtOrBelow(newIndex);
        Prefs.setLevel(ctx, level);
        rampTo(active ? attenuationFor(level, newIndex, curve()) : 0f, RAMP_TICKS);
        logState();
        notifyListeners();
    }

    /**
     * The phone is at step idx, not the one this app chose. Plays the same fine level there
     * with a different cut if it can; if the step is too low for it, puts this app's step back
     * once, and failing that plays the loudest level the step allows.
     */
    private synchronized void keepLevelAt(int idx) {
        expectedIndex = idx;
        if (idx >= indexFor(level) && idx > 0) {
            rampTo(attenuationFor(level, idx, curve()), RAMP_TICKS);
        } else if (!reasserted) {
            reasserted = true;
            int want = planIndex(level, idx);
            expectedIndex = want;
            changeStep(want, attenuationFor(level, want, curve()));
            int got = stockIndex();
            if (got != want) {
                // Keep the level (so the next press moves one press from here); the sound is
                // a little quieter than it should be until the step can be set
                Diag.i("phone kept step " + got + " instead of " + want + "; keeping level " + level);
                expectedIndex = got;
                rampTo(attenuationFor(level, got, curve()), RAMP_TICKS);
            }
        } else {
            Diag.i("phone keeps step " + idx + "; keeping level " + level);
            rampTo(attenuationFor(level, idx, curve()), RAMP_TICKS);
        }
        Prefs.setLevel(ctx, level);
        logState();
        notifyListeners();
    }

    /** The state after a change, as it ended up (the tests read this line). */
    private synchronized void logState() {
        Diag.i(String.format(java.util.Locale.US,
                "level=%d/%d step=%d cut=%.2fdB phoneStep=%d per=%d max=%d",
                level, total(), expectedIndex, attenuation, stockIndex(), perPress(), stockMax()));
    }

    /**
     * The one-time permission may have been given while the app was running (from a
     * computer): start finding playing apps then, without waiting for a restart.
     */
    private void startFindingIfAllowed() {
        // Finding each playing app is no longer used: the system-wide effect covers them all
        if (false) {
            Diag.i("permission to find apps is on now; finding playing apps");
            watchPlayback();
            scanSoon(0);
            updateGlobalStatus();
        }
    }

    synchronized void step(int delta) {
        startFindingIfAllowed();
        int cur = level();
        int idx = stockIndex();
        if (idx != expectedIndex) {
            // The phone's step moved without this app (for example a new output device)
            onSystemVolumeChanged(idx);
            cur = level;
        }
        // Each press moves a whole press size; a level between presses (from the slider)
        // moves to the next one on the grid first
        int k = Math.max(1, perPress());
        int base = (cur / k) * k;
        int next = delta > 0 ? base + delta * k : (cur % k == 0 ? cur : base + k) + delta * k;
        setLevel(next);
    }

    synchronized void setLevel(int newLevel) {
        startFindingIfAllowed();
        int total = total();
        if (newLevel < 0) newLevel = 0;
        if (newLevel > total) newLevel = total;
        int oldIdx = stockIndex();
        int idx = active ? planIndex(newLevel, oldIdx) : indexFor(newLevel);
        float atten = active ? attenuationFor(newLevel, idx, curve()) : 0f;
        if (!active) {
            // Without the effect only stock steps are possible
            newLevel = levelAtOrBelow(idx);
        }
        level = newLevel;
        expectedIndex = idx;
        reasserted = false;
        if (idx == oldIdx) {
            rampTo(atten, RAMP_TICKS);
        } else {
            changeStep(idx, atten);
            int got = stockIndex();
            if (got != idx) {
                // The phone didn't take the step (a volume limit, Do Not Disturb, the
                // headphones' own volume): play the level at the step it did take
                Diag.i("phone set step " + got + " instead of " + idx);
                keepLevelAt(got);
            }
        }
        Prefs.setLevel(ctx, level);
        logState();
        notifyListeners();
    }

    /**
     * Moves the phone's own step, then sets the cut for the new level. Never lets the sound
     * jump up on the way: the cut lands before the step rises, and the step drops before
     * the cut eases.
     */
    private synchronized void changeStep(int idx, float atten) {
        boolean up = idx > stockIndex();
        long settle = settleMs();
        if (hasTrackEffects() && !volumeAtDevice) {
            // With an effect on the music app's own sound, Android applies a change of the
            // phone's step in one go instead of easing it in, which clicks. Fade the music
            // down for a moment so the change happens quietly, then fade back in.
            Diag.i("fading through a change of the phone's step");
            rampTo(Math.min(attenuation, atten) - DUCK_DB, DUCK_TICKS);
            pauseForPhone(DUCK_HOLD_MS + CUT_SETTLE_MS);
            setStockIndex(idx);
            pauseForPhone(settle);
            rampTo(atten, DUCK_TICKS);
        } else if (!volumeAtDevice) {
            // The cut is on the whole output, after the phone's own volume, and the phone
            // eases its own step changes. So move both at once: the gain glides over a few
            // milliseconds and the phone's step changes halfway through, and the two
            // changes cancel out instead of one landing before the other.
            Diag.i("moving the phone's step with the gain");
            rampAcross(idx, atten);
        } else if (up) {
            rampTo(atten, RAMP_TICKS);
            pauseForPhone(cutSettleMs());
            setStockIndex(idx);
        } else {
            setStockIndex(idx);
            pauseForPhone(settle);
            rampTo(atten, RAMP_TICKS);
        }
    }

    /** Whether an effect sits on a playing app's own sound (not just the shared output). */
    private synchronized boolean hasTrackEffects() {
        return !foundEffects.isEmpty() || !sessionEffects.isEmpty();
    }

    /**
     * How much louder than the level, in dB, the phone's own step may be while the cut makes
     * up the difference. While the cut is on every playing app's own sound, the step stays
     * put for several presses in a row, so those presses are exact changes of the cut and
     * the step (and its brief fade) moves only now and then. Otherwise the step stays as
     * close as it can, so an app the cut misses is never much louder.
     */
    private synchronized float slackDb() {
        if (!playingCovered && sessionEffects.isEmpty()) return 0f;
        // The equaliser fallback can only cut about 15 dB, too little for the extra room
        if (globalEffect != null && !(globalEffect instanceof DynamicsProcessing)) return 0f;
        for (AudioEffect e : foundEffects.values()) if (!(e instanceof DynamicsProcessing)) return 0f;
        for (AudioEffect e : sessionEffects.values()) if (!(e instanceof DynamicsProcessing)) return 0f;
        return SLACK_DB;
    }

    /** Moves the phone's step if it no longer suits the level (after a cut came or went). */
    private synchronized void replan() {
        if (!active || level < 0) return;
        int idx = stockIndex();
        if (idx != expectedIndex) {
            onSystemVolumeChanged(idx);
        } else if (!fits(level, idx)) {
            setLevel(level);
        }
    }

    /** Whether the phone's step idx can play fine level lvl with a cut of 0 dB or less. */
    boolean fits(int lvl, int idx) {
        return fits(lvl, idx, slackDb());
    }

    private boolean fits(int lvl, int idx, float room) {
        int lo = indexFor(lvl);
        if (lvl <= 0) return idx == lo;
        if (idx < lo || idx > stockMax()) return false;
        if (idx == lo) return true;
        float[] c = curve();
        return c[idx] - targetDb(lvl, c) <= room + 0.01f;
    }

    /** The phone's step for lvl: the current one if it fits, else one that leaves room. */
    private int planIndex(int lvl, int cur) {
        if (fits(lvl, cur)) return cur;
        int lo = indexFor(lvl);
        if (cur < lo) {
            // Going up: as high as the room allows, so the next presses up need no step change
            int best = lo;
            for (int i = lo + 1; i <= stockMax(); i++) if (fits(lvl, i)) best = i;
            return best;
        }
        return lo;
    }

    /** New number of levels and press size, keeping about the same loudness. */
    synchronized void changeSteps(int newTotal, int newPerPress) {
        int oldTotal = total();
        int cur = level();
        Prefs.setSteps(ctx, newTotal, newPerPress);
        int scaled = Math.round(cur * (float) total() / oldTotal);
        int k = Math.max(1, perPress());
        setLevel(Math.min(total(), Math.round(scaled / (float) k) * k));
    }

    private synchronized void setStockIndex(int idx) {
        if (am.getStreamVolume(STREAM) == idx) return;
        lastOwnStepAt = android.os.SystemClock.uptimeMillis();
        try {
            am.setStreamVolume(STREAM, idx, 0);
        } catch (SecurityException e) {
            // Do Not Disturb can block changes to some streams
            Diag.w("volume change refused: " + e.getMessage());
        }
    }

    // ---- The effect ---------------------------------------------------------------------

    /** Starts the effect for the chosen mode. Called by the background service. */
    synchronized void start() {
        active = true;
        if (worker != null) worker.removeCallbacksAndMessages(RETRY_TOKEN);
        releaseEffects();
        if (Prefs.mode(ctx) == Prefs.MODE_GLOBAL) {
            // One effect on the phone's whole sound output, always on; only its gain changes
            unwatchPlayback();
            dpRefused = false;
            eqNoControlLogged = false;
            globalEffect = createGlobalGain();
            updateGlobalStatus();
            // Just after an install or update the sound system may not know the app yet
            // and refuses the effect, so try again a few times
            if (globalEffect == null) {
                effectStatus = "Starting... waiting for the phone's sound system";
                retryGlobalEffect(1);
            }
        } else {
            unwatchPlayback();
            effectStatus = sessionEffects.isEmpty()
                    ? "Waiting for a music app to ask for it"
                    : "Working for " + sessionEffects.size() + " app sound session(s)";
        }
        level = -1;
        syncFromSystem();
        setLevel(level);
    }

    /** Stops the effect and goes back to the nearest stock step at or above the level. */
    synchronized void stop() {
        if (level >= 0) {
            int idx = indexFor(level);
            if (stockIndex() > idx) {
                expectedIndex = idx;
                if (hasTrackEffects() && !volumeAtDevice) {
                    rampTo(attenuation - DUCK_DB, DUCK_TICKS);
                    pauseForPhone(DUCK_HOLD_MS + CUT_SETTLE_MS);
                }
                setStockIndex(idx);
                pauseForPhone(STEP_SETTLE_MS);
            }
            // The fine level is kept for the next start; while off, the stock step shows
            Prefs.setLevel(ctx, level);
            level = levelAtOrBelow(idx);
        }
        active = false;
        if (worker != null) worker.removeCallbacksAndMessages(RETRY_TOKEN);
        if (scanner != null) scanner.removeCallbacksAndMessages(SCAN_TOKEN);
        unwatchPlayback();
        rampTo(0f, RAMP_TICKS);
        releaseEffects();
        effectStatus = "Off";
        notifyListeners();
    }

    /** A music app opened a sound session and asked for effects on it. */
    synchronized void addSession(int session) {
        if (session <= 0 || sessionEffects.containsKey(session)) return;
        if (false) {
            // A music app announced its sound before playing: put the cut on now, so it's
            // there from the first note; the next scan confirms it
            if (!foundEffects.containsKey(session)) {
                AudioEffect e = createGain(session);
                if (e != null) {
                    setGain(e, attenuation);
                    foundEffects.put(session, e);
                    Diag.i("found announced session " + session);
                }
            }
            scanSoon(0);
            return;
        }
        if (!active || Prefs.mode(ctx) != Prefs.MODE_PER_APP) return;
        AudioEffect e = createGain(session);
        if (e == null) return;
        sessionEffects.put(session, e);
        setGain(e, attenuation);
        effectStatus = "Working for " + sessionEffects.size() + " app sound session(s)";
        Diag.i("attached to session " + session);
        notifyListeners();
    }

    synchronized void removeSession(int session) {
        AudioEffect e = sessionEffects.remove(session);
        if (e != null) e.release();
        if (active && Prefs.mode(ctx) == Prefs.MODE_PER_APP) {
            replan();
            effectStatus = sessionEffects.isEmpty()
                    ? "Waiting for a music app to ask for it"
                    : "Working for " + sessionEffects.size() + " app sound session(s)";
            notifyListeners();
        }
    }

    private void updateGlobalStatus() {
        if (!foundEffects.isEmpty()) {
            effectStatus = "Working on each playing app's sound (" + foundEffects.size()
                    + " now)";
        } else if (globalEffect == null) {
            effectStatus = "Couldn't attach to the phone's sound output. Try \"Only apps that ask\".";
        } else if (otherAppHasGain) {
            effectStatus = "Working for all apps with the " + effectName(globalEffect)
                    + ". Another app is using the phone's gain effect; if steps aren't even, "
                    + "turn that app's sound effects off.";
        } else {
            effectStatus = "Working for all apps (one system-wide gain, always on)";
        }
    }

    private void retryGlobalEffect(final int attempt) {
        if (worker == null) return;
        if (attempt > 12) {
            updateGlobalStatus();
            notifyListeners();
            return;
        }
        worker.postAtTime(new Runnable() {
            @Override
            public void run() {
                synchronized (VolumeEngine.this) {
                    if (!active || Prefs.mode(ctx) != Prefs.MODE_GLOBAL || globalEffect != null) return;
                    globalEffect = createGlobalGain();
                    if (globalEffect == null) {
                        retryGlobalEffect(attempt + 1);
                        return;
                    }
                    Diag.i("attached to the sound output on try " + (attempt + 1));
                    updateGlobalStatus();
                    setGain(globalEffect, attenuation);
                }
                notifyListeners();
            }
        }, RETRY_TOKEN, android.os.SystemClock.uptimeMillis() + Math.min(30000, 1000L * attempt * attempt));
    }

    private static final Object RETRY_TOKEN = new Object();
    private static final Object SCAN_TOKEN = new Object();

    // ---- Each playing app's own sound (needs the one-time DUMP permission) ----------------

    /** True once "adb shell pm grant com.finevolume android.permission.DUMP" has been run. */
    boolean canFindApps() {
        return ctx.checkSelfPermission("android.permission.DUMP")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private synchronized android.os.Handler scanner() {
        if (scanner == null) {
            android.os.HandlerThread t = new android.os.HandlerThread("fine-volume-scan");
            t.start();
            scanner = new android.os.Handler(t.getLooper());
        }
        return scanner;
    }

    private void watchPlayback() {
        if (playbackCallback != null) return;
        playbackCallback = new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(List<android.media.AudioPlaybackConfiguration> configs) {
                scanSoon(0);
            }
        };
        am.registerAudioPlaybackCallback(playbackCallback, scanner());
    }

    private void unwatchPlayback() {
        if (playbackCallback == null) return;
        am.unregisterAudioPlaybackCallback(playbackCallback);
        playbackCallback = null;
    }

    /**
     * Reads which apps are playing now, and again a moment later and after a few seconds,
     * because the phone's report can lag a player that has just started.
     */
    private void scanSoon(long delayMs) {
        android.os.Handler h = scanner();
        h.removeCallbacksAndMessages(SCAN_TOKEN);
        long now = android.os.SystemClock.uptimeMillis();
        long[] at = {delayMs, delayMs + 700, delayMs + 2500};
        for (long d : at) {
            h.postAtTime(new Runnable() {
                @Override
                public void run() {
                    scanSessions();
                }
            }, SCAN_TOKEN, now + d);
        }
    }

    /** Puts the cut on every app that is playing media, and lets go of apps that stopped. */
    private void scanSessions() {
        final Set<Integer> playing = new HashSet<Integer>();
        final Set<Integer> known = new HashSet<Integer>();
        final Set<Integer> media = new HashSet<Integer>();
        if (!readSessions(playing, known, media)) return;
        // The changes (easing a cut in, moving the phone's step) run on the volume thread
        // with the presses, so a press never waits behind a scan
        later(new Runnable() {
            @Override
            public void run() {
                applyScan(playing, known, media);
            }
        });
    }

    private void applyScan(Set<Integer> playing, Set<Integer> known, Set<Integer> media) {
        synchronized (this) {
            if (!active || Prefs.mode(ctx) != Prefs.MODE_GLOBAL) return;
            boolean changed = false;
            Iterator<Map.Entry<Integer, AudioEffect>> it = foundEffects.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, AudioEffect> en = it.next();
                if (!known.contains(en.getKey())) {
                    en.getValue().release();
                    it.remove();
                    changed = true;
                }
            }
            // Playing apps first, then paused ones, so the cut is already on an app's sound
            // the moment it starts or resumes
            List<Integer> order = new ArrayList<Integer>(playing);
            for (Integer id : media) if (!playing.contains(id)) order.add(id);
            for (Integer id : order) {
                if (foundEffects.containsKey(id)) continue;
                AudioEffect e = createGain(id);
                if (e == null) {
                    Diag.w("couldn't attach to session " + id);
                    continue;
                }
                boolean isPlaying = playing.contains(id);
                boolean allAfter = true;
                for (Integer p : playing) if (!p.equals(id) && !foundEffects.containsKey(p)) allAfter = false;
                // When this makes every playing app covered, the shared cut eases out as
                // this one eases in
                rampIn(e, attenuation, isPlaying && allAfter && !playingCovered);
                foundEffects.put(id, e);
                changed = true;
                if (isPlaying) {
                    if (allAfter) playingCovered = true;
                    Diag.i("found playing session " + id);
                } else {
                    Diag.i("found paused session " + id);
                }
            }
            // The shared cut is off only while every playing app has its own (or nothing plays
            // and the apps that might are covered), so no playing sound goes uncut
            boolean covered = !foundEffects.isEmpty();
            for (Integer id : playing) if (!foundEffects.containsKey(id)) covered = false;
            if (covered != playingCovered) {
                playingCovered = covered;
                changed = true;
            }
            if (!changed) return;
            applyAttenuation(attenuation);
            // Without a cut on the playing app, the phone's step goes back to the closest one
            replan();
            updateGlobalStatus();
        }
        notifyListeners();
    }

    /**
     * Reads the media sessions of apps from the audio service's report. Returns false if
     * the report was refused, cut short or not understood, so nothing is let go by mistake.
     */
    private static boolean readSessions(Set<Integer> playing, Set<Integer> known, Set<Integer> media) {
        final java.lang.Process p;
        try {
            p = new ProcessBuilder("/system/bin/dumpsys", "audio").redirectErrorStream(true).start();
        } catch (Exception e) {
            Diag.w("couldn't read the audio report: " + e);
            return false;
        }
        // Never wait more than a few seconds for the report
        final java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(5000);
                    timedOut.set(true);
                    p.destroy();
                } catch (InterruptedException ignored) {
                }
            }
        });
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            boolean inPlayers = false;
            boolean sawPlayers = false;
            boolean ended = false;
            while ((line = r.readLine()) != null) {
                if (line.contains("Permission Denial") || line.contains("DUMP TIMEOUT")
                        || line.contains("Can't find service")) {
                    Diag.w("audio report not usable: " + line.trim());
                    return false;
                }
                if (!sawPlayers) {
                    if (line.trim().equals("players:")) {
                        sawPlayers = true;
                        inPlayers = true;
                    }
                    continue;
                }
                if (!inPlayers) continue;
                if (line.trim().isEmpty()) {
                    inPlayers = false;
                    ended = true;
                    continue;
                }
                if (!line.contains("AudioPlaybackConfiguration piid:")) continue;
                int session = numberAfter(line, "sessionId:");
                if (session <= 0) continue;
                if (!(line.contains("usage=USAGE_MEDIA") || line.contains("usage=USAGE_GAME")
                        || line.contains("usage=USAGE_UNKNOWN"))) continue;
                if (line.contains("state:released")) continue;
                known.add(session);
                if (line.contains("state:started")) playing.add(session);
                // Paused players get the cut ahead of time only for media (a game's sound
                // would lose its low-delay path)
                if (!line.contains("usage=USAGE_GAME")) media.add(session);
            }
            if (timedOut.get() || !sawPlayers || !ended) {
                Diag.w("audio report incomplete (players list found: " + sawPlayers + ")");
                return false;
            }
            return true;
        } catch (Exception e) {
            Diag.w("couldn't read the audio report: " + e);
            return false;
        } finally {
            watchdog.interrupt();
            p.destroy();
        }
    }

    private static int numberAfter(String line, String key) {
        int i = line.indexOf(key);
        if (i < 0) return -1;
        i += key.length();
        int j = i;
        while (j < line.length() && Character.isDigit(line.charAt(j))) j++;
        if (j == i) return -1;
        try {
            return Integer.parseInt(line.substring(i, j));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
    private long lastPressRetry;

    /** How long the phone takes to apply a new step of its own, with some room. */
    private static final long STEP_SETTLE_MS = 60;
    /** Before raising the phone's step: time for the cut to reach the sound (two buffers). */
    private static final long CUT_SETTLE_MS = 40;
    /** The same when the headphones do the volume themselves (Bluetooth absolute volume). */
    private static final long DEVICE_SETTLE_MS = 250;
    /** Gain changes move the sound's level by at most this fraction per tick, 10 ms apart. */
    private static final double RAMP_AMP_STEP = 0.06;
    private static final long RAMP_TICK_MS = 10;
    private static final int RAMP_TICKS = 8;
    /** The equaliser's bands, all set alike, cut music by about this fraction less. */
    private static final float EQ_COMP = 1.15f;
    /** Ticks of the glide that carries a change of the phone's step (10 ms each). */
    private static final int CROSS_TICKS = 10;
    /** Ticks the phone takes to apply a lower step, while the gain waits for it. */
    private static final int DOWN_LAND_TICKS = 2;
    /** Going up with the loudness or equaliser effect: ticks the gain leads the step by. */
    private static final int UP_LEAD_TICKS = 2;
    /** The fade around a change of the phone's own step. */
    private static final float DUCK_DB = 18f;
    private static final int DUCK_TICKS = 10;
    private static final long DUCK_HOLD_MS = 20;
    /** How much louder than the level the phone's own step may be, cut back by the effect. */
    private static final float SLACK_DB = 10f;
    /** A step change this soon after this app's own is the phone adjusting it. */
    private static final long ECHO_WINDOW_MS = 1200;
    private long lastOwnStepAt;
    private boolean reasserted;

    /** True when the current output does its own volume (no usable loudness curve). */
    private volatile boolean volumeAtDevice;

    private long settleMs() {
        return volumeAtDevice ? DEVICE_SETTLE_MS : STEP_SETTLE_MS;
    }

    private long cutSettleMs() {
        return volumeAtDevice ? DEVICE_SETTLE_MS : CUT_SETTLE_MS;
    }

    private boolean onWorker() {
        return android.os.Looper.myLooper() != android.os.Looper.getMainLooper();
    }

    private void pauseForPhone(long ms) {
        if (onWorker()) android.os.SystemClock.sleep(ms);
    }

    private static double amp(float db) {
        return Math.pow(10.0, db / 20.0);
    }

    private static float dbOf(double a) {
        return a <= 1e-4 ? -80f : (float) (20.0 * Math.log10(a));
    }

    /** Number of ticks to move the level from one gain to another smoothly. */
    private static int ticks(float fromDb, float toDb, int maxTicks) {
        return (int) Math.min(maxTicks, Math.ceil(Math.abs(amp(toDb) - amp(fromDb)) / RAMP_AMP_STEP));
    }

    /** Glides the gain to db and changes the phone's step halfway through the glide. */
    private synchronized void rampAcross(int idx, float db) {
        int oldIdx = stockIndex();
        if (!onWorker() || oldIdx == idx) {
            setStockIndex(idx);
            applyAttenuation(db);
            return;
        }
        // Everything in the loudness of the sound itself, relative to the old step at full
        // gain: the sound glides in a straight line from where it is to where it's going.
        // Before the step changes the gain alone carries it; the step changes at the moment
        // the sound reaches what the new step needs (going up: the old step's full
        // loudness; going down: the new step's full loudness), and from then on the gain
        // carries it against the new step. So the step change itself moves nothing.
        float[] c = curve();
        double r = amp(c[Math.min(idx, c.length - 1)] - c[Math.min(oldIdx, c.length - 1)]);
        double from = amp(attenuation);
        double to = amp(db) * r;
        boolean up = idx > oldIdx;
        int n = CROSS_TICKS;
        boolean stepped = false;
        int sinceStep = 0;
        for (int i = 1; i <= n; i++) {
            double o = from + (to - from) * i / n;
            if (!stepped && (i == n || (up ? o >= 1.0 - 1e-6 : o <= r + 1e-6))) {
                if (up && !(globalEffect instanceof DynamicsProcessing)) {
                    // The other effects take a moment longer to apply a new gain: lower it
                    // first, so the higher step can only land after it, never before
                    setAllGains(dbOf(Math.min(1.0, o / r)));
                    android.os.SystemClock.sleep(RAMP_TICK_MS * UP_LEAD_TICKS);
                }
                setStockIndex(idx);
                stepped = true;
            }
            double g;
            if (!stepped) {
                g = o;
            } else if (up || sinceStep >= DOWN_LAND_TICKS) {
                g = o / r;
            } else {
                // Going down, the phone takes a moment to apply its lower step; keep the gain
                // where it was until then, so the sound can only dip, never jump up
                g = o;
            }
            if (stepped) sinceStep++;
            if (i < n) {
                setAllGains(dbOf(Math.min(1.0, g)));
                android.os.SystemClock.sleep(RAMP_TICK_MS);
            }
        }
        // Going down with the step changed near the end: let the phone apply it first
        if (!up && sinceStep <= DOWN_LAND_TICKS) {
            android.os.SystemClock.sleep(RAMP_TICK_MS * (DOWN_LAND_TICKS - sinceStep + 1));
        }
        applyAttenuation(db);
    }

    /**
     * Moves the cut to db in even steps of the sound's level (so no single step is a big
     * jump at full loudness), up to maxTicks steps 10 ms apart, then sets it exactly.
     */
    private synchronized void rampTo(float db, int maxTicks) {
        float from = attenuation;
        int n = ticks(from, db, maxTicks);
        if (onWorker() && n > 1) {
            double a0 = amp(from);
            double a1 = amp(db);
            for (int i = 1; i < n; i++) {
                setAllGains(dbOf(a0 + (a1 - a0) * i / n));
                android.os.SystemClock.sleep(RAMP_TICK_MS);
            }
        }
        applyAttenuation(db);
    }

    /**
     * Eases a newly attached effect in. While the shared effect is still cutting, its cut is
     * eased out at the same time, so the sound isn't cut twice and then let go in one go.
     */
    private void rampIn(AudioEffect e, float db, boolean fromShared) {
        boolean cross = fromShared && globalEffect != null;
        int n = ticks(0f, db, RAMP_TICKS);
        double a = amp(db);
        for (int i = 1; i < n; i++) {
            double t = (double) i / n;
            setGain(e, dbOf(1.0 + (a - 1.0) * t));
            if (cross) setGain(globalEffect, dbOf(a + (1.0 - a) * t));
            android.os.SystemClock.sleep(RAMP_TICK_MS);
        }
        setGain(e, db);
        if (cross) setGain(globalEffect, 0f);
    }

    /** Sets every effect's gain without the checks applyAttenuation does (used mid-ramp). */
    private synchronized void setAllGains(float db) {
        if (globalEffect != null) setGain(globalEffect, playingCovered ? 0f : db);
        for (AudioEffect e : foundEffects.values()) setGain(e, db);
        for (AudioEffect e : sessionEffects.values()) setGain(e, db);
    }

    private synchronized void applyAttenuation(float db) {
        attenuation = db;
        long now = android.os.SystemClock.uptimeMillis();
        if (globalEffect == null && active && db < -0.05f && Prefs.mode(ctx) == Prefs.MODE_GLOBAL
                && now - lastPressRetry > 2000) {
            // Starting failed earlier; a press is a good moment to try again (at most every 2 s)
            lastPressRetry = now;
            globalEffect = createGlobalGain();
            if (globalEffect != null) updateGlobalStatus();
        }
        if (globalEffect != null) {
            if (!globalEffect.hasControl()) {
                if (globalEffect instanceof DynamicsProcessing) {
                    // Another app took the gain effect over: use the equaliser from here
                    Diag.w("lost control of the system-wide gain effect; using the equaliser");
                    dpRefused = true;
                    globalEffect.release();
                    globalEffect = createGlobalGain();
                    updateGlobalStatus();
                    notifyListeners();
                } else if (!eqNoControlLogged) {
                    eqNoControlLogged = true;
                    Diag.w("another app also controls the equaliser; the cut may not apply");
                }
            }
            // When playing apps have their own cut, the shared one stays off so the sound
            // isn't lowered twice
            if (globalEffect != null) setGain(globalEffect, playingCovered ? 0f : db);
        }
        for (Map.Entry<Integer, AudioEffect> en : foundEffects.entrySet()) {
            AudioEffect e = en.getValue();
            if (!e.hasControl()) {
                Diag.w("another app took the effect on session " + en.getKey() + "; taking it back");
                e.release();
                e = createGain(en.getKey());
                if (e == null) continue;
                en.setValue(e);
            }
            setGain(e, db);
        }
        Iterator<AudioEffect> it = sessionEffects.values().iterator();
        while (it.hasNext()) setGain(it.next(), db);
    }

    /**
     * The system-wide effect. A gain effect (DynamicsProcessing) when this app can control
     * it; when another app already uses that effect on the whole output (an equaliser app,
     * say), the two would fight over it, so the phone's equaliser is used instead.
     */
    private AudioEffect createGlobalGain() {
        AudioEffect e = makeGlobalGain();
        if (e != null) {
            final AudioEffect watched = e;
            e.setControlStatusListener(new AudioEffect.OnControlStatusChangeListener() {
                @Override
                public void onControlStatusChange(AudioEffect effect, boolean controlGranted) {
                    if (controlGranted || !(watched instanceof DynamicsProcessing)) return;
                    // Another app took the effect: switch to one this app controls and put
                    // the cut back straight away, not at the next press
                    later(new Runnable() {
                        @Override
                        public void run() {
                            synchronized (VolumeEngine.this) {
                                if (!active || globalEffect != watched) return;
                                Diag.w("another app took the system-wide effect; switching");
                                if (watched instanceof DynamicsProcessing) dpRefused = true;
                                watched.release();
                                globalEffect = createGlobalGain();
                                updateGlobalStatus();
                                applyAttenuation(attenuation);
                            }
                            notifyListeners();
                        }
                    });
                }
            });
        }
        return e;
    }

    /** Set once the gain effect has been refused, so it isn't asked for at every press. */
    private volatile boolean dpRefused;
    private boolean eqNoControlLogged;

    private AudioEffect makeGlobalGain() {
        if (!dpRefused) try {
            DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0, false, 0, false, 0, false).build();
            DynamicsProcessing dp = new DynamicsProcessing(PRIORITY, 0, cfg);
            if (dp.hasControl()) {
                dp.setInputGainAllChannelsTo(0f);
                dp.setEnabled(true);
                otherAppHasGain = false;
                maxCut = 60f;
                Diag.i("system-wide gain effect ready");
                return dp;
            }
            Diag.w("another app controls the system-wide gain effect; using the equaliser");
            dp.release();
            dpRefused = true;
        } catch (Throwable t) {
            Diag.w("gain effect unavailable on the whole output (" + t.getMessage() + "); using the equaliser");
            dpRefused = true;
        }
        otherAppHasGain = true;
        try {
            android.media.audiofx.LoudnessEnhancer le = new android.media.audiofx.LoudnessEnhancer(0);
            le.setTargetGain(-600);
            float got = le.getTargetGain();
            if (le.hasControl() && got <= -599f) {
                le.setTargetGain(0);
                le.setEnabled(true);
                maxCut = 40f;
                Diag.i("system-wide plain gain (loudness effect) ready");
                return le;
            }
            Diag.w("loudness effect can't lower the sound (" + got + "); using the equaliser");
            le.release();
        } catch (Throwable t) {
            Diag.w("loudness effect unavailable on the whole output: " + t.getMessage());
        }
        try {
            Equalizer eq = new Equalizer(PRIORITY, 0);
            if (!eq.hasControl()) Diag.w("another app also controls the equaliser");
            eq.setEnabled(true);
            maxCut = Math.max(3f, -eq.getBandLevelRange()[0] / 100f / EQ_COMP);
            Diag.i("system-wide equaliser ready, range " + eq.getBandLevelRange()[0] / 100 + " dB");
            return eq;
        } catch (Throwable t) {
            Diag.w("equaliser unavailable on the whole output: " + t);
        }
        return null;
    }

    /** True when another app holds the gain effect on the whole output. */
    private volatile boolean otherAppHasGain;

    /** How far the current effect can lower the sound, in dB (a positive number). */
    float maxCutDb() {
        return maxCut;
    }

    private volatile float maxCut = 60f;

    /** How far below the phone's quietest step the quietest level goes, in dB. */
    float belowFirstStepDb() {
        return Math.min(BELOW_FIRST_STEP_DB, maxCutDb() - 1f);
    }

    private static AudioEffect createGain(int session) {
        try {
            DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0, false, 0, false, 0, false).build();
            DynamicsProcessing dp = new DynamicsProcessing(PRIORITY, session, cfg);
            dp.setInputGainAllChannelsTo(0f);
            dp.setEnabled(false);
            return dp;
        } catch (Throwable t) {
            Diag.w("DynamicsProcessing unavailable on session " + session + ": " + t);
        }
        try {
            Equalizer eq = new Equalizer(PRIORITY, session);
            eq.setEnabled(false);
            return eq;
        } catch (Throwable t) {
            Diag.w("Equalizer unavailable on session " + session + ": " + t);
        }
        return null;
    }

    private static String effectName(AudioEffect e) {
        if (e instanceof android.media.audiofx.LoudnessEnhancer) return "plain gain (loudness) effect";
        return e instanceof DynamicsProcessing ? "gain effect" : "equaliser effect";
    }

    private static void setGain(AudioEffect e, float db) {
        try {
            if (!e.hasControl()) return;
            float g = db < -0.05f ? db : 0f;
            if (e instanceof DynamicsProcessing) {
                ((DynamicsProcessing) e).setInputGainAllChannelsTo(g);
            } else if (e instanceof android.media.audiofx.LoudnessEnhancer) {
                ((android.media.audiofx.LoudnessEnhancer) e).setTargetGain(Math.round(g * 100f));
            } else if (e instanceof Equalizer) {
                // Every band to the same level, in one call, so no half-changed shape is heard
                Equalizer q = (Equalizer) e;
                short[] range = q.getBandLevelRange();
                // Equal bands cut less between their centres than at them; on music this
                // averages to about 85% of the band setting, so ask for a little more
                int mb = Math.round(g * EQ_COMP * 100f);
                short lvl = (short) Math.max(range[0], Math.min(0, mb));
                Equalizer.Settings st = new Equalizer.Settings();
                st.curPreset = -1;
                st.numBands = q.getNumberOfBands();
                st.bandLevels = new short[st.numBands];
                for (int b = 0; b < st.numBands; b++) st.bandLevels[b] = lvl;
                try {
                    q.setProperties(st);
                } catch (RuntimeException ex) {
                    for (short b = 0; b < st.numBands; b++) q.setBandLevel(b, lvl);
                }
            }
            // The effect stays on, at 0 dB on the phone's own steps. Switching it on and off
            // makes some phones move the music to another output, which pops and lets a
            // full step through for a moment.
            if (!e.getEnabled()) e.setEnabled(true);
        } catch (RuntimeException ex) {
            Diag.w("effect change failed: " + ex);
        }
    }

    private synchronized void releaseEffects() {
        if (globalEffect != null) {
            try {
                globalEffect.setEnabled(false);
            } catch (RuntimeException ignored) {
            }
            globalEffect.release();
            globalEffect = null;
        }
        for (AudioEffect e : sessionEffects.values()) e.release();
        sessionEffects.clear();
        for (AudioEffect e : foundEffects.values()) e.release();
        foundEffects.clear();
        playingCovered = false;
    }

    // ---- Report ---------------------------------------------------------------------------

    /**
     * What the app sees on this phone, for finding out why something doesn't work: its
     * settings, the phone's volume steps, which effects it holds, which apps are playing,
     * where their sound goes, and the app's own recent log. No personal data: no app names
     * from the report are needed, and it stays on the phone until the user copies it.
     */
    String report() {
        StringBuilder b = new StringBuilder();
        String version = "?";
        try {
            version = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        b.append("Fine Volume ").append(version).append(", Android ").append(android.os.Build.VERSION.SDK_INT)
                .append(", ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n');
        synchronized (this) {
            b.append("on=").append(Prefs.enabled(ctx)).append(" active=").append(active)
                    .append(" mode=").append(Prefs.mode(ctx) == Prefs.MODE_GLOBAL ? "all apps" : "per app")
                    .append(" otherAppHasGain=").append(otherAppHasGain)
                    .append(String.format(java.util.Locale.US, " maxCut=%.1fdB", maxCutDb()))
                    .append(" canFindApps=").append(canFindApps()).append('\n');
            b.append("level=").append(level).append('/').append(total()).append(" perPress=").append(perPress())
                    .append(" expectedStep=").append(expectedIndex).append(" phoneStep=").append(stockIndex())
                    .append('/').append(stockMax()).append(" min=").append(stockMin())
                    .append(String.format(java.util.Locale.US, " cut=%.2fdB", attenuation))
                    .append(" roomDb=").append(slackDb()).append(" covered=").append(playingCovered)
                    .append(" volumeAtDevice=").append(volumeAtDevice).append(" output=").append(outputType()).append('\n');
            float[] c = curve();
            b.append("curve dB:");
            for (int i = 0; i < c.length; i++) b.append(String.format(java.util.Locale.US, " %.1f", c[i]));
            b.append('\n');
            b.append("global: ").append(describe(globalEffect)).append('\n');
            for (Map.Entry<Integer, AudioEffect> en : foundEffects.entrySet()) {
                b.append("session ").append(en.getKey()).append(": ").append(describe(en.getValue())).append('\n');
            }
            for (Map.Entry<Integer, AudioEffect> en : sessionEffects.entrySet()) {
                b.append("app session ").append(en.getKey()).append(": ").append(describe(en.getValue())).append('\n');
            }
            b.append("status: ").append(effectStatus).append('\n');
        }
        b.append("-- players --\n");
        for (String line : run("/system/bin/dumpsys", "audio")) {
            if (!line.contains("AudioPlaybackConfiguration piid:")) continue;
            if (line.contains("state:released")) continue;
            // Only the parts that matter: type, state, usage, session, spatialised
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
            String t = line.trim();
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0)) && !line.startsWith("Output thread")) {
                inTracks = false;
                continue;
            }
            // No process or user numbers in the report
            t = t.replaceAll("\\b\\d+/\\s*\\d+\\b", "-");
            if (line.startsWith("Output thread") || t.startsWith("Output devices:")
                    || t.startsWith("AudioStreamOut:") || t.startsWith("Standby:")
                    || t.contains("effects for session") || t.startsWith("- name:")
                    || t.endsWith("Effect Chains")) {
                inTracks = false;
                b.append(t).append('\n');
            } else if (t.contains("Tracks of which") || t.endsWith(" Tracks")) {
                inTracks = true;
                b.append(t).append('\n');
            } else if (inTracks && !t.isEmpty() && !t.startsWith("Type") ) {
                b.append("  ").append(t).append('\n');
            } else if (t.matches("\\d+\\s+\\d+\\s+(yes|no)\\s+(yes|no)\\s+\\d+\\s+\\d+")) {
                // An effect's client: pid, priority, has control
                b.append("  client ").append(t).append('\n');
            }
            if (b.length() > 30000) break;
        }
        b.append("-- log --\n");
        b.append(Diag.recent());
        return b.toString();
    }

    private static String describe(AudioEffect e) {
        if (e == null) return "none";
        try {
            return effectName(e) + " enabled=" + e.getEnabled() + " control=" + e.hasControl();
        } catch (RuntimeException ex) {
            return effectName(e) + " (" + ex.getMessage() + ")";
        }
    }

    private static List<String> run(String... cmd) {
        List<String> out = new ArrayList<String>();
        java.lang.Process p = null;
        Thread watchdog = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            final java.lang.Process proc = p;
            // Never wait long for a report that hangs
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
            long end = android.os.SystemClock.uptimeMillis() + 5000;
            while ((line = r.readLine()) != null && out.size() < 20000) {
                out.add(line);
                if (android.os.SystemClock.uptimeMillis() > end) break;
            }
        } catch (Exception e) {
            out.add("couldn't run " + cmd[0] + ": " + e);
        } finally {
            if (watchdog != null) watchdog.interrupt();
            if (p != null) p.destroy();
        }
        return out;
    }

    interface ReportCallback {
        void onReport(String text);
    }

    void reportAsync(final ReportCallback cb) {
        // Its own thread, so reading the phone's reports never holds up a press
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

    // ---- Listeners ----------------------------------------------------------------------

    void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onVolumeChanged();
            }
        });
    }

    private final java.util.concurrent.atomic.AtomicInteger pendingSteps = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Runs a change on the app's own volume thread. Changes never run on the main thread,
     * which must stay free to answer button presses at once.
     */
    private final Object workerLock = new Object();

    void later(Runnable r) {
        synchronized (workerLock) {
            if (worker == null) {
                android.os.HandlerThread t = new android.os.HandlerThread("fine-volume");
                t.start();
                worker = new android.os.Handler(t.getLooper());
            }
        }
        worker.post(r);
    }

    /** Steps the level; presses that arrive while a change is going are added together. */
    void stepAsync(int delta) {
        if (pendingSteps.getAndAdd(delta) != 0) return; // a change is already queued
        later(new Runnable() {
            @Override
            public void run() {
                int d = pendingSteps.getAndSet(0);
                if (d != 0) step(d);
            }
        });
    }

    void setLevelAsync(final int newLevel) {
        later(new Runnable() {
            @Override
            public void run() {
                setLevel(newLevel);
            }
        });
    }

    void changeStepsAsync(final int newTotal, final int newPerPress) {
        later(new Runnable() {
            @Override
            public void run() {
                changeSteps(newTotal, newPerPress);
            }
        });
    }

    void addSessionAsync(final int session) {
        later(new Runnable() {
            @Override
            public void run() {
                addSession(session);
            }
        });
    }

    void removeSessionAsync(final int session) {
        later(new Runnable() {
            @Override
            public void run() {
                removeSession(session);
            }
        });
    }

    void startAsync() {
        later(new Runnable() {
            @Override
            public void run() {
                start();
            }
        });
    }

    void stopAsync() {
        later(new Runnable() {
            @Override
            public void run() {
                stop();
            }
        });
    }

    void syncLater() {
        later(new Runnable() {
            @Override
            public void run() {
                syncFromSystem();
            }
        });
    }

    /**
     * Something may have changed the phone's volume. Reads the phone's step now rather than
     * trusting a notice, which can arrive late and describe an older change.
     */
    void checkOutsideChange() {
        later(new Runnable() {
            @Override
            public void run() {
                synchronized (VolumeEngine.this) {
                    int idx = stockIndex();
                    if (idx != expectedIndex) onSystemVolumeChanged(idx);
                }
            }
        });
    }
}
