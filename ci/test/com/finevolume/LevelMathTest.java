package com.finevolume;

/**
 * Checks LevelMath on its own, with the volume curves of the emulator and of the user's
 * phone. Runs in the build job before anything is installed: java LevelMathTest.
 */
public class LevelMathTest {
    static int failures;

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) {
        // The user's Motorola Signature (speaker), from his report
        float[] moto = {-128f, -68f, -58f, -49.5f, -43f, -38.5f, -31.5f, -28.5f, -27f, -25.5f,
                -17.8f, -15f, -10f, -8f, -5f, 0f};
        float[] even = new float[16];
        for (int i = 1; i <= 15; i++) even[i] = -48f * (15 - i) / 14f;
        even[0] = even[1] - 60f;
        for (float[] curve : new float[][]{moto, even}) {
            for (int[] tk : new int[][]{{105, 5}, {100, 1}, {60, 3}, {300, 20}}) {
                for (float maxCut : new float[]{60f, 13f}) {
                    run(curve, tk[0], tk[1], maxCut);
                }
            }
        }
        for (int t = 10; t <= 300; t += 7) {
            for (int k = 1; k <= 20; k++) {
                int g = LevelMath.gridTotal(t, k, 10, 300);
                check(g % k == 0 && g >= 10 && g <= 300, "gridTotal " + t + "/" + k + " = " + g);
            }
        }
        crossings(moto);
        crossings(even);
        System.out.println(failures == 0 ? "LevelMath: all checks passed" : "LevelMath: " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(float[] curve, int total, int per, float maxCut) {
        LevelMath m = new LevelMath(curve, total, per, 0, maxCut);
        String tag = total + "/" + per + " cut " + maxCut + ": ";
        // Every level is evenly spaced in loudness
        float d = m.targetDb(2) - m.targetDb(1);
        for (int l = 1; l < total; l++) {
            check(Math.abs((m.targetDb(l + 1) - m.targetDb(l)) - d) < 1e-3, tag + "even at " + l);
        }
        check(Math.abs(m.targetDb(total) - curve[15]) < 1e-3, tag + "full volume at the top");
        for (int l = 0; l <= total; l++) {
            int s = m.stepFor(l);
            float g = m.gainDb(l, s);
            check(g <= 0f, tag + "never boosts at " + l);
            if (l > 0) {
                // The quietest step that's loud enough, and the gain makes up the difference
                check(curve[s] >= m.targetDb(l) - 0.02f, tag + "step loud enough at " + l);
                check(s == 1 || curve[s - 1] < m.targetDb(l) + 0.02f, tag + "quietest step at " + l);
                float played = curve[s] + g;
                check(Math.abs(played - m.targetDb(l)) < 0.05f || g <= -maxCut + 1e-3,
                        tag + "plays the target at " + l + " (" + played + " vs " + m.targetDb(l) + ")");
            } else {
                check(s == 0, tag + "level 0 is the lowest step");
            }
            // levelAtOrBelow is the loudest level a step can play
            int top = m.levelAtOrBelow(s);
            check(l == 0 || top >= l, tag + "levelAtOrBelow covers " + l);
        }
        // Each press moves exactly one press on the grid, up and down
        for (int l = 0; l <= total; l += per) {
            int up = m.afterPresses(l, 1);
            int down = m.afterPresses(l, -1);
            check(up == Math.min(total, l + per), tag + "press up from " + l + " -> " + up);
            check(down == Math.max(0, l - per), tag + "press down from " + l + " -> " + down);
            check(m.afterPresses(l, 3) == Math.min(total, l + 3 * per), tag + "three presses from " + l);
        }
        // Off the grid, a press moves to the next grid point in that direction
        if (per > 1) {
            int off = per + 1;
            check(m.afterPresses(off, 1) == 2 * per, tag + "off-grid up");
            check(m.afterPresses(off, -1) == per, tag + "off-grid down");
        }
        check(LevelMath.rescale(total / 2, total, total * 2 > 300 ? total : total * 2, per) % per == 0, tag + "rescale on grid");
    }

    /**
     * Carrying the sound across every change of step: with the phone applying its step on
     * time or up to three ticks late, the sound never goes above both where it started and
     * where it ends (no bump), and ends exactly where it should.
     */
    static void crossings(float[] curve) {
        LevelMath m = new LevelMath(curve, 105, 5, 0, 60f);
        for (int a = 5; a <= 105; a += 5) {
            for (int b : new int[]{a - 5, a + 5}) {
                if (b <= 0 || b > 105) continue;
                int sa = m.stepFor(a);
                int sb = m.stepFor(b);
                if (sa == sb) continue;
                for (boolean slow : new boolean[]{false, true}) {
                    LevelMath.Crossing c = LevelMath.crossing(m.gainDb(a, sa), m.gainDb(b, sb),
                            curve[sa], curve[sb], 10, 4, slow ? 2 : 0);
                    double start = m.targetDb(a);
                    double end = m.targetDb(b);
                    double ceiling = Math.max(start, end) + 0.05;
                    for (int late = 0; late <= 4; late++) {
                        double worst = -999;
                        double last = 0;
                        for (int i = 0; i < c.gainDb.length; i++) {
                            boolean landed = i >= c.stepAt + late;
                            double out = c.gainDb[i] + (landed ? curve[sb] : curve[sa]);
                            worst = Math.max(worst, out);
                            last = out;
                        }
                        check(worst <= ceiling, "crossing " + a + "->" + b + (slow ? " slow" : "")
                                + " late " + late + ": peak " + worst + " over " + ceiling);
                        if (late == 0) check(Math.abs(last - end) < 0.05, "crossing " + a + "->" + b + " ends at " + last + " not " + end);
                    }
                }
            }
        }
    }
}
