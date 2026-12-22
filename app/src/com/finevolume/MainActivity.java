package com.finevolume;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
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
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/** The settings screen: turn it on, choose the steps, set up the buttons, copy a report. */
public class MainActivity extends Activity implements VolumeEngine.Listener {
    /** What changed in this version, shown once on the first open after an update. */
    static final String[] WHATS_NEW = {
        "Rebuilt from the ground up: smaller, faster, and lighter on the battery, with every feature you asked for kept.",
        "One gain on your phone's whole sound, always on; only its amount changes. When your phone's own step has to move, the gain carries the sound across, so the change is smooth.",
        "Each press changes the loudness by the same amount, up or down, with music playing or not. Choose the number of steps and how many each press moves under Steps.",
        "One press is one step: a bouncing button or a slightly long press moves one step. Hold a button for more than half a second to keep moving.",
        "Works alongside another equaliser or volume app, and says so on this screen.",
        "Turning Fine Volume on never starts louder than your phone's volume, and the volume bar follows your finger without lagging.",
        "The Shizuku button is gone: nothing needs it any more, so the app asks for fewer permissions.",
    };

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
    private View buttonsHelp;
    private Switch panelSwitch;
    private TextView effectText;
    private Button notifyButton;
    private AlertDialog whatsNew;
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

    @Override
    protected void onPause() {
        engine.removeListener(this);
        super.onPause();
    }

    @Override
    protected void onStop() {
        tone.stop();
        if (toneButton != null) toneButton.setText("Play test tone");
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (whatsNew != null && whatsNew.isShowing()) whatsNew.dismiss();
        super.onDestroy();
    }

    /** A volume change: only the volume line moves, so this stays cheap while a button is held. */
    @Override
    public void onVolumeChanged() {
        refreshVolume();
    }

    // ---- What's new -----------------------------------------------------------------------

