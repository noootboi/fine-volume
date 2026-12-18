package com.finevolume;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

/** The settings screen: turn it on, choose the number of steps, and set up the buttons. */
public class MainActivity extends Activity implements VolumeEngine.Listener {
    private VolumeEngine engine;
    private final TestTone tone = new TestTone();

    private Switch onSwitch;
    private TextView stepsText;
    private SeekBar stepsBar;
    private SeekBar perPressBar;
    private TextView volumeText;
    private SeekBar volumeBar;
    private Button toneButton;
    private TextView buttonsStatus;
    private Button buttonsSetup;
    private TextView restrictedHelp;
    private Button appInfo;
    private Switch panelSwitch;
    private RadioButton modeGlobal;
    private RadioButton modePerApp;
    private TextView effectText;
    private TextView computerStep;
    private TextView findAppsHelp;
    private Button shizukuButton;
    private TextView shizukuText;
    private ShizukuGrant shizuku;
    private Button notifyButton;
    private boolean updating;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        engine = VolumeEngine.get(this);
        setContentView(buildLayout());
        if (Prefs.enabled(this)) VolumeService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine.addListener(this);
        if (Prefs.enabled(this) && !VolumeService.isRunning()) VolumeService.start(this);
        refresh();
        showWhatsNew();
    }

    /** What changed in this version, shown once on the first open after an update. */
    static final String[] WHATS_NEW = {
        "Fine Volume now uses one gain on your phone's whole sound. It stays on all the time and only its amount changes, so the fades and dips are gone.",
        "When your phone's own volume step has to move, the gain moves with it at the same moment, so the change is smooth.",
        "One press is one step: a bouncing button or a slightly long press no longer moves two steps. Hold a button for more than half a second to keep moving.",
        "Choose how many steps there are and how many each press moves, under Number of steps.",
        "If another equaliser or volume app uses your phone's gain effect, Fine Volume works alongside it with another of the phone's effects and says so on this screen.",
        "Copy report now includes Fine Volume's recent log.",
    };

    private android.app.AlertDialog whatsNew;

    private void showWhatsNew() {
        long code;
        String name;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            name = pi.versionName;
        } catch (Exception e) {
            return;
        }
        final android.content.SharedPreferences p = Prefs.of(this);
        final long seen = code;
        if (p.getLong("seen_version", -1) == code) return;
        if (whatsNew != null && whatsNew.isShowing()) return;
        StringBuilder b = new StringBuilder();
        for (String line : WHATS_NEW) b.append("\u2022 ").append(line).append("\n\n");
        whatsNew = new android.app.AlertDialog.Builder(this)
                .setTitle("What's new in Fine Volume " + (name != null ? name : ""))
                .setMessage(b.toString().trim())
                .setPositiveButton("OK", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        // Seen once OK is tapped, so it shows again if it was closed some other way
                        p.edit().putLong("seen_version", seen).apply();
                    }
                })
                .show();
        Diag.i("showed what's new for version " + name);
    }

    @Override
    protected void onPause() {
        engine.removeListener(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (shizuku != null) shizuku.cancel();
        if (whatsNew != null && whatsNew.isShowing()) whatsNew.dismiss();
        super.onDestroy();
    }

    private void grantWithShizuku() {
        if (shizuku != null) shizuku.cancel();
        shizukuButton.setEnabled(false);
        shizukuText.setVisibility(View.VISIBLE);
        shizukuText.setText("Asking Shizuku...");
        shizuku = new ShizukuGrant(getPackageName(), new ShizukuGrant.Callback() {
            @Override
            public void onResult(boolean granted, String message) {
                shizuku = null;
                if (isDestroyed()) return;
                shizukuButton.setEnabled(true);
                boolean ok = granted && engine.canFindApps();
                if (granted && !ok) message = "Shizuku ran the command, but the permission "
                        + "still isn't on. Try again, or use the computer step.";
                shizukuText.setText(message);
                if (ok && VolumeService.isRunning()) engine.startAsync();
                refresh();
            }
        });
        shizuku.start();
    }

    @Override
    protected void onStop() {
        tone.stop();
        if (toneButton != null) toneButton.setText("Play test tone");
        super.onStop();
    }

    @Override
    public void onVolumeChanged() {
        refresh();
    }

    // ---- Layout ---------------------------------------------------------------------------

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(LinearLayout parent, String s, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(bold ? 20 : 6);
        parent.addView(t, lp);
        return t;
    }

    private Button button(LinearLayout parent, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        parent.addView(b, lp);
        return b;
    }

    private View buildLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(16), dp(20), dp(32));
        scroll.addView(col);

        text(col, "Fine Volume", 26, true);
        text(col, "More media volume steps, without root. Your phone's own steps stay, and "
                + "Fine Volume adds quieter steps between them.", 15, false);

        onSwitch = new Switch(this);
        onSwitch.setText("Fine volume on");
        onSwitch.setTextSize(17);
        LinearLayout.LayoutParams swp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        swp.topMargin = dp(16);
        col.addView(onSwitch, swp);
        onSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean on) {
                if (updating) return;
                Prefs.setEnabled(MainActivity.this, on);
                if (on) VolumeService.start(MainActivity.this);
                else VolumeService.stop(MainActivity.this);
                b.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                }, 300);
            }
        });

        // Steps
        text(col, "Number of steps", 18, true);
        stepsText = text(col, "", 15, false);
        text(col, "Steps from silent to full volume", 14, false);
        stepsBar = new SeekBar(this);
        // 10 to 300, in fives
        stepsBar.setMax((Prefs.MAX_TOTAL - Prefs.MIN_TOTAL) / 5);
        col.addView(stepsBar);
        stepsBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && !updating) showSteps(Prefs.gridTotal(Prefs.MIN_TOTAL + 5 * p, engine.perPress()), engine.perPress());
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                // Applied once, on release, so dragging doesn't move the volume step by step
                engine.changeStepsAsync(Prefs.MIN_TOTAL + 5 * s.getProgress(), engine.perPress());
                refreshSoon();
            }
        });
        text(col, "Steps each button press moves", 14, false);
        perPressBar = new SeekBar(this);
        perPressBar.setMax(Prefs.MAX_PER_PRESS - Prefs.MIN_PER_PRESS);
        col.addView(perPressBar);
        perPressBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && !updating) {
                    int k = Prefs.MIN_PER_PRESS + p;
                    showSteps(Prefs.gridTotal(engine.total(), k), k);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                engine.changeStepsAsync(engine.total(), Prefs.MIN_PER_PRESS + s.getProgress());
                refreshSoon();
            }
        });

        // Volume now
        text(col, "Media volume", 18, true);
        volumeText = text(col, "", 15, false);
        volumeBar = new SeekBar(this);
        col.addView(volumeBar);
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && !updating) engine.setLevelAsync(p);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(row);
        button(row, "\u2212", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.stepAsync(-1);
            }
        });
        button(row, "+", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.stepAsync(1);
            }
        });
        toneButton = button(row, "Play test tone", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (tone.isPlaying()) {
                    engine.removeSessionAsync(tone.sessionId());
                    tone.stop();
                    toneButton.setText("Play test tone");
                } else {
                    tone.start();
                    // In "only apps that ask" mode the tone asks too, so it can be heard working
                    engine.addSessionAsync(tone.sessionId());
                    toneButton.setText("Stop test tone");
                }
            }
        });

        // Volume buttons
        text(col, "Volume buttons", 18, true);
        buttonsStatus = text(col, "", 15, false);
        buttonsSetup = button(col, "Turn on in Accessibility settings", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        restrictedHelp = text(col, "If Android says the setting is restricted, open App info, "
                + "tap the \u22EE menu at the top right, choose \"Allow restricted settings\", "
                + "and then turn on \"Fine Volume buttons\" in Accessibility.", 14, false);
        appInfo = button(col, "Open App info", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null));
                startActivity(i);
            }
        });
        panelSwitch = new Switch(this);
        panelSwitch.setText("Show the volume panel when a button is pressed");
        col.addView(panelSwitch, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        panelSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean on) {
                if (!updating) Prefs.setPanel(MainActivity.this, on);
            }
        });

        // Which apps
        text(col, "Which apps it works for", 18, true);
        RadioGroup group = new RadioGroup(this);
        modeGlobal = new RadioButton(this);
        modeGlobal.setId(View.generateViewId());
        modeGlobal.setText("All apps (try this first)");
        modePerApp = new RadioButton(this);
        modePerApp.setId(View.generateViewId());
        modePerApp.setText("Only music apps that ask for sound effects (use if \"All apps\" makes no difference)");
        group.addView(modeGlobal);
        group.addView(modePerApp);
        col.addView(group);
        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup g, int id) {
                if (updating) return;
                int mode = id == modePerApp.getId() ? Prefs.MODE_PER_APP : Prefs.MODE_GLOBAL;
                if (mode == Prefs.mode(MainActivity.this)) return;
                Prefs.setMode(MainActivity.this, mode);
                if (VolumeService.isRunning()) {
                    engine.startAsync();
                    if (tone.isPlaying()) engine.addSessionAsync(tone.sessionId());
                }
                refresh();
            }
        });
        effectText = text(col, "", 14, false);
        findAppsHelp = text(col, "If music still jumps in big steps: let Fine Volume find "
                + "playing apps and lower each one's sound directly. This needs a one-time "
                + "permission. If you use the Shizuku app, start it and tap the button below.",
                14, false);
        shizukuButton = button(col, "Turn on with Shizuku", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                grantWithShizuku();
            }
        });
        shizukuText = text(col, "", 14, false);
        shizukuText.setVisibility(View.GONE);
        computerStep = text(col, "Without Shizuku, do it once from a computer with ADB "
                + "(USB debugging on):\n\n"
                + "adb shell pm grant com.finevolume android.permission.DUMP\n\n"
                + "Either way, Fine Volume still never goes online.", 14, false);
        computerStep.setTextIsSelectable(true);

        notifyButton = button(col, "Allow the status notification", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
                }
            }
        });

        text(col, "Something not right?", 18, true);
        text(col, "Copy a report of what Fine Volume sees on this phone (its settings, the "
                + "volume steps, which sound it's lowering and its recent log) and paste it to "
                + "whoever is helping you. Play some music first so the report includes it. It "
                + "contains no personal data and nothing is sent anywhere.", 14, false);
        button(col, "Copy report", new View.OnClickListener() {
            @Override
            public void onClick(final View v) {
                v.setEnabled(false);
                engine.reportAsync(new VolumeEngine.ReportCallback() {
                    @Override
                    public void onReport(String text) {
                        v.setEnabled(true);
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Fine Volume report", text));
                        String global = "";
                        for (String line : text.split("\n")) if (line.startsWith("global:")) global = line;
                        Diag.i("report copied, " + text.length() + " characters, " + global);
                        android.widget.Toast.makeText(MainActivity.this, "Report copied", android.widget.Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });

        text(col, "How it works", 18, true);
        text(col, "Android can't change the number of volume steps without root. Fine Volume "
                + "sets your phone's own step just above the level you choose, then lowers the "
                + "sound by the difference, easing each change in so it doesn't click. It never "
                + "goes louder than your phone's "
                + "maximum. It has no internet access.", 14, false);
        return scroll;
    }

    // ---- State ----------------------------------------------------------------------------

    private boolean buttonsOn() {
        String list = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(list)) return false;
        ComponentName me = new ComponentName(this, KeyService.class);
        for (String s : list.split(":")) {
            ComponentName c = ComponentName.unflattenFromString(s);
            if (me.equals(c)) return true;
        }
        return false;
    }

    private void refreshSoon() {
        stepsText.postDelayed(new Runnable() {
            @Override
            public void run() {
                refresh();
            }
        }, 400);
    }

    private void showSteps(int total, int per) {
        int presses = (total + per - 1) / per;
        float db = engine.dbPerPress(total, per);
        String each = db > 0f
                ? String.format(Locale.getDefault(), "each about %.1f dB louder or quieter", db)
                : "each the same change in loudness";
        stepsText.setText(String.format(Locale.getDefault(),
                "%d steps, %d per press: %d presses from silent to full, %s.",
                total, per, presses, each));
    }

    private void refresh() {
        if (onSwitch == null) return;
        updating = true;
        boolean on = Prefs.enabled(this);
        onSwitch.setChecked(on);

        int stock = engine.stockMax();
        stepsBar.setProgress((engine.total() - Prefs.MIN_TOTAL) / 5);
        perPressBar.setProgress(engine.perPress() - Prefs.MIN_PER_PRESS);
        showSteps(engine.total(), engine.perPress());

        int lvl = engine.level();
        volumeBar.setMax(engine.total());
        volumeBar.setProgress(lvl);
        String detail = engine.isActive()
                ? String.format(Locale.getDefault(), " (phone step %d of %d, %.1f dB quieter)",
                        engine.stockIndex(), stock, -engine.attenuation())
                : " (Fine Volume is off, so only your phone's own steps)";
        volumeText.setText(String.format(Locale.getDefault(), "%d of %d", lvl, engine.total()) + detail);

        boolean keys = buttonsOn();
        buttonsStatus.setText(keys
                ? "On. Each press of the volume buttons moves the number of steps chosen above. During calls and while "
                        + "the phone rings they work as usual."
                : "Off. The volume buttons still use your phone's own steps. Turn on \"Fine Volume "
                        + "buttons\" in Accessibility to use the fine steps.");
        buttonsSetup.setVisibility(keys ? View.GONE : View.VISIBLE);
        restrictedHelp.setVisibility(keys ? View.GONE : View.VISIBLE);
        appInfo.setVisibility(keys ? View.GONE : View.VISIBLE);
        panelSwitch.setChecked(Prefs.panel(this));

        boolean perApp = Prefs.mode(this) == Prefs.MODE_PER_APP;
        modeGlobal.setChecked(!perApp);
        modePerApp.setChecked(perApp);
        effectText.setText("Sound effect: " + engine.effectStatus());
        // Finding each playing app is no longer needed: the system-wide gain covers them all
        int find = View.GONE;
        findAppsHelp.setVisibility(find);
        shizukuButton.setVisibility(find);
        computerStep.setVisibility(find);

        boolean needNotify = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED;
        notifyButton.setVisibility(needNotify ? View.VISIBLE : View.GONE);
        updating = false;
    }
}
