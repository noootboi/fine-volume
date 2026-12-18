#!/usr/bin/env python3
"""Runs Fine Volume on an emulator and checks each fine step with a loudness meter.

Usage: emulator_test.py OUT_DIR fine-volume.apk meter.apk [shizuku.apk]

The meter app plays a steady tone in the foreground (like a music app) and logs the
loudness of the phone's whole sound output. Fine Volume stays in the background, as it
would on the phone, with its volume buttons turned on. The test presses the volume buttons
and records, for each press, the fine level, the phone's own step, the extra cut and the
measured loudness.
"""
import json
import os
import re
import subprocess
import sys
import time

OUT = sys.argv[1]
APK = sys.argv[2]
METER = sys.argv[3]
SHIZUKU = sys.argv[4] if len(sys.argv) > 4 and os.path.isfile(sys.argv[4]) else None
SHIZUKU_PKG = "moe.shizuku.privileged.api"
PKG = "com.finevolume"
METER_PKG = "com.finevolume.meter"
os.makedirs(OUT, exist_ok=True)
results = {"checks": {}, "notes": []}
log_lines = []


def adb(*args, check=False, timeout=120):
    p = subprocess.run(["adb"] + list(args), capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise RuntimeError("adb %s failed: %s %s" % (args, p.stdout, p.stderr))
    return p.stdout


def sh(cmd, timeout=120):
    return adb("shell", cmd, timeout=timeout)


def save(name, text):
    with open(os.path.join(OUT, name), "w") as f:
        f.write(text)


def screenshot(name):
    with open(os.path.join(OUT, name), "wb") as f:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=f, timeout=60)


def note(s):
    print(s, flush=True)
    results["notes"].append(s)


def logcat_since(mark):
    out = adb("logcat", "-d", "-v", "time", "-s", "FineVolume:I", "FVMeter:I", "AndroidRuntime:E")
    lines = out.splitlines()
    return lines[mark:] if mark <= len(lines) else lines


def logcat_len():
    return len(adb("logcat", "-d", "-v", "time", "-s", "FineVolume:I", "FVMeter:I", "AndroidRuntime:E").splitlines())


LEVEL_RE = re.compile(r"level=(\d+)/(\d+) step=(\d+) cut=(-?[\d.]+)dB phoneStep=(\d+) per=(\d+) max=(\d+)")
RMS_RE = re.compile(r"rms=(-?\d+) peak=(-?\d+) status=(-?\d+)")


def last_level():
    lines = logcat_since(0)
    for line in reversed(lines):
        m = LEVEL_RE.search(line)
        if m:
            return tuple(float(x) if i == 3 else int(x) for i, x in enumerate(m.groups()))
    return None


def hal_history(n):
    """The last n readings (50 ms each) of the audio output's own signal power, in dB."""
    vals = music_power_history()
    return vals[-n:]


