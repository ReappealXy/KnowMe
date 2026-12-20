package com.rexy.knowme.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Local settings, trigger stats, card stay timeout, and curated/custom quote library.
 * Never persists raw biometric HR series or uploads anything in v1.0.x.
 */
final class WatchStore {
    static final String THEME_AUTO = "auto";
    static final String THEME_DEEP_SEA = "deep-sea";
    static final String THEME_MIDNIGHT = "midnight";
    static final String THEME_SUNSET = "sunset";
    static final String THEME_GOLD = "gold-editorial";

    static final String FONT_SERIF = "serif";
    static final String FONT_ROUND = "round";
    static final String FONT_SANS = "sans";

    static final String HAPTIC_DOUBLE = "double";
    static final String HAPTIC_EXHALE = "exhale";
    static final String HAPTIC_SILENT = "silent";

    static final String MODE_BALANCED = "balanced";
    static final String MODE_SAVER = "saver";
    static final String MODE_SENSITIVE = "sensitive";

    private static final String PREFS = "knowme_watch_v1";

    static final class Quote {
        final String id;
        final String theme;
        final String text;
        final String author;
        final boolean custom;
        boolean favorite;

        Quote(String id, String theme, String text, String author, boolean custom, boolean favorite) {
            this.id = id;
            this.theme = theme;
            this.text = text;
            this.author = author != null ? author : "";
            this.custom = custom;
            this.favorite = favorite;
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isGuardianEnabled(Context ctx) {
        return sp(ctx).getBoolean("guardian_enabled", false);
    }
    static void setGuardianEnabled(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean("guardian_enabled", v).apply();
    }

    static int hrThreshold(Context ctx) {
        return sp(ctx).getInt("hr_threshold", 100);
    }
    static void setHrThreshold(Context ctx, int bpm) {
        int clamped = Math.max(75, Math.min(140, bpm));
        sp(ctx).edit().putInt("hr_threshold", clamped).apply();
    }

    /** Auto-dismiss timeout in seconds when user does not tap the card. Default 10s; 0 = manual only. */
    static int cardTimeoutSeconds(Context ctx) {
        return sp(ctx).getInt("card_timeout_sec", 10);
    }
    static void setCardTimeoutSeconds(Context ctx, int seconds) {
        sp(ctx).edit().putInt("card_timeout_sec", Math.max(0, seconds)).apply();
    }
    static String cardTimeoutLabel(int seconds) {
        if (seconds <= 0) return "手动关闭";
        if (seconds < 60) return seconds + " 秒";
        return seconds / 60 + " 分" + (seconds % 60 == 0 ? "" : " " + seconds % 60 + " 秒");
    }

    static String guardMode(Context ctx) {
        return sp(ctx).getString("guard_mode", MODE_BALANCED);
    }
    static void setGuardInterval(Context ctx, int minutes, boolean continuous) {
        sp(ctx).edit().putInt("guard_interval", minutes)
            .putString("guard_mode", continuous ? MODE_SENSITIVE : MODE_BALANCED).apply();
    }
    static String guardModeLabel(Context ctx) {
        return MODE_SENSITIVE.equals(guardMode(ctx)) ? "全时敏锐" : "每 " + guardIntervalMinutes(ctx) + " 分钟";
    }
    static int guardIntervalMinutes(Context ctx) {
        return sp(ctx).getInt("guard_interval", MODE_SAVER.equals(guardMode(ctx)) ? 10 : 3);
    }

    static boolean anxietyEnabled(Context ctx) {
        return sp(ctx).getBoolean("anxiety_on", true);
    }
    static void setAnxietyEnabled(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean("anxiety_on", v).apply();
    }

    static boolean lateNightEnabled(Context ctx) {
        return sp(ctx).getBoolean("late_night_on", true);
    }
    static void setNight(Context ctx, int mins, boolean enabled) {
        sp(ctx).edit().putBoolean("late_night_on", enabled).putInt("late_night_min", mins).apply();
        NightAlarm.schedule(ctx);
    }

    static int lateNightMinutes(Context ctx) {
        return sp(ctx).getInt("late_night_min", 23 * 60 + 30);
    }
    static String formatMinutes(int mins) {
        int h = (mins / 60) % 24;
        int m = mins % 60;
        return String.format(Locale.US, "%02d:%02d", h, m);
    }

    static int cooldownMinutes(Context ctx) {
        return sp(ctx).getInt("cooldown_min", 60);
    }
    static void setCooldownMinutes(Context ctx, int mins) {
        sp(ctx).edit().putInt("cooldown_min", mins).apply();
    }

    static int dailyLimit(Context ctx) {
        return sp(ctx).getInt("daily_limit", 4);
    }
    static void setDailyLimit(Context ctx, int limit) {
        sp(ctx).edit().putInt("daily_limit", limit).apply();
    }

    static String preferredTheme(Context ctx) {
        return sp(ctx).getString("preferred_theme", THEME_AUTO);
    }
    static void setPreferredTheme(Context ctx, String theme) {
        sp(ctx).edit().putString("preferred_theme", theme).apply();
    }
    static String resolveTheme(Context ctx, String sceneTheme) {
        String pref = preferredTheme(ctx);
        return THEME_AUTO.equals(pref) ? sceneTheme : pref;
    }

    static WatchPalette appPalette(Context ctx) {
        return WatchPalette.forTheme(resolveTheme(ctx, THEME_DEEP_SEA));
    }

    static String fontStyle(Context ctx) {
        return sp(ctx).getString("font_style", FONT_SERIF);
    }
    static void setFontStyle(Context ctx, String style) {
        sp(ctx).edit().putString("font_style", style).apply();
    }
    static String fontName(String font) {
        if (FONT_SERIF.equals(font)) return "人文宋体";
        if (FONT_ROUND.equals(font)) return "温润圆体";
        return "极简黑体";
    }
    static Typeface resolveTypeface(Context ctx, boolean bold) {
        return resolveTypeface(fontStyle(ctx), bold);
    }
    static Typeface resolveTypeface(String f, boolean bold) {
        int weight = bold ? Typeface.BOLD : Typeface.NORMAL;
        if (FONT_SERIF.equals(f)) return Typeface.create(Typeface.SERIF, weight);
        if (FONT_ROUND.equals(f)) return Typeface.create("sans-serif-medium", Typeface.NORMAL);
        return Typeface.create(Typeface.SANS_SERIF, weight);
    }

    static String hapticStyle(Context ctx) {
        return sp(ctx).getString("haptic_style", HAPTIC_DOUBLE);
    }
    static void setHapticStyle(Context ctx, String style) {
        sp(ctx).edit().putString("haptic_style", style).apply();
    }
    static String hapticLabel(String style) {
        if (HAPTIC_EXHALE.equals(style)) return "呼气渐弱";
        if (HAPTIC_SILENT.equals(style)) return "仅亮屏不震";
        return "轻拍两下";
    }

    static boolean crownHapticEnabled(Context ctx) {
        return sp(ctx).getBoolean("crown_haptic", true);
    }
    static void setCrownHapticEnabled(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean("crown_haptic", v).apply();
    }

    static boolean animeFaceDark(Context ctx) {
        return sp(ctx).getBoolean("anime_face_dark", false);
    }
    static void setAnimeFaceDark(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean("anime_face_dark", v).apply();
    }

    static boolean launchAnimeFaceFirst(Context ctx) {
        return sp(ctx).getBoolean("launch_anime_first", false);
    }
    static void setLaunchAnimeFaceFirst(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean("launch_anime_first", v).apply();
    }

    static int lastBpm(Context ctx) {
        return sp(ctx).getInt("last_bpm", 0);
    }
    static String lastMotionLabel(Context ctx) {
        return sp(ctx).getString("last_motion", "等待首次抽检");
    }
    static void saveLastCheck(Context ctx, int bpm, String motionLabel) {
        sp(ctx).edit()
            .putInt("last_bpm", bpm)
            .putString("last_motion", motionLabel)
            .putLong("last_check_ms", System.currentTimeMillis())
            .apply();
    }

    static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    static int todayPushCount(Context ctx) {
        SharedPreferences p = sp(ctx);
        if (!todayKey().equals(p.getString("push_day", ""))) return 0;
        int count = p.getInt("push_count", 0);
        // v1.0.5 charged its one nighttime pop-up against the heart-rate quota.
        if (count > 0 && !p.getBoolean("counts_separate", false)) {
            long prior = p.getLong("last_trigger_late_night", 0L);
            if (prior > 0 && Instant.ofEpochMilli(prior).atZone(ZoneId.systemDefault())
                    .toLocalDate().equals(LocalDate.now())) count--;
        }
        return count;
    }

    static boolean canTrigger(Context ctx, String sceneKey) {
        if (isQuiet(ctx)) return false;
        SharedPreferences p = sp(ctx);
        if (todayPushCount(ctx) >= dailyLimit(ctx)) return false;
        long lastMs = p.getLong("last_trigger_" + sceneKey, 0L);
        long cooldownMs = cooldownMinutes(ctx) * 60_000L;
        return (System.currentTimeMillis() - lastMs) >= cooldownMs;
    }

    static void recordTrigger(Context ctx, String sceneKey, String theme) {
        SharedPreferences p = sp(ctx);
        String today = todayKey();
        int count = todayPushCount(ctx);
        p.edit()
            .putInt("cursor_" + theme, nextCursor(p, theme))
            .putString("push_day", today)
            .putBoolean("counts_separate", true)
            .putInt("push_count", count + 1)
            .putLong("last_trigger_" + sceneKey, System.currentTimeMillis())
            .apply();
    }

    static List<QuietPeriod> quietPeriods(Context ctx) {
        List<QuietPeriod> periods = new ArrayList<>();
        try {
            JSONArray data = new JSONArray(sp(ctx).getString("quiet_periods", "[]"));
            for (int i = 0; i < data.length(); i++) {
                JSONArray item = data.optJSONArray(i);
                if (item == null) continue;
                int start = item.optInt(0, -1), end = item.optInt(1, -1);
                if (QuietPeriod.valid(start, end)) {
                    periods.add(new QuietPeriod(start, end, item.optBoolean(2, false)));
                }
            }
        } catch (JSONException ignored) {}
        return periods;
    }

    static void setQuietPeriods(Context ctx, List<QuietPeriod> periods) {
        JSONArray data = new JSONArray();
        for (QuietPeriod p : periods) data.put(new JSONArray().put(p.start).put(p.end).put(p.enabled));
        sp(ctx).edit().putString("quiet_periods", data.toString()).apply();
    }

    static boolean isQuiet(Context ctx) {
        return System.currentTimeMillis() < sp(ctx).getLong("quiet_until_ms", 0L)
            || QuietPeriod.any(quietPeriods(ctx), NightWindow.minuteOfDay(ZonedDateTime.now()));
    }

    static void recordNight(Context ctx, long scheduledMs) {
        SharedPreferences p = sp(ctx);
        p.edit().putLong("last_trigger_late_night", scheduledMs)
            .putInt("push_count", todayPushCount(ctx))
            .putString("push_day", todayKey())
            .putBoolean("counts_separate", true)
            .putInt("cursor_" + THEME_MIDNIGHT, nextCursor(p, THEME_MIDNIGHT)).apply();
    }

    static void quietForNight(Context ctx) {
        long until = NightWindow.quietUntil(ZonedDateTime.now(), lateNightMinutes(ctx));
        if (until > 0L) sp(ctx).edit().putLong("quiet_until_ms", until).apply();
    }

    static boolean alreadyFired(Context ctx, ZonedDateTime scheduled) {
        // v1.0.1 also recorded this timestamp, so no data migration is necessary.
        return NightWindow.sameNight(scheduled, sp(ctx).getLong("last_trigger_late_night", 0L));
    }

    static List<Quote> loadQuotes(Context ctx) {
        List<Quote> list = new ArrayList<>();
        String raw = sp(ctx).getString("custom_quotes_json", null);
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    list.add(new Quote(
                        o.optString("id", "c" + i),
                        o.optString("theme", THEME_GOLD),
                        o.optString("text", ""),
                        o.optString("author", "我的记录"),
                        true,
                        o.optBoolean("fav", false)
                    ));
                }
            } catch (JSONException ignored) {}
        }
        String favIds = sp(ctx).getString("fav_ids", "");
        for (Quote q : builtInQuotes()) {
            q.favorite = favIds.contains("|" + q.id + "|");
            list.add(q);
        }
        return list;
    }

    static boolean addCustomQuote(Context ctx, String theme, String text) {
        if (text == null || text.trim().isEmpty()) return false;
        try {
            JSONArray arr = new JSONArray(sp(ctx).getString("custom_quotes_json", "[]"));
            JSONArray next = new JSONArray();
            JSONObject obj = new JSONObject();
            obj.put("id", "c_" + java.util.UUID.randomUUID());
            obj.put("theme", theme);
            obj.put("text", text.trim());
            obj.put("author", "我的记录");
            obj.put("fav", true);
            next.put(obj);
            for (int i = 0; i < arr.length(); i++) {
                next.put(arr.get(i));
            }
            return sp(ctx).edit().putString("custom_quotes_json", next.toString()).commit();
        } catch (JSONException e) {
            // Keep the original library if parsing fails.
            return false;
        }
    }

    static void deleteCustomQuote(Context ctx, String id) {
        try {
            JSONArray arr = new JSONArray(sp(ctx).getString("custom_quotes_json", "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!id.equals(o.optString("id"))) next.put(o);
            }
            sp(ctx).edit().putString("custom_quotes_json", next.toString()).apply();
        } catch (JSONException ignored) {}
    }

    static boolean toggleFavorite(Context ctx, String id) {
        String favs = sp(ctx).getString("fav_ids", "");
        String token = "|" + id + "|";
        boolean nowFav;
        if (favs.contains(token)) {
            favs = favs.replace(token, "");
            nowFav = false;
        } else {
            favs = favs + token;
            nowFav = true;
        }
        sp(ctx).edit().putString("fav_ids", favs).apply();
        return nowFav;
    }

    static Quote pickQuoteForTheme(Context ctx, String theme) {
        return selectQuote(ctx, theme, true);
    }

    static Quote peekQuoteForTheme(Context ctx, String theme) {
        return selectQuote(ctx, theme, false);
    }

    private static Quote selectQuote(Context ctx, String theme, boolean advance) {
        List<Quote> all = loadQuotes(ctx);
        List<Quote> matched = new ArrayList<>();
        for (Quote q : all) {
            if (theme.equals(q.theme)) matched.add(q);
        }
        if (matched.isEmpty()) matched = all;
        int idx = sp(ctx).getInt("cursor_" + theme, 0);
        Quote picked = matched.get(Math.floorMod(idx, matched.size()));
        if (advance) sp(ctx).edit().putInt("cursor_" + theme, nextCursor(sp(ctx), theme)).apply();
        return picked;
    }

    private static int nextCursor(SharedPreferences prefs, String theme) {
        int current = prefs.getInt("cursor_" + theme, 0);
        return current == Integer.MAX_VALUE ? 0 : current + 1;
    }

    static String themeName(String theme) {
        if (THEME_DEEP_SEA.equals(theme)) return "深海呼吸";
        if (THEME_MIDNIGHT.equals(theme)) return "午夜月光";
        if (THEME_SUNSET.equals(theme)) return "落日暖金";
        if (THEME_GOLD.equals(theme)) return "黑金杂志";
        return "按场景自动";
    }

    private static List<Quote> builtInQuotes() {
        List<Quote> list = new ArrayList<>();
        // 1) Deep Sea: resting HR spike / holding on
        list.add(new Quote("b1", THEME_DEEP_SEA,
            "如果你掉进了黑暗里，\n你能做的，不过是静心等待，\n直到你的双眼适应黑暗。", "村上春树", false, false));
        list.add(new Quote("b2", THEME_DEEP_SEA,
            "不管全世界怎么说，\n我都认为自己的感受才是正确的，\n绝不打乱自己的节奏。", "村上春树", false, false));
        list.add(new Quote("b3", THEME_DEEP_SEA,
            "自由不是选择做什么，\n而是拒绝成为\n被期待的任何人。", "加缪", false, false));
        list.add(new Quote("b4", THEME_DEEP_SEA,
            "左右苍茫时，\n总也得有条路走。", "史铁生", false, false));

        // 2) Midnight: late night still awake
        list.add(new Quote("b5", THEME_MIDNIGHT,
            "白天属于世界，疲于奔命；\n黑夜属于自己，辗转反侧。", "深夜摘抄", false, false));
        list.add(new Quote("b6", THEME_MIDNIGHT,
            "哪里会有人喜欢孤独，\n不过是不喜欢失望罢了。", "村上春树", false, false));
        list.add(new Quote("b7", THEME_MIDNIGHT,
            "过去都是假的，\n回忆是一条没有归途的路。", "马尔克斯", false, false));
        list.add(new Quote("b8", THEME_MIDNIGHT,
            "后来连崩溃都要挑时间了，\n怕吵到别人，\n也怕显得自己太脆弱。", "深夜摘抄", false, false));

        // 3) Sunset: post-activity calm down
        list.add(new Quote("b9", THEME_SUNSET,
            "一个人能平静地\n过完这一生，\n就已经是很了不起了。", "余华", false, false));
        list.add(new Quote("b10", THEME_SUNSET,
            "生活的最佳状态，\n是冷冷清清地\n风风火火。", "木心", false, false));
        list.add(new Quote("b11", THEME_SUNSET,
            "人的故乡，不止于一块土地，\n而是一种辽阔无比的心情。", "史铁生", false, false));

        // 4) Gold Editorial: joy, courage, clarity
        list.add(new Quote("b12", THEME_GOLD,
            "岁月不饶人，\n我亦未曾饶过岁月。", "木心", false, false));
        list.add(new Quote("b13", THEME_GOLD,
            "所谓无底深渊，\n下去，也是前程万里。", "木心", false, false));
        list.add(new Quote("b14", THEME_GOLD,
            "美好的事物\n从不寻求关注。", "《白日梦想家》", false, false));
        list.add(new Quote("b15", THEME_GOLD,
            "只有一种清醒，\n那就是想获得幸福的清醒。", "加缪", false, false));
        list.add(new Quote("b16", THEME_GOLD,
            "你必须按所想去生活，\n否则你只能按生活去想。", "王小波", false, false));
        return list;
    }
}
