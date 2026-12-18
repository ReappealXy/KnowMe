package com.rexy.knowme.watch;

import android.app.Activity;
import android.app.Dialog;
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
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** Customizable healing quotes browser with category chips, instant live preview, and watch-side composer. */
public final class QuotesActivity extends Activity {
    private WatchPalette palette;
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
        palette = WatchStore.appPalette(this);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(palette.id, false, 66);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        scroll = new WatchChrome.RoundList(this, scale);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("我的文案");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title, -2, -2);
        content.addView(spacer(12));

        WatchChrome.GlassButton addBtn = new WatchChrome.GlassButton(
            this, scale, "+ 添加自定义文案", palette.light, palette.strong, 0x66ffffff, palette.surface, 19);
        addBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(46)));
        addBtn.setOnClickListener(v -> showAddQuoteDialog());
        content.addView(addBtn);
        content.addView(spacer(12));

        chipsRow = new LinearLayout(this);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER);
        content.addView(chipsRow, -2, -2);
        content.addView(spacer(12));

        listBox = new WatchChrome.RowGroup(this);
        listBox.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(listBox);

        content.addView(spacer(12));
        WatchChrome.GlassButton backBtn = new WatchChrome.GlassButton(
            this, scale, "返回设置", 0x20ffffff, 0x0affffff, 0x33ffffff, palette.body, 19);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(48)));
        backBtn.setOnClickListener(v -> finish());
        content.addView(backBtn);

        WatchChrome.attachRoundList(root, scroll, content, scale);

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
            chip.setTextColor(active ? palette.surface : palette.muted);
            chip.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            chip.setPadding(px(9), px(5), px(9), px(5));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(24 * scale);
            bg.setColor(active ? palette.accent : 0x1cffffff);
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

            LinearLayout card = new LinearLayout(this) {
                @Override protected void onMeasure(int w, int h) {
                    super.onMeasure(w, h);
                    if (getMeasuredHeight() > px(170)) {
                        super.onMeasure(MeasureSpec.makeMeasureSpec(px(288), MeasureSpec.EXACTLY), h);
                    }
                }
            };
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(22 * scale);
            bg.setColor(palette.panel());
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
                    showQuoteDialog("删除这条自定义文案？", null, "删除", () -> {
                        WatchStore.deleteCustomQuote(this, q.id);
                        renderList();
                        return true;
                    });
                    return true;
                });
            }

            TextView tv = new TextView(this);
            tv.setText(q.text.replace('\n', ' '));
            tv.setTextColor(palette.body);
            tv.setTypeface(WatchStore.resolveTypeface(this, false));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
            tv.setLineSpacing(px(4), 1f);
            card.addView(tv);

            TextView tag = new TextView(this);
            String who = q.author.isEmpty() ? "" : (q.author + " · ");
            tag.setText((q.custom ? "★ 自定义 · " : who) + WatchStore.themeName(q.theme)
                + (q.custom ? "（长按删）" : ""));
            tag.setTextColor(q.custom ? 0xffe6c98a : palette.accent);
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

    // Platform dialogs use phone-sized title / button padding on this watch.
    // Keep the dialog centered within the same bounds as the quote list.
    private void showQuoteDialog(String title, View body, String confirm,
                                 java.util.function.BooleanSupplier onConfirm) {
        Dialog dialog = new Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        Window window = dialog.getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.8f);
        FrameLayout frame = new FrameLayout(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextColor(Color.WHITE);
        heading.setGravity(Gravity.CENTER);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * scale);
        box.addView(heading);
        if (body != null) box.addView(body);
        box.addView(spacer(12));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        WatchChrome.GlassButton cancel = new WatchChrome.GlassButton(
            this, scale, "取消", 0x20ffffff, 0x0affffff, 0x33ffffff, Color.WHITE, 18);
        cancel.setOnClickListener(v -> dialog.dismiss());
        buttons.addView(cancel, new LinearLayout.LayoutParams(px(100), px(50)));
        WatchChrome.GlassButton save = new WatchChrome.GlassButton(
            this, scale, confirm, palette.light, palette.strong, 0x66ffffff, palette.surface, 18);
        save.setOnClickListener(v -> {
            if (onConfirm.getAsBoolean()) dialog.dismiss();
        });
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(px(150), px(50));
        layout.leftMargin = px(12);
        buttons.addView(save, layout);
        box.addView(buttons);
        WatchChrome.attachRoundList(frame, scroll, box, scale);
        dialog.setContentView(frame);
        dialog.show();
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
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
        input.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19 * scale);
        input.setGravity(Gravity.CENTER);
        input.setHint("语音或输入给自己的话...");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(3);
        wrap.addView(input);

        TextView themePick = new TextView(this);
        themePick.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * scale);
        themePick.setGravity(Gravity.CENTER);
        themePick.setText("绑定皮肤：" + labels[0] + "（点此换）");
        themePick.setTextColor(palette.accent);
        themePick.setPadding(0, px(10), 0, px(4));
        themePick.setOnClickListener(v -> {
            chosen[0] = (chosen[0] + 1) % labels.length;
            themePick.setText("绑定皮肤：" + labels[chosen[0]] + "（点此换）");
        });
        wrap.addView(themePick);

        showQuoteDialog("新增自定义文案", wrap, "保存并预览", () -> {
            String txt = input.getText().toString().trim();
            if (txt.isEmpty()) {
                input.setError("请输入文案");
                return false;
            }
            if (!WatchStore.addCustomQuote(this, themes[chosen[0]], txt)) {
                android.widget.Toast.makeText(this, "保存失败，请重试",
                    android.widget.Toast.LENGTH_SHORT).show();
                return false;
            }
            renderList();
            CardNotifier.showCard(this, themes[chosen[0]],
                "自定义 · " + WatchStore.themeName(themes[chosen[0]]),
                null, txt, "我的记录", 72, false, false);
            return true;
        });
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