def music_power_history():
    """The 50 ms signal power readings of the output thread that is playing the loudest
    (the meter's tone), oldest first."""
    out = sh("dumpsys media.audio_flinger")
    best, best_level = [], None
    for block in out.split("Output thread")[1:]:
        i = block.find("Signal power history (resolution: 50.0 ms)")
        if i < 0:
            continue
        vals = []
        for line in block[i:].splitlines()[1:]:
            if not re.match(r"\s+\d\d-\d\d ", line):
                break
            vals += [float(x) for x in re.findall(r"-?\d+\.\d", line.split(": ", 1)[1])]
        if len(vals) >= 5:
            level = sorted(vals[-10:])[len(vals[-10:]) // 2]
            if best_level is None or level > best_level:
                best, best_level = vals, level
    return best


def hal_power():
    """What the phone actually sends to the speaker, after every effect (the meter app's
    Visualizer sits before Fine Volume's effect, so it can't hear the cut). Median of the
    last half second of the audio output's own signal power log, in dB."""
    vals = music_power_history()
    if len(vals) >= 5:
        last = sorted(vals[-10:])
        return last[len(last) // 2]
    return None


def meter_rms(seconds=1.4):
    """Average loudness over the last readings, in dB (mB / 100)."""
    mark = logcat_len()
    time.sleep(seconds)
    vals = []
    for line in logcat_since(mark):
        m = RMS_RE.search(line)
        if m and int(m.group(3)) == 0:
            vals.append(int(m.group(1)) / 100.0)
    if not vals:
        return None
    vals = vals[1:] or vals  # the first reading can still be settling
    return sum(vals) / len(vals)


KEY_MODE = {"mode": "uinput"}
KEY_CODES = {"KEYCODE_VOLUME_UP": 115, "KEYCODE_VOLUME_DOWN": 114}
UINPUT = {"proc": None}


def uinput_start():
    """A virtual button device. Its presses go through the same path as the phone's own
    volume buttons (kernel, input reader, accessibility filter), unlike 'input keyevent'."""
    p = subprocess.Popen(["adb", "shell", "uinput", "-"], stdin=subprocess.PIPE,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    UINPUT["proc"] = p
    uinput_send({"id": 1, "command": "register", "name": "Fine Volume test buttons",
                 "vid": 6353, "pid": 41216, "bus": "usb",
                 "configuration": [{"type": "UI_SET_EVBIT", "data": [1]},
                                   {"type": "UI_SET_KEYBIT", "data": [114, 115]}]})
    time.sleep(3)


def uinput_send(obj):
    UINPUT["proc"].stdin.write(json.dumps(obj) + "\n")
    UINPUT["proc"].stdin.flush()


def key(code, times=1):
    if KEY_MODE["mode"] == "uinput":
        c = KEY_CODES[code]
        for _ in range(times):
            uinput_send({"id": 1, "command": "inject", "events": [1, c, 1, 0, 0, 0]})
            time.sleep(0.05)
            uinput_send({"id": 1, "command": "inject", "events": [1, c, 0, 0, 0, 0]})
            time.sleep(0.12)
        return
    for start in range(0, times, 20):
        n = min(20, times - start)
        sh("input keyevent " + " ".join([code] * n))


def phone_music_index():
    out = sh("dumpsys audio")
    m = re.search(r"- STREAM_MUSIC:.*?streamVolume:(\d+)", out, re.S)
    if m:
        return int(m.group(1))
    return None


def ui_dump():
    sh("uiautomator dump /sdcard/ui.xml")
    return sh("cat /sdcard/ui.xml")


def tap_text(pattern, scrolls=6):
    """Finds a view whose text matches pattern (scrolling down if needed) and taps it."""
    ui = ui_dump()
    for i in range(scrolls + 1):
        m = re.search(r'text="(' + pattern + r')"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui, re.I)
        if m:
            x = (int(m.group(2)) + int(m.group(4))) // 2
            y = (int(m.group(3)) + int(m.group(5))) // 2
            sh("input tap %d %d" % (x, y))
            return m.group(1)
        if i < scrolls:
            sh("input swipe 12 1600 12 700 300")
            time.sleep(1)
            ui = ui_dump()
    return None


def open_app():
    """Opens Fine Volume's screen at its top, closing the what's new pop-up if it shows."""
    sh("am start -W -n %s/.MainActivity" % PKG)
    time.sleep(2)
    ui = ui_dump()
    if "What's new" in ui or "What&apos;s new" in ui:
        RESULTS_REF["whats_new_seen"] = True
        m = re.search(r'text="OK"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui, re.I)
        if m:
            sh("input tap %d %d" % ((int(m.group(1)) + int(m.group(3))) // 2,
                                     (int(m.group(2)) + int(m.group(4))) // 2))
            time.sleep(1)
    # Back to the top of the screen (an earlier step may have left it scrolled down)
    for _ in range(5):
        sh("input swipe 12 700 12 1700 150")
    time.sleep(0.5)


RESULTS_REF = {}


def press_raw(code, pattern):
    """Sends a volume button's raw down (1) and up (0) events with the given pauses."""
    c = KEY_CODES[code]
    for value, pause in pattern:
        uinput_send({"id": 1, "command": "inject", "events": [1, c, value, 0, 0, 0]})
        time.sleep(pause)


def dump_granted():
    return "android.permission.DUMP: granted=true" in sh("dumpsys package %s" % PKG)


def shizuku_server_up():
    return "shizuku_server" in sh("ps -A -o NAME")


def shizuku_test():
    """Gives Fine Volume the DUMP permission with its Shizuku button, as the phone would."""
    if not SHIZUKU:
        note("Shizuku app not downloaded; Shizuku test skipped")
        return None
    note("Shizuku install: " + adb("install", "-r", "-g", SHIZUKU, timeout=300).strip())
    sh("pm revoke %s android.permission.DUMP" % PKG)
    note("DUMP before Shizuku: %s" % dump_granted())
    # Start Shizuku the way its own "Start via ADB" command does
    sh("monkey -p %s -c android.intent.category.LAUNCHER 1" % SHIZUKU_PKG)
    time.sleep(6)
    screenshot("s1-shizuku-app.png")
    apk_dir = os.path.dirname(sh("pm path %s" % SHIZUKU_PKG).strip().splitlines()[0].replace("package:", ""))
    starters = [l.strip() for l in sh("ls %s/lib/*/libshizuku.so 2>/dev/null" % apk_dir).splitlines() if l.strip()]
    starters.append("sh /storage/emulated/0/Android/data/%s/start.sh" % SHIZUKU_PKG)
    out = ""
    for cmd in starters:
        try:
            # The starter forks the server; send its output to a file so adb doesn't wait on it
            sh("%s </dev/null >/data/local/tmp/shizuku-start.log 2>&1" % cmd, timeout=60)
        except subprocess.TimeoutExpired:
            out += "(timed out)\n"
        out += "$ %s\n%s\n" % (cmd, sh("cat /data/local/tmp/shizuku-start.log"))
        time.sleep(3)
        if shizuku_server_up():
            break
    save("shizuku-start.txt", out)
    up = shizuku_server_up()
    note("Shizuku server running: %s" % up)
    if not up:
        return False
    sh("am force-stop %s" % SHIZUKU_PKG)
    open_app()
    time.sleep(1)
    tapped = tap_text("Turn on with Shizuku")
    note("Shizuku button tapped: %s" % bool(tapped))
    time.sleep(4)
    screenshot("s2-shizuku-ask.png")
    allow = None
    for _ in range(3):
        allow = tap_text("Allow all the time|ALLOW ALL THE TIME|Allow|ALLOW", scrolls=0)
        if allow:
            break
        time.sleep(2)
    note("Shizuku permission answer tapped: %s" % allow)
    granted = False
    for _ in range(10):
        time.sleep(1)
        granted = dump_granted()
        if granted:
            break
    time.sleep(2)
    screenshot("s3-shizuku-done.png")
    save("ui-shizuku.xml", ui_dump())
    msg = re.findall(r'text="((?:Done\.|Shizuku)[^"]*)"', ui_dump())
    note("Fine Volume says: %s" % msg)
    return granted


def main():
    adb("wait-for-device")
    sh("settings put global package_verifier_enable 0")
    note("Android " + sh("getprop ro.build.version.release").strip()
         + " (API " + sh("getprop ro.build.version.sdk").strip() + ")")
    adb("install", "-r", "-g", APK, check=True)
    adb("install", "-r", "-g", METER, check=True)
    sh("pm grant %s android.permission.RECORD_AUDIO" % METER_PKG)
    sh("pm grant %s android.permission.POST_NOTIFICATIONS" % PKG)
    # The one-time permission that lets the app find each playing app's sound session,
    # first through the app's own Shizuku button, then (whatever happened) with pm grant
    # Finding each playing app (and so Shizuku) is no longer used: the system-wide gain
    # covers every app
    note("Shizuku step not used any more")
    results["checks"]["no_crash_after_shizuku"] = PKG not in adb("logcat", "-d", "-b", "crash")
    sh("input keyevent KEYCODE_HOME")
    note("DUMP grant: " + (sh("pm grant %s android.permission.DUMP 2>&1" % PKG).strip() or "ok"))
    vname = re.findall(r"versionName=(\S+)", sh("dumpsys package %s" % PKG))
    note("installed version: %s" % vname)
    results["checks"]["real_version_number"] = bool(vname) and vname[0] != "1.0"
    perms = sh("dumpsys package %s | grep -i permission" % PKG)
    save("permissions.txt", perms)
    results["checks"]["no_internet_permission"] = "android.permission.INTERNET" not in perms

    # Android 17's background audio rules, strictest setting
    hard = sh("cmd audio set-enable-hardening enable 2>&1")
    note("audio hardening: " + (hard.strip() or "enabled"))

    adb("logcat", "-c")
    open_app()
    time.sleep(5)
    screenshot("1-app.png")
    services = sh("dumpsys activity services %s" % PKG)
    save("services.txt", services)
    results["checks"]["service_foreground"] = "isForeground=true" in services

    # Volume buttons on (the setting a person turns on in Accessibility)
    # "Allow restricted settings" is the step a person takes in App info for a sideloaded app
    note("restricted settings: " + sh("appops set %s ACCESS_RESTRICTED_SETTINGS allow 2>&1" % PKG).strip())
    connected = False
    for attempt in range(3):
        sh("settings put secure accessibility_enabled 1")
        sh("settings put secure enabled_accessibility_services %s/%s.KeyService" % (PKG, PKG))
        for _ in range(10):
            time.sleep(1)
            if "volume buttons connected" in sh("logcat -d -s FineVolume:I"):
                connected = True
                break
        if connected:
            break
        sh("settings put secure enabled_accessibility_services ''")
        time.sleep(2)
    save("accessibility.txt", sh("dumpsys accessibility"))
    note("volume buttons service connected: %s" % connected)
    results["checks"]["buttons_service_connected"] = connected

    # The meter plays its tone in the foreground; Fine Volume is now in the background
    sh("am start -W -n %s/.MeterActivity" % METER_PKG)
    time.sleep(4)
    if meter_rms(1.0) is None:
        note("meter gave no readings")

    # Do test key presses reach the volume buttons service?
    uinput_start()
    save("input-devices.txt", sh("getevent -lp 2>&1"))
    before = last_level()
    key("KEYCODE_VOLUME_DOWN")
    time.sleep(1.5)
    keylog = [l for l in sh("logcat -d -s FineVolume:I").splitlines() if " key " in l]
    note("virtual button device: key reached the app: %s, level %s -> %s" % (bool(keylog), before, last_level()))
    results["checks"]["keys_reach_app"] = bool(keylog)
    if not keylog:
        KEY_MODE["mode"] = "input"
        note("falling back to typed key events (these skip the accessibility filter)")

    # All the way down
    st = last_level()
    total = st[1] if st else 120
    key("KEYCODE_VOLUME_DOWN", total // (st[5] if st else 1) + 4)
    time.sleep(2)
    lvl = last_level()
    note("after pressing down: %s" % (lvl,))
    results["checks"]["buttons_move_fine_level"] = bool(lvl and lvl[0] == 0)

    def walk(label, count, down=False):
        rows = []
        prev = hal_power()
        cur = last_level()
        prev_level = cur[0] if cur else None
        for i in range(count):
            key("KEYCODE_VOLUME_DOWN" if down else "KEYCODE_VOLUME_UP")
            time.sleep(0.6)
            # The output's loudness every 50 ms around the press, to catch a brief jump
            around = hal_history(16)
            lv = last_level()
            rms = meter_rms()
            hal = hal_power()
            truth = phone_music_index()
            row = {"level": lv[0], "total": lv[1], "step": lv[2], "cut_db": lv[3],
                   "phone_step_logged": lv[4], "phone_step_dumpsys": truth, "rms_db": rms,
                   "hal_db": hal, "dir": "down" if down else "up"}
            # Coming from level 0 the music is silent, so the loudest output is some other
            # sound and there is nothing to compare a jump against
            if around and hal is not None and prev is not None and prev_level != 0 and lv[0] != 0:
                row["peak_over_db"] = round(max(around) - max(prev, hal), 2)
                row["dip_db"] = round(min(prev, hal) - min(around), 2)
            prev = hal
            prev_level = lv[0]
            rows.append(row)
            if row["cut_db"] < -0.5 and not os.path.exists(os.path.join(OUT, "audio_flinger_mid.txt")):
                # The effect chain while a cut is on: is the meter after the cut?
                save("audio_flinger_mid.txt", sh("dumpsys media.audio_flinger"))
            print(label, row, flush=True)
        return rows

    def media_key_lines():
        out = adb("logcat", "-d", "-v", "time", "-s", "MediaSessionService:D")
        return [l for l in out.splitlines() if "dispatchVolumeKeyEvent" in l and "ACTION_DOWN" in l]
    media_mark = len(media_key_lines())
    first = walk("low", 1)
    per = last_level()[5]
    total = last_level()[1]
    stock_max = last_level()[6]
    note("stock max %s, per press %s, total %s" % (stock_max, per, total))
    presses_all = (total + per - 1) // per
    # Every press from silent to full volume, then every press back down
    rows = first + walk("up", presses_all - 1)
    time.sleep(1)
    down_rows = walk("down", presses_all, down=True)

    # Quick presses, as when a button is held: the sound must never jump past where
    # it starts and ends
    key("KEYCODE_VOLUME_UP", presses_all // 2)
    time.sleep(2)
    start = hal_power()
    t0 = time.time()
    key("KEYCODE_VOLUME_UP", 3)
    time.sleep(1.5)
    end = hal_power()
    burst_up = hal_history(int((time.time() - t0) / 0.05) + 4)
    t0 = time.time()
    key("KEYCODE_VOLUME_DOWN", 3)
    time.sleep(1.5)
    end2 = hal_power()
    burst_down = hal_history(int((time.time() - t0) / 0.05) + 4)
    over = []
    if burst_up and start is not None and end is not None:
        over.append(round(max(burst_up) - max(start, end), 2))
    if burst_down and end is not None and end2 is not None:
        over.append(round(max(burst_down) - max(end, end2), 2))
    results["quick_presses_peak_over_db"] = over
    note("quick presses: start %s, after up %s, after down %s, peak over ends %s"
         % (start, end, end2, over))
    results["checks"]["no_jump_on_quick_presses"] = len(over) == 2 and max(over) <= 1.0

    # One press is one step: a bouncing button (down, up, down, up within 20 ms) and a press
    # held for almost half a second each move exactly one press
    if KEY_MODE["mode"] == "uinput":
        time.sleep(1.5)
        a = last_level()
        press_raw("KEYCODE_VOLUME_DOWN", [(1, 0.01), (0, 0.015), (1, 0.01), (0, 0.6)])
        time.sleep(1.2)
        b = last_level()
        press_raw("KEYCODE_VOLUME_DOWN", [(1, 0.45), (0, 0.6)])
        time.sleep(1.2)
        c0 = last_level()
        # A bounce as the button is let go: press, release, touch again 5 ms later
        press_raw("KEYCODE_VOLUME_UP", [(1, 0.12), (0, 0.005), (1, 0.01), (0, 0.6)])
        time.sleep(1.2)
        c = last_level()
        release_bounce = (c[0] - c0[0]) if c and c0 else None
        press_raw("KEYCODE_VOLUME_UP", [(1, 1.6), (0, 0.6)])
        time.sleep(1.5)
        d = last_level()
        one = {"bounce": (a[0] - b[0]) if a and b else None,
               "half_second_hold": (b[0] - c0[0]) if b and c0 else None,
               "long_hold_up": (d[0] - c[0]) if c and d else None,
               "release_bounce": release_bounce}
        results["one_press_moves"] = one
        note("one press moves (in levels, press = %s): %s" % (per, one))
        results["checks"]["bounce_is_one_step"] = one["bounce"] == per
        results["checks"]["slightly_long_press_is_one_step"] = (b[0] - c0[0]) == per if b and c0 else False
        results["checks"]["release_bounce_is_one_step"] = release_bounce == per
        results["checks"]["holding_repeats"] = (one["long_hold_up"] or 0) >= 3 * per

    # The panel, shown right after a press
    key("KEYCODE_VOLUME_UP")
    time.sleep(0.4)
    screenshot("2-panel.png")
    windows = sh("dumpsys window windows")
    results["checks"]["panel_shown"] = "Fine Volume panel" in windows
    time.sleep(3.5)
    results["checks"]["panel_hides"] = "Fine Volume panel" not in sh("dumpsys window windows")

    results["rows"] = rows
    results["down_rows"] = down_rows
    # Going down is as fine as going up: every press down is quieter
    dh = [r for r in down_rows if r.get("hal_db") is not None]
    falls = [round(a["hal_db"] - b["hal_db"], 2) for a, b in zip(dh, dh[1:])
             if b["level"] == a["level"] - per and b["level"] > 0]
    results["falls_db"] = falls
    results["checks"]["each_step_quieter_going_down"] = bool(falls) and min(falls) >= 0.2
    # Every press down changes the sound by the same amount
    results["checks"]["even_steps_going_down"] = (
        len(falls) >= presses_all - 3 and max(falls) - min(falls) <= 1.0)
    # The same level sounds the same whichever way it was reached
    up_at = {r["level"]: r["hal_db"] for r in rows if r.get("hal_db") is not None}
    diffs = [round(r["hal_db"] - up_at[r["level"]], 2) for r in dh if r["level"] in up_at]
    results["up_down_diffs_db"] = diffs
    results["checks"]["same_loudness_up_and_down"] = bool(diffs) and max(abs(d) for d in diffs) <= 1.0
    # No press makes the sound jump above both where it was and where it ends up
    peaks = [r["peak_over_db"] for r in rows + down_rows if "peak_over_db" in r]
    results["peaks_over_db"] = peaks
    results["checks"]["no_jump_during_a_press"] = (
        len(peaks) >= len(rows) + len(down_rows) - 2 and max(peaks) <= 1.0)
    # Where the phone's own step changed, the sound faded down around it (the fix for the
    # clicks); count how often the step changed
    seq = rows + down_rows
    changes = [b for a, b in zip(seq, seq[1:]) if b["step"] != a["step"] and abs(b["level"] - a["level"]) == per]
    results["step_changes"] = len(changes)
    results["step_change_dips_db"] = [b.get("dip_db") for b in changes]
    # The phone's step changes together with the gain, so the sound doesn't dip there
    mid_changes = [b for a, b in zip(seq, seq[1:]) if b in changes and a["level"] > 0 and b["level"] > 0]
    results["mid_step_change_dips_db"] = [b.get("dip_db") for b in mid_changes]
    results["checks"]["smooth_step_changes"] = bool(mid_changes) and all(
        b.get("dip_db") is not None and b["dip_db"] <= 3.0 for b in mid_changes)
    dips = [r["dip_db"] for r in rows + down_rows if "dip_db" in r]
    results["dips_db"] = dips
    note("largest jump above during a press %.2f dB, largest dip %.2f dB" % (max(peaks or [0]), max(dips or [0])))
    # Every press during the walk went to Fine Volume, none on to the phone's own volume
    leaked = media_key_lines()[media_mark:]
    note("presses passed on to the phone during the walk: %d" % len(leaked))
    results["checks"]["no_press_leaks"] = len(leaked) == 0
    measured = [r for r in rows if r["rms_db"] is not None]
    results["checks"]["meter_works"] = len(measured) >= len(rows) - 1
    hal_rows = [r for r in rows if r.get("hal_db") is not None]
    results["checks"]["speaker_meter_works"] = len(hal_rows) >= len(rows) - 1
    rises = []
    for a, b in zip(hal_rows, hal_rows[1:]):
        if b["level"] == a["level"] + per and a["level"] > 0:
            rises.append(round(b["hal_db"] - a["hal_db"], 2))
    results["rises_db"] = rises
    # Every press up is audibly louder at the speaker, in-between levels included
    results["checks"]["each_step_louder"] = bool(rises) and min(rises) >= 0.3
    # ... and by the same amount every time
    results["checks"]["even_steps_going_up"] = (
        len(rises) >= presses_all - 3 and max(rises) - min(rises) <= 1.0)
    # Each press moves exactly the chosen number of steps
    moves = [b["level"] - a["level"] for a, b in zip(rows, rows[1:])]
    moves += [a["level"] - b["level"] for a, b in zip(down_rows, down_rows[1:])]
    results["level_moves"] = moves
    results["checks"]["each_press_moves_chosen_steps"] = bool(moves) and all(
        m == per or (m < per and (r["level"] in (0, total))) for m, r in zip(moves, (rows[1:] + down_rows[1:])))
    results["checks"]["steps_set"] = all(
        r["step"] == r["phone_step_logged"] for r in rows)
    in_between = [r for r in rows if r["cut_db"] < -0.05]
    results["checks"]["in_between_levels_used"] = len(in_between) > 0

    # The cut lands on the music app's own session (it sends no request for effects in
    # this mode), and the sound isn't lowered twice: each in-between level is as much
    # quieter than the full stock step as the app says
    log = sh("logcat -d -s FineVolume:I")
    meter_sessions = re.findall(r"package:%s .*? session:(\d+)" % re.escape(METER_PKG),
                                sh("dumpsys audio"))
    note("meter sessions: %s" % meter_sessions)
    results["checks"]["found_playing_app"] = any(
        re.search(r"found (playing|paused|announced) session %s\b" % m, log) for m in meter_sessions)
    both = hal_rows + [r for r in down_rows if r.get("hal_db") is not None]
    # Two levels on the same phone step differ at the speaker by exactly the difference
    # in the cut the app says it applied
    errors = []
    by_step = {}
    for r in both:
        if r["level"] > 0:
            by_step.setdefault(r["step"], []).append(r)
    for st, rs in by_step.items():
        ref = max(rs, key=lambda r: r["cut_db"])
        for r in rs:
            if r is not ref and abs(r["cut_db"] - ref["cut_db"]) > 0.5:
                errors.append(round((r["hal_db"] - ref["hal_db"]) - (r["cut_db"] - ref["cut_db"]), 2))
    results["cut_errors_db"] = errors
    note("measured minus intended cut, dB: %s" % errors)
    results["checks"]["cut_matches_target"] = bool(errors) and max(abs(e) for e in errors) <= 1.5

    def set_phone_step(n):
        """Moves the phone's own media step from outside the app, as the stock panel or
        Bluetooth headphones would."""
        sh("cmd audio set-volume 3 %d" % n)
        if phone_music_index() != n:
            sh("media volume --stream 3 --set %d" % n)
        return phone_music_index() == n

    # The phone nudges the step right after the app moved it (Bluetooth headphones
    # reporting their volume back): the fine level must stay, not jump to a stock step.
    # Presses up one at a time until the app moves the phone's step, then nudges it one
    # higher straight away.
    time.sleep(2)
    echo = {}
    step0 = phone_music_index()
    for i in range(12):
        before = last_level()
        mark = logcat_len()
        key("KEYCODE_VOLUME_UP")
        time.sleep(0.35)
        cur = phone_music_index()
        if cur is not None and step0 is not None and cur != step0:
            t0 = time.time()
            target = cur + 1 if cur < stock_max else cur - 1
            lvl_now = before[0] + per if before else None
            echo = {"presses": i + 1, "step_set_by_app": cur, "echo_step": target,
                    "level_before_echo": lvl_now}
            echo["phone_took_echo"] = set_phone_step(target)
            echo["echo_after_s"] = round(time.time() - t0 + 0.35, 2)
            time.sleep(3)
            after = last_level()
            lines = logcat_since(mark)
            echo["seen_as_nudge"] = any(("phone moved the step" in l or "phone set step" in l)
                                        for l in lines)
            echo["seen_as_outside_change"] = any("outside change" in l for l in lines)
            if after:
                echo.update({"level_after": after[0], "step_after": after[2],
                             "phone_step_after": phone_music_index(), "cut_after_db": after[3]})
            if echo["phone_took_echo"] and after:
                results["checks"]["keeps_level_when_phone_nudges_step"] = (
                    echo["seen_as_nudge"] and not echo["seen_as_outside_change"]
                    and after[0] == lvl_now and echo["phone_step_after"] == target)
            break
        step0 = cur
    results["echo"] = echo
    note("phone nudges the step after a press: %s" % echo)

    # Someone else changes the volume well after the last press (the stock panel)
    time.sleep(2)
    mark = logcat_len()
    took = set_phone_step(3 if phone_music_index() != 3 else 5)
    time.sleep(3)
    followed = any(("outside change to step %d" % phone_music_index()) in l for l in logcat_since(mark))
    note("outside change to step 3 or 5 took: %s, followed: %s" % (took, followed))
    results["checks"]["follows_outside_change"] = followed

    # Like the user's phone: another app (an equaliser app) holds the gain effect on the
    # whole output. Fine Volume must work alongside it with the equaliser, steps still even
    sh("am start -S -W -n %s/.MeterActivity --ez hold_gain true" % METER_PKG)
    time.sleep(3)
    open_app()
    mark = logcat_len()
    tap_text("Fine volume on", scrolls=0)
    time.sleep(2)
    tap_text("Fine volume on", scrolls=0)
    time.sleep(4)
    sh("am start -W -n %s/.MeterActivity" % METER_PKG)
    time.sleep(3)
    eq_lines = logcat_since(mark)
    meter_held = any("holding the gain effect on the whole output, control=true" in l for l in eq_lines + logcat_since(0)[-4000:])
    saw_other = any(("another app" in l or "gain effect unavailable" in l) for l in eq_lines)
    results["checks"]["works_beside_other_gain_app"] = (
        any(("system-wide equaliser ready" in l or "system-wide plain gain" in l) for l in eq_lines)
        and saw_other)
    note("meter holds the gain effect with control: %s" % meter_held)
    note("beside another gain app: %s" % [l.split("): ", 1)[-1] for l in eq_lines if "system-wide" in l or "another app" in l][:4])
    key("KEYCODE_VOLUME_DOWN", 6)
    time.sleep(2)
    eq_rows = walk("eq", 8)
    eq_h = [r for r in eq_rows if r.get("hal_db") is not None]
    eq_rises = [round(b2["hal_db"] - a2["hal_db"], 2) for a2, b2 in zip(eq_h, eq_h[1:])
                if b2["level"] == a2["level"] + per and a2["level"] > 0]
    results["eq_rises_db"] = eq_rises
    results["eq_rows"] = eq_rows
    results["checks"]["even_steps_beside_other_gain_app"] = (
        len(eq_rises) >= 5 and min(eq_rises) >= 0.3 and max(eq_rises) - min(eq_rises) <= 1.6)
    eq_peaks = [r["peak_over_db"] for r in eq_rows if "peak_over_db" in r]
    results["checks"]["no_jump_beside_other_gain_app"] = bool(eq_peaks) and max(eq_peaks) <= 1.0

    # The report the user can copy from the app, made while music plays
    open_app()
    time.sleep(1)
    mark = logcat_len()
    report_tapped = tap_text("Copy report", scrolls=10)
    time.sleep(8)
    copied = [l for l in logcat_since(mark) if "report copied" in l]
    note("report button tapped: %s, %s" % (report_tapped, copied[-1:] ))
    m = re.search(r"report copied, (\d+) characters", copied[-1]) if copied else None
    results["checks"]["report_copies"] = (bool(m) and int(m.group(1)) > 500
                                          and "enabled=true" in copied[-1])
    results["checks"]["whats_new_shown"] = bool(RESULTS_REF.get("whats_new_seen"))
    screenshot("4-report.png")

    # Per-app mode: switch it in the app, then the meter asks for effects on its session
    open_app()
    time.sleep(1)
    sh("uiautomator dump /sdcard/ui.xml")
    ui = sh("cat /sdcard/ui.xml")
    save("ui-main.xml", ui)
    tapped = False
    for _ in range(4):
        m = re.search(r'text="Only music apps[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui)
        if m:
            x = (int(m.group(1)) + int(m.group(3))) // 2
            y = (int(m.group(2)) + int(m.group(4))) // 2
            sh("input tap %d %d" % (x, y))
            tapped = True
            break
        sh("input swipe 12 1600 12 600 300")
        time.sleep(1)
        sh("uiautomator dump /sdcard/ui.xml")
        ui = sh("cat /sdcard/ui.xml")
    time.sleep(2)
    screenshot("3-app-per-app-mode.png")
    note("per-app option tapped: %s" % tapped)
    per_rows = []
    if tapped:
        sh("am start -W -n %s/.MeterActivity" % METER_PKG)
        time.sleep(4)
        cur = last_level()
        if cur:
            per_rows = walk("per-app", 5)
    results["per_app_rows"] = per_rows
    pr = [r for r in per_rows if r.get("hal_db") is not None]
    per_rises = [round(b["hal_db"] - a["hal_db"], 2) for a, b in zip(pr, pr[1:]) if b["level"] == a["level"] + per]
    results["per_app_rises_db"] = per_rises
    results["checks"]["per_app_each_step_louder"] = bool(per_rises) and min(per_rises) >= 0.3

    save("audio_flinger.txt", sh("dumpsys media.audio_flinger"))
    audio = sh("dumpsys audio")
    save("dumpsys-audio.txt", audio)
    save("hardening.txt", "\n".join(l for l in audio.splitlines() if "ardening" in l))
    crash = adb("logcat", "-d", "-b", "crash")
    save("crash-log.txt", crash)
    results["checks"]["no_crash"] = PKG not in crash
    save("logcat.txt", adb("logcat", "-d", "-v", "time"))
    open_app()
    time.sleep(2)
    screenshot("4-app-end.png")


try:
    main()
except Exception as e:  # keep whatever was gathered
    note("test stopped: %r" % (e,))
    results["checks"]["finished"] = False
else:
    results["checks"]["finished"] = True
save("results.json", json.dumps(results, indent=2))
print(json.dumps(results["checks"], indent=2))
