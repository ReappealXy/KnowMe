package com.rexy.knowme.watch;

import java.util.Collections;
import java.util.List;

/** One decision path for both a periodic median and a continuous heart rate sample. */
final class GuardianRules {
    enum Wear { UNKNOWN, OFF, ON }
    enum Motion { UNKNOWN, ACTIVE, STILL }
    enum Scene { NONE, NIGHT, SPIKE, RECOVERY }

    private int previousActiveBpm;
    private int highCount;

    static int median(List<Integer> samples) {
        if (samples.isEmpty()) return 0;
        Collections.sort(samples);
        int n = samples.size();
        return Math.round((samples.get((n - 1) / 2) + samples.get(n / 2)) / 2f);
    }

    static Motion motion(int count, boolean active) {
        if (count < 3) return Motion.UNKNOWN;
        return active ? Motion.ACTIVE : Motion.STILL;
    }

    void reset() {
        previousActiveBpm = highCount = 0;
    }

    int previousActiveBpm() { return previousActiveBpm; }

    Scene evaluate(Wear wear, Motion motion, int bpm, int threshold, boolean continuous,
                   boolean night, boolean interactive, boolean nightDue, boolean spikeEnabled) {
        if (wear != Wear.ON || (night && !interactive)) {
            reset();
            return Scene.NONE;
        }
        // A time-based reminder needs confirmed wear and an interactive screen, not a pulse.
        if (night && nightDue) {
            reset();
            return Scene.NIGHT;
        }
        if (bpm <= 0 || motion == Motion.UNKNOWN) {
            reset();
            return Scene.NONE;
        }
        int previous = previousActiveBpm;
        previousActiveBpm = motion == Motion.ACTIVE && bpm >= threshold ? bpm : 0;
        if (motion == Motion.STILL && bpm >= threshold && spikeEnabled) {
            if (++highCount >= (continuous ? 3 : 1)) {
                highCount = 0;
                return Scene.SPIKE;
            }
        } else {
            highCount = 0;
        }
        if (motion == Motion.STILL && previous >= threshold && bpm < threshold
                && previous - bpm >= 8) return Scene.RECOVERY;
        return Scene.NONE;
    }
}
