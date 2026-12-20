package com.rexy.knowme.watch;

import android.app.Activity;
import android.Manifest;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Toast;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A read-only settings list. Each editor commits only on an explicit save. */
public final class SettingsActivity extends Activity {
    private WatchPalette palette;
    private AmbientBackdropView backdrop;
    private ScrollView scroll;
    private WatchChrome.CurvedScrollbarView scrollbar;
    private LinearLayout content;
    private float scale;
    private String page;
    private String draft;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        page = getIntent().getStringExtra("page");
        if ("haptic".equals(page)) draft = WatchStore.hapticStyle(this);
        if ("crown".equals(page)) draft = String.valueOf(WatchStore.crownHapticEnabled(this));
        if ("spike".equals(page)) draft = String.valueOf(WatchStore.anxietyEnabled(this));
        if ("anime_boot".equals(page)) draft = String.valueOf(WatchStore.launchAnimeFaceFirst(this));
    }

    @Override protected void onResume() {
        super.onResume();
        buildPage();
    }

    private void buildPage() {
        int y = scroll == null ? 0 : scroll.getScrollY();
        if (backdrop != null) backdrop.stopMotion();
        palette = WatchStore.appPalette(this);
        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(palette.id, false, 64);
        root.addView(backdrop);
        scroll = new WatchChrome.RoundList(this, scale);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        if ("permissions".equals(page)) permissions();
        else if ("style".equals(page)) appearance();
        else if (draft != null) choices();
        else hub();
        WatchChrome.attachRoundList(root, scroll, content, scale);
        scrollbar = new WatchChrome.CurvedScrollbarView(this, scale);
        root.addView(scrollbar);
        WatchChrome.enableRotaryScroll(scroll, scrollbar);
        setContentView(root);
        ScrollView list = scroll;
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
            list.scrollTo(0, y);
        });
        backdrop.startMotion();
    }

    private void hub() {
        title("知我设置");
        row("双马尾动态表盘", "30fps 眨眼动画 · 旋表冠切黑白", () ->
            startActivity(new Intent(this, AnimeFaceActivity.class)));
        row("启动直达表盘", WatchStore.launchAnimeFaceFirst(this) ? "已开启" : "已关闭", () -> open("anime_boot"));
        row("主题与字体", WatchStore.themeName(WatchStore.preferredTheme(this)) + " · "
            + WatchStore.fontName(WatchStore.fontStyle(this)), () -> open("style"));
        row("我的文案库", "查看与管理文案", () -> startActivity(new Intent(this, QuotesActivity.class)));
        row("立即预览卡片", "体验当前主题", () -> {
            String theme = WatchStore.appPalette(this).id;
            CardNotifier.preview(this, theme, WatchStore.THEME_DEEP_SEA.equals(theme), false);
        });
        row("心率触发阈值", WatchStore.hrThreshold(this) + " bpm", () -> edit("threshold"));
        row("卡片停留时长", WatchStore.cardTimeoutLabel(WatchStore.cardTimeoutSeconds(this)), () -> edit("timeout"));
        row("守护检测频率", WatchStore.guardModeLabel(this), () -> edit("interval"));
        row("夜间定时提醒", WatchStore.lateNightEnabled(this)
            ? "每晚 " + WatchStore.formatMinutes(WatchStore.lateNightMinutes(this)) : "已关闭", () -> edit("night"));
        row("免打扰时间段", quietLabel(), () -> startActivity(new Intent(this, QuietActivity.class)));
        row("提醒冷却时间", WatchStore.cooldownMinutes(this) == 0 ? "不设间隔"
            : WatchStore.cooldownMinutes(this) + " 分钟", () -> edit("cooldown"));
        row("每日提醒上限", "心率卡片 " + WatchStore.dailyLimit(this) + " 次", () -> edit("limit"));
        row("静坐心率异动", WatchStore.anxietyEnabled(this) ? "已开启" : "已关闭", () -> open("spike"));
        row("震动方式", WatchStore.hapticLabel(WatchStore.hapticStyle(this)), () -> open("haptic"));
        row("表冠刻度震感", WatchStore.crownHapticEnabled(this) ? "跟随系统" : "已关闭", () -> open("crown"));
        row("权限管理", bodyAllowed() && CardNotifier.canPost(this) && NightAlarm.exactAllowed(this)
            && CardNotifier.fullScreenAllowed(this) ? "已授权" : "部分权限未开启", () -> open("permissions"));
        button("返回首页", this::finish);
    }

    private String quietLabel() {
        int count = 0;
        String first = "未开启";
        for (QuietPeriod p : WatchStore.quietPeriods(this)) {
            if (p.enabled && ++count == 1) {
                first = WatchStore.formatMinutes(p.start) + (p.start > p.end ? " — 次日 " : " — ")
                    + WatchStore.formatMinutes(p.end);
            }
        }
        return count < 2 ? first : first + " 等 " + count + " 段";
    }

    private void edit(String key) {
        startActivity(new Intent(this, SettingEditorActivity.class).putExtra("key", key));
    }

    private void open(String key) {
        startActivity(new Intent(this, SettingsActivity.class).putExtra("page", key));
    }

    private void appearance() {
        title("主题与字体");
        row("全局主题", WatchStore.themeName(WatchStore.preferredTheme(this)), () ->
            startActivity(new Intent(this, StyleActivity.class)));
        row("卡片字体", WatchStore.fontName(WatchStore.fontStyle(this)), () ->
            startActivity(new Intent(this, StyleActivity.class).putExtra("font", true)));
        button("返回设置", this::finish);
    }

    private void choices() {
        if ("haptic".equals(page)) {
            title("震动方式");
            option(WatchStore.HAPTIC_DOUBLE, "轻拍两下", "点按体验");
            option(WatchStore.HAPTIC_EXHALE, "呼气渐弱", "点按体验");
            option(WatchStore.HAPTIC_SILENT, "仅亮屏不震", "关闭卡片震动");
        } else if ("spike".equals(page)) {
            title("静坐心率异动");
            option("true", "开启", "静坐时达到阈值提醒");
            option("false", "关闭", "保留心率回落提醒");
        } else if ("anime_boot".equals(page)) {
            title("启动直达表盘");
            option("true", "开启", "打开知我直接进入双马尾动态表盘");
            option("false", "关闭", "打开知我先进入守护首页");
        } else {
            title("表冠刻度震感");
            option("true", "跟随系统", "转动表冠时使用系统触感");
            option("false", "关闭", "转动表冠时不反馈");
        }
        button("保存设置", () -> {
            if ("haptic".equals(page)) WatchStore.setHapticStyle(this, draft);
            else if ("spike".equals(page)) WatchStore.setAnxietyEnabled(this, Boolean.parseBoolean(draft));
            else if ("anime_boot".equals(page)) WatchStore.setLaunchAnimeFaceFirst(this, Boolean.parseBoolean(draft));
            else WatchStore.setCrownHapticEnabled(this, Boolean.parseBoolean(draft));
            finish();
        });
    }

    private void option(String value, String label, String subtitle) {
        row((value.equals(draft) ? "✓  " : "○  ") + label, subtitle, () -> {
            draft = value;
            if ("haptic".equals(page)) CardNotifier.playCardHaptic(this, value);
            buildPage();
        });
    }

    private boolean bodyAllowed() {
        return checkSelfPermission(Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED;
    }

    private void permissions() {
        title("权限管理");
        row("卡片通知", status(CardNotifier.canPost(this)), () -> {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 21);
            } else systemPage(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        });
        row("精确定时", status(NightAlarm.exactAllowed(this)), () ->
            systemPage(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM));
        row("息屏全屏提醒", status(CardNotifier.fullScreenAllowed(this)), () ->
            systemPage(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT));
        row("身体传感器", status(bodyAllowed()), () -> {
            if (!bodyAllowed()) requestPermissions(new String[] {Manifest.permission.BODY_SENSORS}, 22);
            else systemPage(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        });
        row("息屏弹卡体验", "15 秒后测试，请盖屏", () -> {
            if (!CardNotifier.canPost(this)) {
                Toast.makeText(this, "请先开启通知", Toast.LENGTH_SHORT).show();
                return;
            }
            NightAlarm.previewAfter15s(this);
            Toast.makeText(this, "请盖屏，15 秒后提醒", Toast.LENGTH_SHORT).show();
            moveTaskToBack(true);
        });
        button("返回设置", this::finish);
    }

    private String status(boolean allowed) { return allowed ? "已授权" : "未开启"; }

    private void systemPage(String action) {
        Intent settings = new Intent(action);
        if (Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(action))
            settings.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        else settings.setData(Uri.parse("package:" + getPackageName()));
        try {
            startActivity(settings);
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "手表系统未提供此设置入口", Toast.LENGTH_SHORT).show();
        }
    }

    private void title(String label) {
        TextView title = text(label, 24, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        content.addView(title, -2, px(44));
    }

    private void row(String label, String detail, Runnable action) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(px(24), px(10), px(24), px(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(25));
        bg.setColor(palette.panel());
        bg.setStroke(px(1), palette.tint(0x35));
        card.setBackground(bg);
        TextView heading = text(label + (draft == null ? "  ›" : ""), 23, Color.WHITE);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(heading);
        card.addView(text(detail, 18, palette.accent));
        card.setOnClickListener(v -> {
            if (!"haptic".equals(page)) WatchChrome.tickHaptic(v, false);
            action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, px(84));
        lp.bottomMargin = px(10);
        content.addView(card, lp);
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private void button(String label, Runnable action) {
        WatchChrome.GlassButton button = new WatchChrome.GlassButton(this, scale, label,
            palette.light, palette.strong, 0x66ffffff, palette.surface, 22);
        button.setOnClickListener(v -> action.run());
        content.addView(button, px(192), px(60));
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchChrome.handleRotaryScroll(scroll, scrollbar, event) || super.onGenericMotionEvent(event);
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int n) { return Math.round(n * scale); }
}
