package com.rexy.knowme.watch;

import java.time.ZonedDateTime;

public final class NightWindowTest {
    private static long stamp(ZonedDateTime time) {
        return time.toInstant().toEpochMilli();
    }

    public static void main(String[] args) {
        ZonedDateTime before = ZonedDateTime.parse("2026-12-31T23:35:00+08:00[Asia/Shanghai]");
        ZonedDateTime after = before.plusMinutes(65);
        ZonedDateTime cutoff = after.withHour(4).withMinute(0);
        int start = 23 * 60 + 30;
        if (!NightWindow.sameNight(after, stamp(before)) || NightWindow.sameNight(cutoff, stamp(before))
                || NightWindow.sameNight(before.plusDays(1), stamp(before)) || NightWindow.sameNight(after, 0))
            throw new AssertionError("Only the current night is suppressed");
        if (NightWindow.quietUntil(before, start) != stamp(cutoff)
                || NightWindow.quietUntil(after, start) != stamp(cutoff)
                || NightWindow.quietUntil(cutoff.minusSeconds(1), start) != stamp(cutoff)
                || NightWindow.quietUntil(cutoff, start) != 0
                || NightWindow.quietUntil(after.withHour(14), start) != 0)
            throw new AssertionError("Night silence expires at 04:00, including reopened cards");
        if (NightWindow.quietUntil(before, 30) != 0 || NightWindow.quietUntil(after, 30) != stamp(cutoff))
            throw new AssertionError("00:30 start");
        System.out.println("NightWindowTest passed");
    }
}
