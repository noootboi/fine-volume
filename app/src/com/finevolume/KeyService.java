package com.finevolume;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Catches the volume up and down buttons and moves media volume one fine step per press,
 * with a small panel at the side of the screen. It reads no screen content: it only asks
 * Android for key presses, and lets every key other than the two volume buttons through.
 *
 * During a call, while the phone rings, or while Fine Volume is off, the buttons work as usual.
 */
public class KeyService extends AccessibilityService implements VolumeEngine.Listener {
    private static final long HIDE_AFTER_MS = 2500;

    private VolumeEngine engine;
    private AudioManager am;
    private WindowManager wm;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private LinearLayout panel;
    private VSlider slider;
    private TextView label;
    private boolean panelShown;
    private boolean consumedUp;
    private boolean consumedDown;

    private final Runnable hide = new Runnable() {
        @Override
        public void run() {
            hidePanel();
        }
    };

    @Override
    protected void onServiceConnected() {
        engine = VolumeEngine.get(this);
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        engine.addListener(this);
        if (Prefs.enabled(this) && !VolumeService.isRunning()) VolumeService.start(this);
        audioMode = am.getMode();
        if (Build.VERSION.SDK_INT >= 31 && modeListener != null) {
            am.removeOnModeChangedListener((AudioManager.OnModeChangedListener) modeListener);
            modeListener = null;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            AudioManager.OnModeChangedListener l = new AudioManager.OnModeChangedListener() {
                @Override
                public void onModeChanged(int mode) {
                    audioMode = mode;
                }
            };
            am.addOnModeChangedListener(getMainExecutor(), l);
            modeListener = l;
        }
        Diag.i("volume buttons connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (engine != null) engine.removeListener(this);
        stopRepeat(true);
        stopRepeat(false);
        if (Build.VERSION.SDK_INT >= 31 && modeListener != null) {
            am.removeOnModeChangedListener((AudioManager.OnModeChangedListener) modeListener);
            modeListener = null;
        }
        hidePanel();
        return super.onUnbind(intent);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false;
        }
        final boolean up = code == KeyEvent.KEYCODE_VOLUME_UP;
        long now = event.getEventTime();
        long lastPress = up ? lastUpPressAt : lastDownPressAt;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        // Only the volume buttons are logged, never other keys
        Diag.i(" key " + (up ? "volume up" : "volume down") + (down ? " pressed" : " released")
                + " repeat=" + event.getRepeatCount()
                + " sincePress=" + (lastPress == 0 ? -1 : now - lastPress)
                + "ms late=" + (android.os.SystemClock.uptimeMillis() - now) + "ms");
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (up) lastUpReleaseAt = now;
            else lastDownReleaseAt = now;
            // Only swallow the release of a press this service took
            boolean took = up ? consumedUp : consumedDown;
            if (up) consumedUp = false;
            else consumedDown = false;
            stopRepeat(up);
            return took;
        }
        if (!down) return false;
        if (event.getRepeatCount() > 0) {
            // Android's own repeats of a held button: this app repeats on its own timer
            // instead (below), so these are swallowed and never add a step
            return up ? consumedUp : consumedDown;
        }
        long lastRelease = up ? lastUpReleaseAt : lastDownReleaseAt;
        if ((lastPress != 0 && now - lastPress < BOUNCE_MS)
                || (lastRelease != 0 && now - lastRelease < RELEASE_BOUNCE_MS)) {
            // A second press this soon after the last one, or straight after letting go, is
            // the button bouncing, not a person: one step only (holding on still repeats)
            Diag.i("ignored a bounce of the volume button");
            if (up) consumedUp = true;
            else consumedDown = true;
            startRepeat(up);
            return true;
        }
        if (up) lastUpPressAt = now;
        else lastDownPressAt = now;
        if (!shouldHandle()) {
            Diag.i("key passed to the phone: enabled=" + Prefs.enabled(this)
                    + " active=" + engine.isActive() + " mode=" + audioMode);
            return false;
        }

