package com.finevolume;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Equalizer;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Turns a fine volume level into the phone's own media step plus a small extra cut.
 *
 * Android can't change how many media steps the phone has without root, so the app keeps
 * the stock steps and adds levels between them: it sets the stock step just above the
 * wanted loudness and lowers the sound by the difference with an audio effect. At an exact
 * stock step the effect is switched off, so nothing extra runs.
 *
 * Everything here runs on the main thread.
 */
final class VolumeEngine {
    static final String TAG = "FineVolume";

    /** How far below the phone's quietest step the extra-quiet levels reach, in dB. */
    static final float BELOW_FIRST_STEP_DB = 18f;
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
    private android.os.Handler worker;

    private volatile int level = -1;
    /** The stock step this app last set, so its own change isn't mistaken for someone else's. */
    private int expectedIndex = -1;
    private volatile float attenuation = 0f;

    private AudioEffect globalEffect;
    private final Map<Integer, AudioEffect> sessionEffects = new HashMap<Integer, AudioEffect>();
    private volatile String effectStatus = "Not started";
    private volatile boolean active;

    private VolumeEngine(Context c) {
        ctx = c;
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    // ---- Levels -------------------------------------------------------------------------

    int stockMax() {
        return am.getStreamMaxVolume(STREAM);
    }

    int stockMin() {
        return am.getStreamMinVolume(STREAM);
    }

    int split() {
        return Prefs.split(ctx);
    }

    int total() {
        return stockMax() * split();
    }

    /** Read by the panel and screens without waiting for a volume change in progress. */
    int level() {
        int l = level;
        if (l >= 0) return l;
        synchronized (this) {
            if (level < 0) syncFromSystem();
            return level;
        }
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

    /** The stock step a fine level plays at: the nearest one at or above it. */
    int indexFor(int lvl) {
        int s = split();
        int idx = (lvl + s - 1) / s;
        int min = stockMin();
        if (idx < min) idx = min;
        return idx;
    }

    /** Loudness wanted for a fine level, in dB relative to full volume. */
    float targetDb(int lvl, float[] curve) {
        int s = split();
        int lo = lvl / s;
        int rem = lvl % s;
        if (rem == 0) return lo == 0 ? curve[1] - 60f : curve[lo];
        float a = lo == 0 ? curve[1] - BELOW_FIRST_STEP_DB : curve[lo];
        float b = curve[lo + 1];
        return a + (b - a) * rem / s;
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
    synchronized float[] curve() {
        int max = stockMax();
        float[] c = readCurve(outputType(), max);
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
        if (!force && level >= 0 && indexFor(level) == idx) return;
        int saved = Prefs.level(ctx);
        level = (active && saved >= 0 && indexFor(saved) == idx) ? saved : idx * split();
        expectedIndex = idx;
        applyAttenuation(active ? attenuationFor(level, idx, curve()) : 0f);
        notifyListeners();
    }

    /** Someone else (the stock volume panel, a headset button, a Bluetooth device) changed it. */
    synchronized void onSystemVolumeChanged(int newIndex) {
        if (newIndex == expectedIndex) return;
        Log.i(TAG, "outside change to step " + newIndex);
        expectedIndex = newIndex;
        level = newIndex * split();
        Prefs.setLevel(ctx, level);
        applyAttenuation(0f);
        notifyListeners();
    }

    synchronized void step(int delta) {
        int cur = level();
        if (indexFor(cur) != stockIndex()) {
            // The phone's step moved without this app (for example a new output device)
            // (level is never set to -1 here, so the panel can keep reading it meanwhile)
            resync(true);
            cur = level;
        }
        setLevel(cur + delta);
    }

    synchronized void setLevel(int newLevel) {
        int total = total();
        if (newLevel < 0) newLevel = 0;
        if (newLevel > total) newLevel = total;
        int oldIdx = stockIndex();
        int idx = indexFor(newLevel);
        float atten = active ? attenuationFor(newLevel, idx, curve()) : 0f;
        if (!active) {
            // Without the effect only stock steps are possible
            newLevel = idx * split();
        }
        level = newLevel;
        expectedIndex = idx;
        // Quieten first, then get louder, so no step ever blips up on the way
        if (idx > oldIdx) {
            applyAttenuation(atten);
            setStockIndex(idx);
        } else {
            setStockIndex(idx);
            applyAttenuation(atten);
        }
        Prefs.setLevel(ctx, level);
        Log.i(TAG, String.format(java.util.Locale.US,
                "level=%d/%d step=%d cut=%.2fdB phoneStep=%d split=%d max=%d",
                level, total, idx, atten, stockIndex(), split(), stockMax()));
        notifyListeners();
    }

    /** Re-reads the split after it changes, keeping about the same loudness. */
    synchronized void changeSplit(int newSplit) {
        int oldSplit = split();
        int cur = level();
        Prefs.setSplit(ctx, newSplit);
        int scaled = Math.round(cur * (float) newSplit / oldSplit);
        setLevel(scaled);
    }

    private synchronized void setStockIndex(int idx) {
        if (am.getStreamVolume(STREAM) == idx) return;
        try {
            am.setStreamVolume(STREAM, idx, 0);
        } catch (SecurityException e) {
            // Do Not Disturb can block changes to some streams
            Log.w(TAG, "volume change refused: " + e.getMessage());
        }
    }

    // ---- The effect ---------------------------------------------------------------------

    /** Starts the effect for the chosen mode. Called by the background service. */
    synchronized void start() {
        active = true;
        if (worker != null) worker.removeCallbacksAndMessages(RETRY_TOKEN);
        releaseEffects();
        if (Prefs.mode(ctx) == Prefs.MODE_GLOBAL) {
            globalEffect = createGain(0);
            updateGlobalStatus();
            // Just after an install or update the sound system may not know the app yet
            // and refuses the effect, so try again a few times
            if (globalEffect == null) {
                effectStatus = "Starting... waiting for the phone's sound system";
                retryGlobalEffect(1);
            }
        } else {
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
            level = idx * split();
            Prefs.setLevel(ctx, level);
        }
        active = false;
        if (worker != null) worker.removeCallbacksAndMessages(RETRY_TOKEN);
        applyAttenuation(0f);
        releaseEffects();
        effectStatus = "Off";
        notifyListeners();
    }

    /** A music app opened a sound session and asked for effects on it. */
    synchronized void addSession(int session) {
        if (session <= 0 || sessionEffects.containsKey(session)) return;
        if (!active || Prefs.mode(ctx) != Prefs.MODE_PER_APP) return;
        AudioEffect e = createGain(session);
        if (e == null) return;
        sessionEffects.put(session, e);
        setGain(e, attenuation);
        effectStatus = "Working for " + sessionEffects.size() + " app sound session(s)";
        Log.i(TAG, "attached to session " + session);
        notifyListeners();
    }

    synchronized void removeSession(int session) {
        AudioEffect e = sessionEffects.remove(session);
        if (e != null) e.release();
        if (active && Prefs.mode(ctx) == Prefs.MODE_PER_APP) {
            effectStatus = sessionEffects.isEmpty()
                    ? "Waiting for a music app to ask for it"
                    : "Working for " + sessionEffects.size() + " app sound session(s)";
            notifyListeners();
        }
    }

    private void updateGlobalStatus() {
        effectStatus = globalEffect == null
                ? "Couldn't attach to the phone's sound output. Try \"Only apps that ask\"."
                : "Working for all apps (" + effectName(globalEffect) + ")";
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
                    globalEffect = createGain(0);
                    if (globalEffect == null) {
                        retryGlobalEffect(attempt + 1);
                        return;
                    }
                    Log.i(TAG, "attached to the sound output on try " + (attempt + 1));
                    updateGlobalStatus();
                    setGain(globalEffect, attenuation);
                }
                notifyListeners();
            }
        }, RETRY_TOKEN, android.os.SystemClock.uptimeMillis() + Math.min(30000, 1000L * attempt * attempt));
    }

    private static final Object RETRY_TOKEN = new Object();
    private long lastPressRetry;

    private synchronized void applyAttenuation(float db) {
        attenuation = db;
        long now = android.os.SystemClock.uptimeMillis();
        if (globalEffect == null && active && db < -0.05f && Prefs.mode(ctx) == Prefs.MODE_GLOBAL
                && now - lastPressRetry > 2000) {
            // Starting failed earlier; a press is a good moment to try again (at most every 2 s)
            lastPressRetry = now;
            globalEffect = createGain(0);
            if (globalEffect != null) updateGlobalStatus();
        }
        if (globalEffect != null) {
            if (!globalEffect.hasControl()) {
                // Another app took the effect over; take it back with a new one
                globalEffect.release();
                globalEffect = createGain(0);
            }
            if (globalEffect != null) setGain(globalEffect, db);
        }
        Iterator<AudioEffect> it = sessionEffects.values().iterator();
        while (it.hasNext()) setGain(it.next(), db);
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
            Log.w(TAG, "DynamicsProcessing unavailable on session " + session + ": " + t);
        }
        try {
            Equalizer eq = new Equalizer(PRIORITY, session);
            eq.setEnabled(false);
            return eq;
        } catch (Throwable t) {
            Log.w(TAG, "Equalizer unavailable on session " + session + ": " + t);
        }
        return null;
    }

    private static String effectName(AudioEffect e) {
        return e instanceof DynamicsProcessing ? "gain effect" : "equaliser effect";
    }

    private static void setGain(AudioEffect e, float db) {
        try {
            boolean on = db < -0.05f;
            if (e instanceof DynamicsProcessing) {
                ((DynamicsProcessing) e).setInputGainAllChannelsTo(on ? db : 0f);
            } else if (e instanceof Equalizer) {
                Equalizer q = (Equalizer) e;
                short[] range = q.getBandLevelRange();
                int mb = Math.round(db * 100f);
                short lvl = (short) Math.max(range[0], Math.min(0, mb));
                short bands = q.getNumberOfBands();
                for (short b = 0; b < bands; b++) q.setBandLevel(b, on ? lvl : 0);
            }
            // At an exact stock step nothing extra runs
            e.setEnabled(on);
        } catch (RuntimeException ex) {
            Log.w(TAG, "effect change failed: " + ex);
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
    void later(Runnable r) {
        synchronized (this) {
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

    void changeSplitAsync(final int newSplit) {
        later(new Runnable() {
            @Override
            public void run() {
                changeSplit(newSplit);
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
