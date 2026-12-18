# Fine Volume

More media volume steps on Android, without root. Made for a Motorola Signature on Android 17,
and should work on any phone with Android 9 or later.

## What it does

Android can't change how many volume steps a phone has without root (the step count is a
read-only system property). So Fine Volume keeps your phone's own steps and adds quieter
levels between them, like Samsung's Sound Assistant:

- **Steps:** choose how many steps there are from silent to full volume (10 to 300,
  105 by default) and how many each button press moves (1 to 20, 5 by default). Every
  press changes the loudness by the same amount, up or down, across the whole range.
- **How:** for each level it sets your phone's own step at or just above it, then lowers the
  sound by the difference with an audio effect, eased in over a few milliseconds so it
  doesn't click. The effect stays on while Fine Volume is on.
- **Quieter than the quietest step:** the lowest levels go below your phone's lowest step,
  down to about 18 dB quieter.
- **Never louder** than your phone's maximum.
- **Volume buttons:** with "Fine Volume buttons" turned on in Accessibility, each press moves
  one fine step and shows a small panel at the side of the screen. Drag the panel's bar, or
  tap ⋯ for the phone's own panel (ring, alarm, calls). During calls and while the phone
  rings the buttons work as usual.
- **Battery:** it does nothing between volume changes. A small foreground service stays
  running (Android 17 ignores volume changes from apps that don't have one), with a silent,
  minimised notification.
- **Privacy:** no internet permission. The accessibility part only receives the volume up
  and down buttons; it doesn't read the screen or what you type.

## Install

1. Download the APK from the latest release and open it on the phone. Allow installs from
   your browser or file manager if asked.
2. Open **Fine Volume**. It turns itself on. Allow the notification if asked.
3. Tap **Turn on in Accessibility settings**, find **Fine Volume buttons** and turn it on.
   Android 13 and later block this for apps installed from a file: if the switch is greyed
   out or says "restricted setting", go to **App info → ⋮ (top right) → Allow restricted
   settings**, then turn it on again.

No computer or ADB is needed. If you'd rather use ADB, installing with
`adb install fine-volume-<version>.apk` avoids the restricted-setting step, and this turns
the buttons on:

```
adb shell settings put secure enabled_accessibility_services com.finevolume/com.finevolume.KeyService
adb shell settings put secure accessibility_enabled 1
```

(That replaces any other accessibility services you have on; add them with `:` between.)

## If the music still jumps in big steps

Some phones, Motorola's included, play music on an output that the shared effect doesn't
reach, so you only hear the stock steps. A one-time permission fixes that: it lets Fine
Volume see which apps are playing and lower each app's own sound directly, like an
equaliser app.

**With Shizuku (no computer):** install [Shizuku](https://shizuku.rikka.app/), start it
(Wireless debugging in Developer options), then open Fine Volume and tap **Turn on with
Shizuku** and allow it. You can stop Shizuku afterwards; the permission stays.

**With a computer instead:** turn on USB debugging, connect the phone to a computer with ADB,
and run

```
adb shell pm grant com.finevolume android.permission.DUMP
```

The permission stays after restarts and updates. The app still has no internet access. The
status line then reads "Working on each playing app's sound" while music plays.

## Something not right?

Play some music, open Fine Volume and tap **Copy report** near the bottom. It copies what the
app sees on your phone (its settings, your phone's volume steps, which sound it's lowering,
where that sound goes, and its own recent log) so you can paste it to whoever is helping
you. It has no personal data, and nothing is sent anywhere by the app.

## If it makes no difference

The default mode, **All apps**, attaches the effect to the phone's whole sound output. Some
phones ignore effects there. Use **Play test tone** and move the volume bar: if the in-between
steps sound the same, switch to **Only music apps that ask for sound effects**. That works
with players that announce their sound to effect apps (many music players do; some, such as
YouTube, don't).

## Limits

- Only media volume gets fine steps. Ring, alarm, notification and call volume keep the
  stock steps.
- Bluetooth headphones with absolute volume: the headphones do the stock steps and Fine
  Volume lowers the sound in between, using the phone speaker's loudness curve as a guide,
  so the in-between steps may be slightly uneven.
- Another equaliser or effect app (or Motorola's own audio settings) can take over the
  effect. Fine Volume takes it back on the next press, but two effect apps may fight.
- With the screen off, Android may handle the buttons itself; Fine Volume then follows the
  stock step it sets.
- Outside volume changes (the phone's own panel, a headset button) move to that stock step.

## Building

`ci/build.sh` builds the APK with the Android SDK's own tools (aapt2, d8, apksigner), no
Gradle. GitHub Actions builds every push, tests it on an Android 17 emulator with a loudness
meter (`ci/emulator_test.py`, `ci/meter/`), and publishes builds that pass as releases.

## Updates with Obtainium

In Obtainium, tap **Add app** and paste `https://github.com/noootboi/fine-volume`. Each build
that passes the tests is published as a new release, and Obtainium installs it over the old
one, keeping your settings.
