package com.rexy.knowme.watch;

public final class CardFlowTest {
    public static void main(String[] args) {
        for (CardFlow flow : CardFlow.values()) {
            boolean real = flow == CardFlow.LIVE || flow == CardFlow.REOPENED;
            if (flow.preview() == real) throw new AssertionError("origin " + flow);
            if (flow.keepUnread() != (flow == CardFlow.LIVE)) throw new AssertionError("retain " + flow);
            if (flow.quietOnSleep(false) || flow.quietOnSleep(true) != real)
                throw new AssertionError("sleep " + flow);
        }
        int[] phases = {4, 3, 6, 2};
        int total = 0;
        for (int i = 0; i < phases.length; i++) {
            int seconds = CardFlow.phaseSeconds(i);
            if (seconds != phases[i]) throw new AssertionError("phase " + i);
            total += seconds;
        }
        if (total != 15) throw new AssertionError("duration " + total);
        System.out.println("CardFlowTest passed");
    }
}
