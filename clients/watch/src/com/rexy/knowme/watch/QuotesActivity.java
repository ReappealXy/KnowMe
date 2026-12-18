package com.rexy.knowme.watch;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** Customizable healing quotes browser with category chips, instant live preview, and watch-side composer. */
public final class QuotesActivity extends Activity {
    private AmbientBackdropView backdrop;
    private ScrollView scroll;
    private WatchChrome.CurvedScrollbarView scrollbar;
    private LinearLayout chipsRow;
    private LinearLayout listBox;
    private String filter = "all";
    private float scale;

    private final String[][] categories = {
        { "all", "全部" },
        { WatchStore.THEME_DEEP_SEA, "焦虑" },
        { WatchStore.THEME_MIDNIGHT, "熬夜" },
        { WatchStore.THEME_SUNSET, "疲惫" },
        { WatchStore.THEME_GOLD, "自定义" }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(WatchStore.THEME_DEEP_SEA, false, 66);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(px(56), px(76), px(56), px(90));

        TextView title = new TextView(this);
        title.setText("我的文案");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);
        content.addView(spacer(12));

        WatchChrome.GlassButton addBtn = new WatchChrome.GlassButton(
            this, scale, "+ 添加自定义文案", 0xff8df4d4, 0xff54d8b1, 0x66ffffff, 0xff051513, 19);
        addBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(46)));
        addBtn.setOnClickListener(v -> showAddQuoteDialog());
        content.addView(addBtn);
        content.addView(spacer(12));

        chipsRow = new LinearLayout(this);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER);
        content.addView(chipsRow);
        content.addView(spacer(12));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(listBox);

        content.addView(spacer(12));
        WatchChrome.GlassButton backBtn = new WatchChrome.GlassButton(
            this, scale, "返回设置", 0x20ffffff, 0x0affffff, 0x33ffffff, 0xffe4f5f1, 19);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(48)));
        backBtn.setOnClickListener(v -> finish());
        content.addView(backBtn);

        scroll.addView(content, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        scrollbar = new WatchChrome.CurvedScrollbarView(this, scale);
        root.addView(scrollbar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        WatchChrome.enableRotaryScroll(scroll, scrollbar);
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });

        renderChips();
        renderList();
    }

    private void renderChips() {
        chipsRow.removeAllViews();
        for (String[] cat : categories) {
            final String key = cat[0];
            boolean active = key.equals(filter);
            TextView chip = new TextView(this);
            chip.setText(cat[1]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13 * scale);
            chip.setTextColor(active ? 0xff051513 : WatchChrome.SUB);
            chip.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            chip.setPadding(px(9), px(5), px(9), px(5));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(24 * scale);
            bg.setColor(active ? WatchChrome.MINT : 0x1cffffff);
            chip.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = px(3);
            lp.rightMargin = px(3);
            chip.setOnClickListener(v -> {
                filter = key;
                WatchChrome.tickHaptic(v, false);
                renderChips();
                renderList();
            });
            chipsRow.addView(chip, lp);
        }
    }

    private void renderList() {
        listBox.removeAllViews();
        List<WatchStore.Quote> quotes = WatchStore.loadQuotes(this);
        for (WatchStore.Quote q : quotes) {
            if (!"all".equals(filter) && !filter.equals(q.theme)) continue;

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(22 * scale);
            bg.setColor(0xc8102424);
            bg.setStroke(px(1), q.custom ? 0x66e6c98a : 0x1cffffff);
            card.setBackground(bg);
            int pad = px(14);
            card.setPadding(pad, pad, pad, pad);
            card.setClickable(true);
            card.setOnClickListener(v -> CardNotifier.showCard(
                this,
                q.theme,
                (q.custom ? "自定义 · " : "知我 · ") + WatchStore.themeName(q.theme),
                q.id,
                q.text,
                q.author,
                72,
                false,
                false
            ));
            if (q.custom) {
                card.setOnLongClickListener(v -> {
                    new AlertDialog.Builder(this)
                        .setTitle("删除这条自定义文案？")
                        .setPositiveButton("删除", (d, w) -> {
                            WatchStore.deleteCustomQuote(this, q.id);
                            renderList();
                        })
                        .setNegativeButton("取消", null)
                        .show();
                    return true;
                });
            }

            TextView tv = new TextView(this);
            tv.setText(q.text.replace('\n', ' '));
            tv.setTextColor(0xfff0faf8);
            tv.setTypeface(WatchStore.resolveTypeface(this, false));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
            tv.setLineSpacing(px(4), 1f);
            card.addView(tv);

            TextView tag = new TextView(this);
            String who = q.author.isEmpty() ? "" : (q.author + " · ");
            tag.setText((q.custom ? "★ 自定义 · " : who) + WatchStore.themeName(q.theme)
                + (q.custom ? "（长按删）" : ""));
            tag.setTextColor(q.custom ? 0xffe6c98a : WatchChrome.MINT);
            tag.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13 * scale);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tp.topMargin = px(6);
            card.addView(tag, tp);

            listBox.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            listBox.addView(spacer(10));
        }
    }

    private void showAddQuoteDialog() {
        final String[] labels = { "黑金杂志（自定义）", "深海呼吸（焦虑）", "午夜月光（熬夜）", "落日暖金（疲惫）" };
        final String[] themes = {
            WatchStore.THEME_GOLD, WatchStore.THEME_DEEP_SEA,
            WatchStore.THEME_MIDNIGHT, WatchStore.THEME_SUNSET
        };
        final int[] chosen = { 0 };

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(px(18), px(12), px(18), px(8));

        EditText input = new EditText(this);
        input.setHint("语音或输入给自己的话...");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(3);
        wrap.addView(input);

        TextView themePick = new TextView(this);
        themePick.setText("绑定皮肤：" + labels[0] + "（点此换）");
        themePick.setTextColor(WatchChrome.MINT);
        themePick.setPadding(0, px(10), 0, px(4));
        themePick.setOnClickListener(v -> {
            chosen[0] = (chosen[0] + 1) % labels.length;
            themePick.setText("绑定皮肤：" + labels[chosen[0]] + "（点此换）");
        });
        wrap.addView(themePick);

        new AlertDialog.Builder(this)
            .setTitle("新增自定义文案")
            .setView(wrap)
            .setPositiveButton("保存并预览", (d, w) -> {
                String txt = input.getText().toString().trim();
                if (txt.isEmpty()) txt = "慢一点也没关系，\n此刻的你已经做得很好了。";
                WatchStore.addCustomQuote(this, themes[chosen[0]], txt);
                renderList();
                CardNotifier.showCard(this, themes[chosen[0]],
                    "自定义 · " + WatchStore.themeName(themes[chosen[0]]),
                    null, txt, "我的记录", 72, false, false);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private View spacer(int h480) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, px(h480)));
        return v;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchChrome.handleRotaryScroll(scroll, scrollbar, event)
            || super.onGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        if (scroll != null) scroll.requestFocus();
        backdrop.startMotion();
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
