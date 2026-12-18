package com.rexy.knowme.watch;

import com.rexy.knowme.watch.GuardianRules.Motion;
import com.rexy.knowme.watch.GuardianRules.Scene;
import com.rexy.knowme.watch.GuardianRules.Wear;
import java.util.Arrays;
import java.util.Collections;

public final class GuardianRulesTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void checkMode(boolean continuous) {
        GuardianRules r = new GuardianRules();
        for (Wear wear : new Wear[] {Wear.UNKNOWN, Wear.OFF}) {
            for (Motion motion : Motion.values()) {
                for (int i = 0; i < 3; i++) {
                    check(r.evaluate(wear, motion, 110, 100, continuous, true)
                        == Scene.NONE, "wear must be confirmed");
                }
            }
        }
        check(r.evaluate(Wear.ON, Motion.UNKNOWN, 110, 100, continuous, true)
            == Scene.NONE, "missing motion data");
        check(r.evaluate(Wear.ON, Motion.STILL, 110, 100, continuous, false)
            == Scene.NONE, "disabled HR rule");
        if (continuous) {
            for (int i = 0; i < 2; i++) {
                check(r.evaluate(Wear.ON, Motion.STILL, 110, 100, true, true)
                    == Scene.NONE, "fewer than three consecutive samples");
                r.reset();
            }
            for (int i = 0; i < 2; i++) {
                check(r.evaluate(Wear.ON, Motion.STILL, 110, 100, true, true)
                    == Scene.NONE, "first two after reset");
            }
        }
        check(r.evaluate(Wear.ON, Motion.STILL, 100, 100, continuous, true)
            == Scene.SPIKE, "threshold is inclusive in both modes");
        for (int[] pair : new int[][] {{75,85}, {95,80}, {106,99}, {115,100}, {110,0}, {100,92}}) {
            check(r.evaluate(Wear.ON, Motion.ACTIVE, pair[0], 100, continuous, true)
                == Scene.NONE, "motion suppressed");
            Scene actual = r.evaluate(Wear.ON, Motion.STILL, pair[1], 100, continuous, false);
            check(actual == (pair[1] == 92 ? Scene.RECOVERY : Scene.NONE), "drop " + Arrays.toString(pair));
        }
        r.evaluate(Wear.ON, Motion.ACTIVE, 120, 100, continuous, true);
        r.evaluate(Wear.OFF, Motion.UNKNOWN, 0, 100, continuous, true);
        check(r.evaluate(Wear.ON, Motion.STILL, 80, 100, continuous, true)
            == Scene.NONE, "off-wrist breaks recovery");
        r.evaluate(Wear.ON, Motion.ACTIVE, 120, 100, continuous, true);
        r.reset();
        check(r.evaluate(Wear.ON, Motion.STILL, 80, 100, continuous, true)
            == Scene.NONE, "no delayed recovery after quiet period");
    }

    public static void main(String[] args) {
        check(NightWindow.contains(1410, 1410) && NightWindow.contains(1410, 239)
            && !NightWindow.contains(1410, 240) && !NightWindow.contains(1410, 1409), "night cutoff");
        check(!NightWindow.contains(30, 29) && NightWindow.contains(30, 30)
            && !NightWindow.contains(30, 1439), "after-midnight start");
        check(GuardianRules.median(Collections.emptyList()) == 0, "missing HR");
        check(GuardianRules.median(Arrays.asList(110, 80, 106, 90)) == 98, "even median");
        check(GuardianRules.median(Arrays.asList(103, 70, 140)) == 103, "odd median");
        check(GuardianRules.motion(2, false) == Motion.UNKNOWN, "not enough accelerometer data");
        checkMode(false);
        checkMode(true);
        System.out.println("GuardianRulesTest passed");
    }
}
