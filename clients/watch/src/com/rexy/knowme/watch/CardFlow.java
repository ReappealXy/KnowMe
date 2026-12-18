package com.rexy.knowme.watch;

/** A notification tap is already a read. Only an unattended live pop-up can become unread. */
enum CardFlow {
    LIVE, REOPENED, PREVIEW, DEMO;

    boolean preview() {
        return this == PREVIEW || this == DEMO;
    }

    boolean keepUnread() {
        return this == LIVE;
    }

    boolean quietOnSleep(boolean nightScene) {
        return nightScene && !preview();
    }

    static int phaseSeconds(int phase) {
        switch (phase) {
            case 0: return 4;
            case 1: return 3;
            case 2: return 6;
            case 3: return 2;
            default: throw new IllegalArgumentException("Unknown breathing phase");
        }
    }
}
