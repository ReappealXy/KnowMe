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
        assert NightWindow.nextAlarm(before, 18).equals(after.withMinute(18));
        assert NightWindow.nextAlarm(before, 1415).equals(before.plusDays(1));
        assert NightWindow.nextAlarm(before, 1416).equals(before.plusMinutes(1));
        assert NightWindow.onTime(stamp(before) + 59999, stamp(before));
        assert !NightWindow.onTime(stamp(before) - 1, stamp(before));
        assert !NightWindow.onTime(stamp(after), stamp(before));
        ZonedDateTime spring = ZonedDateTime.parse("2026-03-07T23:30:00-05:00[America/New_York]");
        assert NightWindow.nextAlarm(spring, 1410).equals(spring.plusDays(1));
        assert !QuietPeriod.valid(300, 300) && !QuietPeriod.valid(-1, 1) && !QuietPeriod.valid(0, 1440);
        java.util.List<QuietPeriod> periods = java.util.Arrays.asList(
            new QuietPeriod(1380, 420, true), new QuietPeriod(720, 840, true),
            new QuietPeriod(660, 700, false), new QuietPeriod(810, 870, true));
        for (int minute = 0; minute < 1440; minute++) {
            boolean expected = minute >= 1380 || minute < 420 || (minute >= 720 && minute < 870);
            assert QuietPeriod.any(periods, minute) == expected : minute;
        }
        System.out.println("NightWindowTest passed");
    }
}