    private void showWhatsNew() {
        final long code;
        String name;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            name = pi.versionName;
        } catch (Exception e) {
            return;
        }
        final SharedPreferences p = Prefs.of(this);
        if (p.getLong("seen_version", -1) == code) return;
        if (whatsNew != null && whatsNew.isShowing()) return;
        StringBuilder b = new StringBuilder();
        for (String line : WHATS_NEW) b.append("\u2022 ").append(line).append("\n\n");
        whatsNew = new AlertDialog.Builder(this)
                .setTitle("What's new in Fine Volume " + (name != null ? name : ""))
                .setMessage(b.toString().trim())
                .setPositiveButton("OK", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        // Seen once OK is tapped, so it shows again if it was closed another way
                        p.edit().putLong("seen_version", code).apply();
                    }
                })
                .show();
        Diag.i("showed what's new for version " + name);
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

    private SeekBar bar(LinearLayout parent, int max, final BarChange change) {
        SeekBar s = new SeekBar(this);
        s.setMax(max);
        parent.addView(s);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && !updating) change.onChange(p, false);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                if (!updating) change.onChange(s.getProgress(), true);
            }
        });
        return s;
    }

    private interface BarChange {
        void onChange(int progress, boolean released);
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
                + "one always-on gain fills in evenly between them.", 15, false);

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
                refreshSoon();
            }
        });

        // Steps
        text(col, "Steps", 18, true);
        stepsText = text(col, "", 15, false);
        text(col, "Steps from silent to full volume", 14, false);
        stepsBar = bar(col, (Prefs.MAX_TOTAL - Prefs.MIN_TOTAL) / 5, new BarChange() {
            @Override
            public void onChange(int p, boolean released) {
                int total = Prefs.MIN_TOTAL + 5 * p;
                // Applied once, on release, so dragging doesn't move the volume step by step
                if (released) {
                    engine.changeStepsAsync(total, engine.perPress());
                    refreshSoon();
                } else {
                    showSteps(LevelMath.gridTotal(total, engine.perPress(), Prefs.MIN_TOTAL, Prefs.MAX_TOTAL), engine.perPress());
                }
            }
        });
        text(col, "Steps each button press moves", 14, false);
        perPressBar = bar(col, Prefs.MAX_PER_PRESS - Prefs.MIN_PER_PRESS, new BarChange() {
            @Override
            public void onChange(int p, boolean released) {
                int k = Prefs.MIN_PER_PRESS + p;
                if (released) {
                    engine.changeStepsAsync(engine.total(), k);
                    refreshSoon();
                } else {
                    showSteps(LevelMath.gridTotal(engine.total(), k, Prefs.MIN_TOTAL, Prefs.MAX_TOTAL), k);
                }
            }
        });

        // Volume now
        text(col, "Media volume", 18, true);
        volumeText = text(col, "", 15, false);
        volumeBar = bar(col, 1, new BarChange() {
            @Override
            public void onChange(int p, boolean released) {
                engine.setLevelAsync(p);
            }
        });
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(row);
        button(row, "\u2212", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.pressAsync(-1);
            }
        });
        button(row, "+", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.pressAsync(1);
            }
        });
        toneButton = button(row, "Play test tone", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (tone.isPlaying()) {
                    tone.stop();
                    toneButton.setText("Play test tone");
                } else {
                    tone.start();
                    toneButton.setText("Stop test tone");
                }
            }
        });

        // Volume buttons
        text(col, "Volume buttons", 18, true);
        buttonsStatus = text(col, "", 15, false);
        LinearLayout help = new LinearLayout(this);
        help.setOrientation(LinearLayout.VERTICAL);
        col.addView(help);
        buttonsHelp = help;
        button(help, "Turn on in Accessibility settings", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        text(help, "If Android says the setting is restricted, open App info, tap the \u22EE "
                + "menu at the top right, choose \"Allow restricted settings\", and then turn on "
                + "\"Fine Volume buttons\" in Accessibility.", 14, false);
        button(help, "Open App info", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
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

        // Status
        text(col, "Sound effect", 18, true);
        effectText = text(col, "", 14, false);
        notifyButton = button(col, "Allow the status notification", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
                }
            }
        });

        // Report
        text(col, "Something not right?", 18, true);
        text(col, "Copy a report of what Fine Volume sees on this phone (its settings, the "
                + "volume steps, the sound effect it uses and its recent log) and paste it to "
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
                        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("Fine Volume report", text));
                        String global = "";
                        for (String line : text.split("\n")) if (line.startsWith("global:")) global = line;
                        Diag.i("report copied, " + text.length() + " characters, " + global);
                        Toast.makeText(MainActivity.this, "Report copied", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });

        text(col, "How it works", 18, true);
        text(col, "Android can't change the number of volume steps without root. Fine Volume "
                + "keeps your phone's own steps and puts one gain on its whole sound output. For "
                + "each level it sets your phone's step at or just above it and lowers the sound "
                + "by the difference, so it never goes louder than your phone allows and never "
                + "clips. The gain is always on and only its amount changes; when your phone's "
                + "step has to move, the gain moves with it so the sound glides by one step. It "
                + "has no internet access.", 14, false);
        return scroll;
    }

    // ---- State ----------------------------------------------------------------------------

    private boolean buttonsOn() {
        String list = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(list)) return false;
        ComponentName me = new ComponentName(this, KeyService.class);
        for (String s : list.split(":")) {
            if (me.equals(ComponentName.unflattenFromString(s))) return true;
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
                "%d steps, %d per press: %d presses from silent to full, %s.", total, per, presses, each));
    }

    private void refreshVolume() {
        if (volumeText == null) return;
        updating = true;
        int lvl = engine.level();
        int total = engine.total();
        volumeBar.setMax(total);
        volumeBar.setProgress(lvl);
        String detail = engine.isActive()
                ? String.format(Locale.getDefault(), " (phone step %d of %d, gain %.1f dB)",
                        engine.stockIndex(), engine.stockMax(), engine.gainDb())
                : " (Fine Volume is off, so only your phone's own steps)";
        volumeText.setText(String.format(Locale.getDefault(), "%d of %d", lvl, total) + detail);
        effectText.setText(engine.effectStatus());
        updating = false;
    }

    private void refresh() {
        if (onSwitch == null) return;
        updating = true;
        onSwitch.setChecked(Prefs.enabled(this));
        stepsBar.setProgress((engine.total() - Prefs.MIN_TOTAL) / 5);
        perPressBar.setProgress(engine.perPress() - Prefs.MIN_PER_PRESS);
        showSteps(engine.total(), engine.perPress());
        boolean keys = buttonsOn();
        buttonsStatus.setText(keys
                ? "On. Each press of the volume buttons moves the number of steps chosen above. "
                        + "During calls and while the phone rings they work as usual."
                : "Off. The volume buttons still use your phone's own steps. Turn on \"Fine Volume "
                        + "buttons\" in Accessibility to use the fine steps.");
        buttonsHelp.setVisibility(keys ? View.GONE : View.VISIBLE);
        panelSwitch.setChecked(Prefs.panel(this));
        boolean needNotify = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED;
        notifyButton.setVisibility(needNotify ? View.VISIBLE : View.GONE);
        updating = false;
        refreshVolume();
    }
}
