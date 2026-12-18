package com.rexy.knowme.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/** Posts full-screen healing cards and tailored haptic waveforms from foreground or screen-off. */
final class CardNotifier {
    static final String TAG = "KnowMeWatch";
    static final String CHANNEL_ID = "knowme_watch_card_v1";
    static final int NOTIFY_ID = 4096;

    static void showCard(Context ctx, String theme, String kicker, String quoteId,
                         String quoteText, String author, int triggerBpm,
                         boolean dualMood, boolean fromBackground) {
        String resolvedTheme = WatchStore.resolveTheme(ctx, theme);
        Intent cardIntent = new Intent(ctx, CardActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(CardActivity.EXTRA_THEME, resolvedTheme)
            .putExtra(CardActivity.EXTRA_KICKER, kicker)
            .putExtra(CardActivity.EXTRA_QUOTE_ID, quoteId)
            .putExtra(CardActivity.EXTRA_QUOTE, quoteText)
            .putExtra(CardActivity.EXTRA_AUTHOR, author != null ? author : "")
            .putExtra(CardActivity.EXTRA_BPM, triggerBpm)
            .putExtra(CardActivity.EXTRA_DUAL_MOOD, dualMood)
            .putExtra(CardActivity.EXTRA_FROM_BG, fromBackground);

        // Always post to status bar when triggered in background (or timeout-retained preview)
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null && fromBackground) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "知我治愈卡片", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("心率与深夜场景触发的全屏治愈短句卡片");
                String hStyle = WatchStore.hapticStyle(ctx);
                if (!WatchStore.HAPTIC_SILENT.equals(hStyle)) {
                    ch.enableVibration(true);
                    ch.setVibrationPattern(vibrationTimings(hStyle));
                } else {
                    ch.enableVibration(false);
                }
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);

                PendingIntent fullPi = PendingIntent.getActivity(
                    ctx, 1, cardIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                String body = quoteText.replace('\n', ' ');
                if (author != null && !author.isEmpty()) body = body + " —— " + author;

                Notification note = new Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_knowme_watch)
                    .setContentTitle(kicker)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(fullPi)
                    .setFullScreenIntent(fullPi, true)
                    .build();
                nm.notify(NOTIFY_ID, note);
                Log.i(TAG, "posted fullScreen card theme=" + resolvedTheme + " dual=" + dualMood);
            } else {
                ctx.startActivity(cardIntent);
            }
            playCardHaptic(ctx);
        } catch (RuntimeException e) {
            Log.w(TAG, "showCard failed: " + e.getClass().getSimpleName());
        }
    }

    /** Retains an unclicked card quietly in the watch status bar / notification shade. */
    static void keepInStatusBar(Context ctx, String theme, String kicker, String quoteId,
                                String quoteText, String author, int triggerBpm, boolean dualMood) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm == null) return;
            String quietChannel = "knowme_watch_missed_v1";
            NotificationChannel ch = new NotificationChannel(
                quietChannel, "知我未读短句", NotificationManager.IMPORTANCE_DEFAULT);
            ch.enableVibration(false);
            ch.setSound(null, null);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);

            Intent reopen = new Intent(ctx, CardActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(CardActivity.EXTRA_THEME, theme)
                .putExtra(CardActivity.EXTRA_KICKER, kicker)
                .putExtra(CardActivity.EXTRA_QUOTE_ID, quoteId)
                .putExtra(CardActivity.EXTRA_QUOTE, quoteText)
                .putExtra(CardActivity.EXTRA_AUTHOR, author != null ? author : "")
                .putExtra(CardActivity.EXTRA_BPM, triggerBpm)
                .putExtra(CardActivity.EXTRA_DUAL_MOOD, dualMood)
                .putExtra(CardActivity.EXTRA_FROM_BG, false);

            PendingIntent pi = PendingIntent.getActivity(
                ctx, 2, reopen, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            String body = quoteText.replace('\n', ' ');
            if (author != null && !author.isEmpty()) body = body + " —— " + author;

            Notification note = new Notification.Builder(ctx, quietChannel)
                .setSmallIcon(R.drawable.ic_knowme_watch)
                .setContentTitle(kicker)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
            nm.notify(NOTIFY_ID, note);
            Log.i(TAG, "retained unclicked card in status bar");
        } catch (RuntimeException ignored) {}
    }

    static void playCardHaptic(Context ctx) {
        String hStyle = WatchStore.hapticStyle(ctx);
        if (WatchStore.HAPTIC_SILENT.equals(hStyle)) return;
        try {
            Vibrator vib = ctx.getSystemService(Vibrator.class);
            if (vib == null || !vib.hasVibrator()) return;
            if (WatchStore.HAPTIC_EXHALE.equals(hStyle)) {
                vib.vibrate(VibrationEffect.createWaveform(
                    new long[] { 0, 120, 70, 90, 70, 60 },
                    new int[] { 0, 180, 0, 110, 0, 55 },
                    -1));
            } else {
                vib.vibrate(VibrationEffect.createWaveform(
                    new long[] { 0, 85, 85, 130 },
                    new int[] { 0, 150, 0, 200 },
                    -1));
            }
        } catch (RuntimeException ignored) {}
    }

    private static long[] vibrationTimings(String style) {
        if (WatchStore.HAPTIC_EXHALE.equals(style)) {
            return new long[] { 0, 120, 70, 90, 70, 60 };
        }
        return new long[] { 0, 85, 85, 130 };
    }
}
