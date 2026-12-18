package com.rexy.knowme.watch;

/** A daily half-open interval in local wall-clock minutes. May span midnight. */
final class QuietPeriod {
    final int start, end;
    final boolean enabled;

    QuietPeriod(int start, int end, boolean enabled) {
        if (!valid(start, end)) throw new IllegalArgumentException("Invalid quiet hours");
        this.start = start;
        this.end = end;
        this.enabled = enabled;
    }

    static boolean valid(int start, int end) {
        return start >= 0 && start < 1440 && end >= 0 && end < 1440 && start != end;
    }

    boolean contains(int minutes) {
        if (!enabled || minutes < 0 || minutes >= 1440) return false;
        return start < end ? minutes >= start && minutes < end : minutes >= start || minutes < end;
    }

    static boolean any(Iterable<QuietPeriod> periods, int minutes) {
        for (QuietPeriod period : periods) if (period.contains(minutes)) return true;
        return false;
    }
}
