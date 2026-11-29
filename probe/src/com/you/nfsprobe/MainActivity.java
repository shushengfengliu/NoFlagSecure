package com.you.nfsprobe;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 截图靶子。
 *
 * 一次只开一种防截屏手段，画面用高对比色块，截出来是白是黑一眼就能看出来。
 * 点下面的按钮循环切换：无防护 → FLAG_SECURE → setSecure → setSkipScreenshot
 * → setProtected → setContentSensitivity。
 *
 * 所有 @hide API 都走反射，不需要 system 权限。
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {

    private static final String[] NAMES = {
            "无防护（基线：应该能正常截到）",
            "FLAG_SECURE（窗口级）",
            "SurfaceView.setSecure(true)",
            "Transaction.setSkipScreenshot(true)",
            "Transaction.setProtected(true)",
            "View.setContentSensitivity(SENSITIVE)",
    };

    /** 跨 recreate 保留，静态最省事 */
    private static int MODE = 0;

    private TextView status;
    private SurfaceView surface;
    private String warn = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        applyMode();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101418);

        status = new TextView(this);
        status.setTextColor(0xFFFFFFFF);
        status.setTextSize(14);
        status.setPadding(dp(14), dp(14), dp(14), dp(6));
        root.addView(status);

        Button next = new Button(this);
        next.setText("切换防护手段");
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                MODE = (MODE + 1) % NAMES.length;
                warn = "";
                recreate();
            }
        });
        root.addView(next);

        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = dp(8);
        root.addView(surface, lp);

        setContentView(root);
    }

    private void applyMode() {
        switch (MODE) {
            case 1:
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                break;
            case 2:
                surface.setSecure(true);
                break;
            case 5:
                applySensitivity();
                break;
            default:
                break;   // 3 / 4 要等 surface 建好才有 SurfaceControl
        }
        refreshStatus();
    }

    private void refreshStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("当前：").append(NAMES[MODE]);
        sb.append("\n截一张，看这张图：");
        sb.append("\n  青绿底 + 黑字  → 限制没生效（或已解除）");
        sb.append("\n  纯白 / 纯黑     → 限制生效");
        if (warn.length() > 0) sb.append("\n\n").append(warn);
        status.setText(sb.toString());
    }

    // ---------------- 图层级手段 ----------------

    private void applyLayerFlag() {
        if (MODE != 3 && MODE != 4) return;
        Object sc = surfaceControl();
        if (sc == null) {
            warn = "拿不到 SurfaceControl，换台设备或等 Surface 建好";
            refreshStatus();
            return;
        }
        String name = (MODE == 3) ? "setSkipScreenshot" : "setProtected";
        try {
            Class<?> txnCls = Class.forName("android.view.SurfaceControl$Transaction");
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Object txn = txnCls.getDeclaredConstructor().newInstance();
            Method set = txnCls.getMethod(name, scCls, boolean.class);
            set.invoke(txn, sc, Boolean.TRUE);
            txnCls.getMethod("apply").invoke(txn);
            warn = name + " 已提交";
        } catch (Throwable t) {
            warn = name + " 失败：" + t.getClass().getSimpleName();
        }
        refreshStatus();
    }

    private void applySensitivity() {
        if (Build.VERSION.SDK_INT < 35) {
            warn = "setContentSensitivity 需要 Android 15+";
            return;
        }
        try {
            int sensitive = View.class.getField("CONTENT_SENSITIVITY_SENSITIVE").getInt(null);
            View root = getWindow().getDecorView();
            Method m = View.class.getMethod("setContentSensitivity", int.class);
            m.invoke(root, sensitive);
            warn = "已对 decorView 设置 SENSITIVE";
        } catch (Throwable t) {
            warn = "setContentSensitivity 失败：" + t.getClass().getSimpleName();
        }
    }

    private Object surfaceControl() {
        try {
            Method m = SurfaceView.class.getDeclaredMethod("getSurfaceControl");
            m.setAccessible(true);
            Object sc = m.invoke(surface);
            if (sc != null) return sc;
        } catch (Throwable ignored) { }
        try {
            Field f = SurfaceView.class.getDeclaredField("mSurfaceControl");
            f.setAccessible(true);
            return f.get(surface);
        } catch (Throwable ignored) { }
        return null;
    }

    // ---------------- 画面 ----------------

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        draw();
        // SurfaceControl 要等这一帧之后才稳定，隔一会儿再打一次
        surface.postDelayed(new Runnable() {
            @Override public void run() { applyLayerFlag(); }
        }, 300);
        surface.postDelayed(new Runnable() {
            @Override public void run() { applyLayerFlag(); }
        }, 1500);
    }

    private void draw() {
        SurfaceHolder h = surface.getHolder();
        Canvas c = null;
        try {
            c = h.lockCanvas();
            if (c == null) return;
            c.drawColor(0xFF00E0B8);

            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.BLACK);
            p.setTextSize(dp(56));
            p.setTextAlign(Paint.Align.CENTER);
            c.drawText("PROBE", c.getWidth() / 2f, c.getHeight() / 2f, p);

            p.setTextSize(dp(16));
            c.drawText("mode " + MODE + " · " + NAMES[MODE], c.getWidth() / 2f,
                    c.getHeight() / 2f + dp(44), p);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { h.unlockCanvasAndPost(c); } catch (Throwable ignored) { }
            }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
        draw();
        applyLayerFlag();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) { }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