        // Answer straight away; the volume change and the panel follow a moment later
        engine.keyPressAsync(up ? 1 : -1, now);
        if (up) consumedUp = true;
        else consumedDown = true;
        startRepeat(up);
        showPanelSoon();
        return true;
    }

    /**
     * While a button stays held past HOLD_BEFORE_REPEAT_MS, step every REPEAT_EVERY_MS until
     * it's released (and never for more than a few seconds, in case a release is lost).
     */
    private void startRepeat(final boolean up) {
        stopRepeat(up);
        final long started = android.os.SystemClock.uptimeMillis();
        Runnable r = new Runnable() {
            @Override
            public void run() {
                boolean held = up ? consumedUp : consumedDown;
                if (!held || android.os.SystemClock.uptimeMillis() - started > MAX_HOLD_MS) return;
                if (!shouldHandle() || !screenOn()) return;
                Diag.i("held: repeat step " + (up ? "up" : "down"));
                engine.keyPressAsync(up ? 1 : -1, 0);
                showPanelSoon();
                handler.postDelayed(this, REPEAT_EVERY_MS);
            }
        };
        if (up) upRepeat = r;
        else downRepeat = r;
        handler.postDelayed(r, HOLD_BEFORE_REPEAT_MS);
    }

    private void stopRepeat(boolean up) {
        Runnable r = up ? upRepeat : downRepeat;
        if (r != null) handler.removeCallbacks(r);
        if (up) upRepeat = null;
        else downRepeat = null;
    }

    private Runnable upRepeat;
    private Runnable downRepeat;

    private void showPanelSoon() {
        if (Prefs.panel(this)) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    showPanel();
                }
            });
        }
    }

    /** A press must be held this long before it repeats. */
    private static final long HOLD_BEFORE_REPEAT_MS = 600;
    /** While held, one step this often. */
    private static final long REPEAT_EVERY_MS = 150;
    /** Never repeat for longer than this, in case a release is lost. */
    private static final long MAX_HOLD_MS = 5000;
    /** A second press of the same button within this time of the last press is a bounce. */
    private static final long BOUNCE_MS = 50;
    private long lastUpPressAt;
    private long lastDownPressAt;
    private long lastUpReleaseAt;
    private long lastDownReleaseAt;
    /** A press this soon after letting go of the same button is a bounce. */
    private static final long RELEASE_BOUNCE_MS = 30;
    /** The phone's audio mode (normal, call, ringing), kept up to date without asking each press. */
    private volatile int audioMode = AudioManager.MODE_NORMAL;
    private Object modeListener;

    private boolean screenOn() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isInteractive();
    }

    private boolean shouldHandle() {
        if (!Prefs.enabled(this)) return false;
        if (!engine.isActive()) {
            // The background service stopped; start it and let this press work as usual
            VolumeService.start(this);
            return false;
        }
        // Calls and a ringing phone keep the stock buttons (to change call volume or silence it)
        int mode = Build.VERSION.SDK_INT >= 31 && modeListener != null ? audioMode : am.getMode();
        return mode == AudioManager.MODE_NORMAL;
    }

    // ---- Panel ----------------------------------------------------------------------------

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int accent() {
        if (Build.VERSION.SDK_INT >= 31) return getColor(android.R.color.system_accent1_200);
        return 0xFF9FA8DA;
    }

    private void buildPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(10), dp(12), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF0202124);
        bg.setCornerRadius(dp(28));
        panel.setBackground(bg);
        panel.setElevation(dp(6));

        label = new TextView(this);
        label.setTextColor(0xFFFFFFFF);
        label.setTextSize(15);
        label.setGravity(Gravity.CENTER);
        panel.addView(label, new LinearLayout.LayoutParams(dp(48), dp(28)));

        slider = new VSlider(this, accent());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(40), dp(220));
        sp.topMargin = dp(6);
        sp.bottomMargin = dp(6);
        panel.addView(slider, sp);
        slider.setOnChange(new VSlider.OnChange() {
            @Override
            public void onChange(int value, boolean done) {
                engine.setLevelAsync(value);
                scheduleHide();
            }
        });

        TextView more = new TextView(this);
        more.setText("\u22EF");
        more.setTextColor(0xFFFFFFFF);
        more.setTextSize(20);
        more.setGravity(Gravity.CENTER);
        more.setContentDescription("Other volumes");
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hidePanel();
                // The stock panel, for ring, alarm and call volume
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME,
                        AudioManager.FLAG_SHOW_UI);
            }
        });
        panel.addView(more, new LinearLayout.LayoutParams(dp(48), dp(36)));

        panel.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    hidePanel();
                    return true;
                }
                scheduleHide();
                return false;
            }
        });
    }

    private void showPanel() {
        if (wm == null) return;
        if (panel == null) buildPanel();
        updatePanel();
        if (!panelShown) {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = dp(12);
            lp.setTitle("Fine Volume panel");
            try {
                wm.addView(panel, lp);
                panelShown = true;
            } catch (RuntimeException e) {
                Diag.w("panel couldn't show: " + e);
            }
        }
        scheduleHide();
    }

    private void scheduleHide() {
        handler.removeCallbacks(hide);
        handler.postDelayed(hide, HIDE_AFTER_MS);
    }

    private void hidePanel() {
        handler.removeCallbacks(hide);
        if (panelShown && panel != null) {
            try {
                wm.removeView(panel);
            } catch (RuntimeException ignored) {
            }
        }
        panelShown = false;
    }

    private void updatePanel() {
        if (panel == null) return;
        int lvl = engine.level();
        label.setText(String.valueOf(lvl));
        slider.set(lvl, engine.total(), engine.perPress());
    }

    @Override
    public void onVolumeChanged() {
        if (panelShown) updatePanel();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not used: the service only needs the volume buttons
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        if (engine != null) engine.removeListener(this);
        hidePanel();
        super.onDestroy();
    }
}
