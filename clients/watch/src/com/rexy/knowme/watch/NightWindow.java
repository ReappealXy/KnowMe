package com.rexy.knowme.watch;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/** The two sides of midnight share the same local 04:00 cutoff. */
final class NightWindow {
    private static final int END_MINUTES = 4 * 60;

    static boolean contains(int startMinutes, int nowMinutes) {
        return startMinutes > END_MINUTES ? nowMinutes >= startMinutes || nowMinutes < END_MINUTES
                                          : nowMinutes >= startMinutes && nowMinutes < END_MINUTES;
    }

    static long quietUntil(ZonedDateTime now, int startMinutes) {
        int minutes = now.getHour() * 60 + now.getMinute();
        // A notification can be reopened much later, even the following afternoon.
        if (!contains(startMinutes, minutes)) return 0L;
        return now.toLocalDate().plusDays(minutes < END_MINUTES ? 0 : 1)
            .atTime(LocalTime.of(END_MINUTES / 60, 0)).atZone(now.getZone())
            .toInstant().toEpochMilli();
    }

    static boolean sameNight(ZonedDateTime now, long lastTriggerMs) {
        if (lastTriggerMs <= 0L) return false;
        ZonedDateTime last = Instant.ofEpochMilli(lastTriggerMs).atZone(now.getZone());
        return now.toLocalDateTime().minusMinutes(END_MINUTES).toLocalDate()
            .equals(last.toLocalDateTime().minusMinutes(END_MINUTES).toLocalDate());
    }
}
