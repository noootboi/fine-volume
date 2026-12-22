# Moving Fine Volume to Rust: plan

Status: plan only. Nothing is converted until Raymond says so.

## What would gain from Rust, honestly

Fine Volume spends almost all its time waiting on Android's sound system: setting the
phone's step, setting the gain effect every 10 ms during a glide, reading the volume.
Those are calls into Android (binder calls) and they cost the same from any language. The
arithmetic itself (which step, how much cut, the glide plan) takes microseconds per press.

Measured on the Android 17 emulator (CI, 22 Dec 2026, rebuilt 1.0.36 vs 1.0.34):

| | 1.0.34 | rebuilt |
|---|---|---|
| App size | 74.5 KB | 45.9 KB |
| Time to finish a press (median) | 103 ms | 108 ms (the glide is deliberately 20 ms longer going down, so it never bumps) |
| CPU for 20 presses | 320 ms | 330 ms |
| CPU while idle, 30 s | 0 ms | 0 ms |
| Memory | 20.9 MB | 20.0 MB |

So a Rust core would make presses no faster you could hear, and would add a native library
of roughly 300 KB to 1 MB to a 46 KB app. What Rust would give: one tested core that could
be shared (with a desktop or Wear OS version, say), and memory safety in that core.

## The boundary (already in place)

`app/src/com/finevolume/LevelMath.java` holds all the arithmetic and imports nothing from
Android. Every input is passed in; nothing is read from the phone; the same inputs always
give the same outputs. This is the part to port:

- `LevelMath(curve[], total, perPress, minStep, maxCut)`
- `maxStep()`, `floorDb()`, `targetDb(level)`, `stepFor(level)`, `gainDb(level, step)`
- `levelAtOrBelow(step)`, `onGrid(level)`, `afterPresses(level, presses)`, `dbPerPress()`
- static `rescale`, `gridTotal`, `amp`, `db`, `rampTicks`, `clamp`
- static `crossing(fromGain, toGain, oldStepDb, newStepDb, ticks, downWait, upLead)`
  returning the per-tick gain list and the tick at which the step changes

Stays in Java (Android only offers these to Java or Kotlin): `GainEffect` (audio effects),
`VolumeEngine` (AudioManager, the worker thread, timing), `KeyService` (the volume buttons),
`VolumeService`, `MainActivity` and the panel.

## Steps, when asked

1. Make a Rust crate `fine_volume_core` with the functions above, `f32`/`i32` only, no
   allocation except the crossing's gain list.
2. Port every check in `ci/test/com/finevolume/LevelMathTest.java` to Rust tests, and add a
   test that runs the Java checks against the Rust build, so both give identical numbers
   for his phone's curve and the other test curves.
3. Expose it over JNI (`jni` crate). One call per press is enough: pass the curve once when
   it changes, keep it on the Rust side, and return step and gain together, so a press makes
   one crossing into Rust, not five.
4. Build with `cargo-ndk` for `arm64-v8a` only (his phone), in the existing GitHub Actions
   build. Keep the Java `LevelMath` as the fallback if the library fails to load.
5. Let the emulator test decide: it already measures speed, CPU, memory and size against the
   previous release, and every loudness check must still pass before anything is released.
