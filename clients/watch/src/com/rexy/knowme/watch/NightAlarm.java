package com.rexy.knowme.watch;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** A single wall-clock alarm, independent of guardian sampling and its notification budget. */
public final class NightAlarm extends BroadcastReceiver {
    private static final String NIGHT = "com.rexy.knowme.watch.NIGHT";
    private static final String DEMO = "com.rexy.knowme.watch.DEMO";

    static boolean exactAllowed(Context ctx) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        return am != null && (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms());
    }

    static void schedule(Context ctx) {
        long when = WatchStore.lateNightEnabled(ctx)
            ? NightWindow.nextAlarm(ZonedDateTime.now(), WatchStore.lateNightMinutes(ctx)).toInstant().toEpochMilli()
            : 0L;
        arm(ctx, NIGHT, when);
    }

    static void previewAfter15s(Context ctx) {
        arm(ctx, DEMO, System.currentTimeMillis() + 15_000L);
    }

    private static void arm(Context ctx, String action, long when) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        if (am == null) return;
        Intent intent = new Intent(ctx, NightAlarm.class).setAction(action).putExtra("due", when);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (when == 0) {
            am.cancel(pi);
            return;
        }
        if (exactAllowed(ctx)) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
                return;
            } catch (SecurityException denied) {
                Log.w(CardNotifier.TAG, "Exact alarm permission changed");
            }
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
    }

    static void warnIfMuted(Context ctx) {
        if (!WatchStore.lateNightEnabled(ctx)) return;
        String message = null;
        if (QuietPeriod.any(WatchStore.quietPeriods(ctx), WatchStore.lateNightMinutes(ctx)))
            message = "提醒时间在免打扰时段内，夜间卡片将不会弹出";
        else if (!CardNotifier.canPost(ctx)) message = "请在权限管理开启通知";
        else if (!exactAllowed(ctx)) message = "未获精确定时权限，提醒可能延迟";
        else if (!CardNotifier.fullScreenAllowed(ctx)) message = "未获全屏权限，息屏时可能只显示通知";
        if (message != null) Toast.makeText(ctx, message, Toast.LENGTH_LONG).show();
    }

    @Override public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        long due = intent.getLongExtra("due", 0L);
        if (DEMO.equals(action)) {
            if (NightWindow.onTime(System.currentTimeMillis(), due)) {
                String theme = WatchStore.appPalette(ctx).id;
                CardNotifier.preview(ctx, theme, WatchStore.THEME_DEEP_SEA.equals(theme), true);
            }
            return;
        }
        // Re-arm even after suppression, reboot, clock changes or an application update.
        schedule(ctx);
        if (!NIGHT.equals(action)) return;
        deliver(ctx, due, System.currentTimeMillis());
    }

    static void deliver(Context ctx, long due, long now) {
        if (!WatchStore.lateNightEnabled(ctx) || !NightWindow.onTime(now, due)) return;
        ZonedDateTime at = Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault());
        int minute = NightWindow.minuteOfDay(at);
        if (minute != WatchStore.lateNightMinutes(ctx) || WatchStore.alreadyFired(ctx, at)
                || QuietPeriod.any(WatchStore.quietPeriods(ctx), minute) || WatchStore.isQuiet(ctx)) return;
        String theme = WatchStore.THEME_MIDNIGHT;
        WatchStore.Quote quote = WatchStore.peekQuoteForTheme(ctx, theme);
        if (CardNotifier.showCard(ctx, theme, WatchStore.formatMinutes(minute) + " · 夜深了",
                quote.id, quote.text, quote.author, 0, false, true)) {
            WatchStore.recordNight(ctx, due);
            Log.i(CardNotifier.TAG, "night card posted for " + WatchStore.formatMinutes(minute));
        }
    }
}
