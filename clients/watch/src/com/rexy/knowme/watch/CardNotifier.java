package com.rexy.knowme.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/** Posts full-screen healing cards and tailored haptic waveforms from foreground or screen-off. */
final class CardNotifier {
    static final String TAG = "KnowMeWatch";
    static final String CHANNEL_ID = "knowme_watch_card_v1";
    private static String channelId(Context ctx) {
        String style = WatchStore.hapticStyle(ctx);
        if (WatchStore.HAPTIC_DOUBLE.equals(style)) return CHANNEL_ID;
        return "knowme_watch_card_" + style;
    }
    static final int NOTIFY_ID = 4096;
    static final int DEMO_ID = 4097;
    private static final String QUIET_CHANNEL = "knowme_watch_missed_v1";

    static boolean fullScreenAllowed(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        return Build.VERSION.SDK_INT < 34 || (nm != null && nm.canUseFullScreenIntent());
    }

    static boolean canPost(Context ctx) {
        // Respect an explicit block on the legacy vibrating channel as well.
        return canPost(ctx, CHANNEL_ID) && canPost(ctx, channelId(ctx));
    }

    private static boolean canPost(Context ctx, String channelId) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                return false;
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm == null || !nm.areNotificationsEnabled()) return false;
            NotificationChannel channel = nm.getNotificationChannel(channelId);
            return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean preview(Context ctx, String theme, boolean dualMood, boolean delayed) {
        WatchStore.Quote q = WatchStore.peekQuoteForTheme(ctx, theme);
        return display(ctx, theme, WatchStore.themeName(theme), q.id, q.text, q.author,
            dualMood ? 108 : 72, dualMood, delayed ? CardFlow.DEMO : CardFlow.PREVIEW);
    }

    static boolean showCard(Context ctx, String theme, String kicker, String quoteId,
                            String quoteText, String author, int triggerBpm,
                            boolean dualMood, boolean fromBackground) {
        return display(ctx, theme, kicker, quoteId, quoteText, author, triggerBpm, dualMood,
            fromBackground ? CardFlow.LIVE : CardFlow.PREVIEW);
    }

    private static boolean display(Context ctx, String scene, String kicker, String quoteId,
                                   String quoteText, String author, int triggerBpm,
                                   boolean dualMood, CardFlow flow) {
        if (flow == CardFlow.LIVE && WatchStore.isQuiet(ctx)) return false;
        String resolvedTheme = WatchStore.resolveTheme(ctx, scene);
        if (flow.preview()) kicker = "预览 · " + kicker;
        Intent cardIntent = new Intent(ctx, CardActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(CardActivity.EXTRA_SCENE, scene)
            .putExtra(CardActivity.EXTRA_THEME, resolvedTheme)
            .putExtra(CardActivity.EXTRA_KICKER, kicker)
            .putExtra(CardActivity.EXTRA_QUOTE_ID, quoteId)
            .putExtra(CardActivity.EXTRA_QUOTE, quoteText)
            .putExtra(CardActivity.EXTRA_AUTHOR, author != null ? author : "")
            .putExtra(CardActivity.EXTRA_BPM, triggerBpm)
            .putExtra(CardActivity.EXTRA_DUAL_MOOD, dualMood)
            .putExtra(CardActivity.EXTRA_FLOW, flow.name());

        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (flow != CardFlow.PREVIEW) {
                if (nm == null || !canPost(ctx)) return false;
                String channel = channelId(ctx);
                String style = WatchStore.hapticStyle(ctx);
                NotificationChannel ch = new NotificationChannel(
                    channel, "知我 · " + WatchStore.hapticLabel(style), NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("心率与夜间定时提醒");
                // Android persists each channel's vibration settings after creation.
                if (WatchStore.HAPTIC_SILENT.equals(style)) {
                    ch.enableVibration(false);
                    ch.setSound(null, null);
                } else {
                    ch.enableVibration(true);
                    ch.setVibrationPattern(WatchStore.HAPTIC_EXHALE.equals(style)
                        ? new long[] {0, 120, 70, 90, 70, 60} : new long[] {0, 85, 85, 130});
                }
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
                if (!canPost(ctx)) return false;

                int notificationId = flow == CardFlow.DEMO ? DEMO_ID : NOTIFY_ID;
                PendingIntent fullPi = PendingIntent.getActivity(
                    ctx, notificationId, cardIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                String body = quoteText.replace('\n', ' ');
                if (author != null && !author.isEmpty()) body = body + " —— " + author;

                Notification note = new Notification.Builder(ctx, channel)
                    .setSmallIcon(R.drawable.ic_knowme_watch)
                    .setContentTitle(kicker)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setCategory(flow == CardFlow.DEMO || WatchStore.THEME_MIDNIGHT.equals(scene)
                        ? Notification.CATEGORY_ALARM : Notification.CATEGORY_REMINDER)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    // A full-screen demo may be suppressed by the OS. In that case no
                    // CardActivity runs to remove the demonstration notification.
                    .setTimeoutAfter(flow == CardFlow.DEMO
                        ? 1000L * WatchStore.cardTimeoutSeconds(ctx) : 0L)
                    .setContentIntent(flow.preview() ? fullPi : reopenIntent(ctx, cardIntent))
                    .setFullScreenIntent(fullPi, true)
                    .build();
                nm.notify(notificationId, note);
                Log.i(TAG, "posted fullScreen card theme=" + resolvedTheme + " dual=" + dualMood);
            } else {
                ctx.startActivity(cardIntent);
                playCardHaptic(ctx);
            }
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "showCard failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static PendingIntent reopenIntent(Context ctx, Intent original) {
        Intent reopen = new Intent(original).putExtra(CardActivity.EXTRA_FLOW, CardFlow.REOPENED.name());
        return PendingIntent.getActivity(ctx, 2, reopen,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Retains an unclicked card quietly in the watch status bar / notification shade. */
    static void keepInStatusBar(Context ctx, Intent original) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm == null || !canPost(ctx, QUIET_CHANNEL)) return;
            NotificationChannel ch = new NotificationChannel(
                QUIET_CHANNEL, "知我未读短句", NotificationManager.IMPORTANCE_DEFAULT);
            ch.enableVibration(false);
            ch.setSound(null, null);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);

            String quoteText = original.getStringExtra(CardActivity.EXTRA_QUOTE);
            String author = original.getStringExtra(CardActivity.EXTRA_AUTHOR);
            String kicker = original.getStringExtra(CardActivity.EXTRA_KICKER);
            String body = quoteText.replace('\n', ' ');
            if (author != null && !author.isEmpty()) body = body + " —— " + author;

            Notification note = new Notification.Builder(ctx, QUIET_CHANNEL)
                .setSmallIcon(R.drawable.ic_knowme_watch)
                .setContentTitle(kicker)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(reopenIntent(ctx, original))
                .build();
            nm.notify(NOTIFY_ID, note);
            Log.i(TAG, "retained unclicked card in status bar");
        } catch (RuntimeException ignored) {}
    }

    static void playCardHaptic(Context ctx) {
        playCardHaptic(ctx, WatchStore.hapticStyle(ctx));
    }

    static void playCardHaptic(Context ctx, String hStyle) {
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
}
