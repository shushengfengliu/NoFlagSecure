package com.you.noflagsecure;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 模块设置界面。纯代码构建：构建链只有 aapt2 + javac，没有 AndroidX，也不写 layout xml。
 *
 * 结构只有三块：模式选择、模式内可关的能力、当前模式说明。
 * 系统侧能力不单独成卡，按危险程度归到三个模式里——免得出现“系统侧开了、应用侧没拆”
 * 这种用户无法判断的组合。
 *
 * 三个模式是能力叠加（简单 ⊂ 通用 ⊂ 实验），不是三套独立代码，出问题可以逐层退回。
 * 不用 RadioGroup —— 它只认直接子 RadioButton，而我们每个选项下面要跟一行说明，
 * 所以自己管互斥。
 */
public class SettingsActivity extends Activity {

    private static final int BG = 0xFFF2F3F5;
    private static final int CARD = 0xFFFFFFFF;
    private static final int TEXT = 0xFF1A1A1A;
    private static final int SUB = 0xFF8A8F99;
    private static final int ACCENT = 0xFF3A7AFE;
    private static final int BODY = 0xFF4A4F57;

    private SharedPreferences sp;
    private int mode;
    private boolean slider;
    private boolean button;
    private boolean record;

    private TextView descView;
    private LinearLayout switchCard;
    private Switch swButton;
    private Switch swSlider;
    private Switch swRecord;
    private final RadioButton[] radios = new RadioButton[3];

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = Config.writable(this);
        mode = sp.getInt(Config.KEY_MODE, Config.MODE_SIMPLE);
        slider = sp.getBoolean(Config.KEY_SLIDER, false);
        button = sp.getBoolean(Config.KEY_BUTTON, false);
        record = sp.getBoolean(Config.KEY_RECORD, false);
        setContentView(build());
        syncUi();
    }

    // ---------------- UI ----------------

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(24), dp(18), dp(36));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("NoFlagSecure");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("截图 / 录屏限制解除 · 三种模式按需选择");
        sub.setTextColor(SUB);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        // ---- 卡片一：模式 ----
        LinearLayout card1 = card();
        card1.addView(header("工作模式"));
        radios[0] = radio(Config.MODE_SIMPLE, "简单模式", "只解限制，不碰界面（推荐日常）");
        radios[1] = radio(Config.MODE_GENERAL, "通用模式", "加上圆点截图与三段式快门");
        radios[2] = radio(Config.MODE_EXPERIMENT, "实验模式", "所有手段全开，副作用最大");
        for (RadioButton r : radios) card1.addView(r);
        root.addView(card1);

        // ---- 卡片二：模式内的能力开关 ----
        switchCard = card();
        switchCard.addView(header("通用模式的能力开关"));

        View boxButton = toggle("显示截图圆点",
                "屏幕右下角浮一个「截」字圆点，点一下把当前界面画成图存进相册（不经过系统截屏）",
                button, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton v, boolean c) {
                        button = c; save(); syncUi();
                    }
                });
        switchCard.addView(boxButton);
        swButton = (Switch) boxButton.getTag();

        View boxSlider = toggle("三段式静音键截屏",
                "拨到静音档立刻截一张（一加 / OPPO 左侧滑块），一次拨动只出一张",
                slider, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton v, boolean c) {
                        slider = c; save(); syncUi();
                    }
                });
        switchCard.addView(boxSlider);
        swSlider = (Switch) boxSlider.getTag();

        View boxRecord = toggle("录屏放行",
                "把 MediaProjection 用的虚拟屏标成安全屏，录屏才能拿到原本被保护的内容。系统侧能力，需勾「系统框架」。",
                record, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton v, boolean c) {
                        record = c; save(); syncUi();
                    }
                });
        switchCard.addView(boxRecord);
        swRecord = (Switch) boxRecord.getTag();

        TextView switchNote = new TextView(this);
        switchNote.setText("以上三项从通用模式开始生效，简单模式下不会加载。");
        switchNote.setTextColor(SUB);
        switchNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        switchNote.setPadding(0, dp(2), 0, dp(2));
        switchNote.setLineSpacing(dp(2), 1f);
        switchCard.addView(switchNote);

        root.addView(switchCard);

        // ---- 卡片三：说明 ----
        LinearLayout card3 = card();
        card3.addView(header("当前模式：功能 / 风险 / 开销"));
        descView = new TextView(this);
        descView.setTextColor(BODY);
        descView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        descView.setLineSpacing(dp(4), 1f);
        card3.addView(descView);
        root.addView(card3);

        TextView tip = new TextView(this);
        tip.setText("设置立即保存。已被注入的应用需要强制停止后重新打开，才会加载新配置；系统侧的能力需要重启手机。");
        tip.setTextColor(SUB);
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setPadding(dp(4), dp(16), dp(4), 0);
        tip.setLineSpacing(dp(2), 1f);
        root.addView(tip);

        return scroll;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView header(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    /** 一行标题 + 一行灰字说明，两段字号不同，用 Span 拼在一个 RadioButton 里 */
    private RadioButton radio(final int m, String title, String subline) {
        RadioButton rb = new RadioButton(this);
        String all = title + "\n" + subline;
        SpannableString ss = new SpannableString(all);
        ss.setSpan(new AbsoluteSizeSpan(15, true), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(TEXT), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new AbsoluteSizeSpan(12, true), title.length() + 1, all.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(SUB), title.length() + 1, all.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        rb.setText(ss);
        rb.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        rb.setPadding(0, dp(8), 0, dp(8));
        rb.setLineSpacing(dp(3), 1f);
        rb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mode = m;
                save();
                syncUi();
            }
        });
        return rb;
    }

    private View toggle(String title, String subline, boolean checked,
                        CompoundButton.OnCheckedChangeListener l) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        Switch sw = new Switch(this);
        sw.setText(title);
        sw.setTextColor(TEXT);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sw.setChecked(checked);
        sw.setPadding(0, dp(8), 0, dp(2));
        sw.setOnCheckedChangeListener(l);
        box.addView(sw);

        TextView s = new TextView(this);
        s.setText(subline);
        s.setTextColor(SUB);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        s.setPadding(0, 0, 0, dp(10));
        s.setLineSpacing(dp(2), 1f);
        box.addView(s);

        box.setTag(sw);
        return box;
    }

    // ---------------- 状态同步 ----------------

    private void syncUi() {
        for (int i = 0; i < radios.length; i++) {
            if (radios[i] != null) radios[i].setChecked(i == mode);
        }

        boolean enabled = mode >= Config.MODE_GENERAL;
        switchCard.setAlpha(enabled ? 1f : 0.45f);
        swButton.setEnabled(enabled);
        swSlider.setEnabled(enabled);
        swRecord.setEnabled(enabled);

        descView.setText(Config.describe(mode,
                enabled && slider, enabled && button, enabled && record));
    }

    private void save() {
        sp.edit()
                .putInt(Config.KEY_MODE, mode)
                .putBoolean(Config.KEY_SLIDER, slider)
                .putBoolean(Config.KEY_BUTTON, button)
                .putBoolean(Config.KEY_RECORD, record)
                .apply();
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
