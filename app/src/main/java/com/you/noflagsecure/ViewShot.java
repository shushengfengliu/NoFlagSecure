package com.you.noflagsecure;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 三指下滑 → 把 View 树软件光栅化成 PNG。
 *
 * 为什么只能这样：
 *   实测（dumpsys SurfaceFlinger）某些应用的所有图层在合成器里都是
 *   "nothing to draw" + buffer=0x0，只有最外层 VRI 有 buffer。
 *   窗口 fl= 里没有 SECURE，每一层 isSecure=false，display 的 isSecure
 *   在桌面也是 true（常态）。但系统截屏、三指、MediaProjection 录屏
 *   全部拿不到内容 —— 说明画面根本没进 SF 可读的 buffer。
 *   所以任何"基于合成器"的截屏在这台机器上都不可能成功。
 *
 * View.draw(Canvas) 不经过合成器，把 View 树直接软件光栅化到内存位图，
 * 这条路是唯一验证过能出图的（16:20 那三张 1MB 的图就是证据）。
 *
 * 触发：三指下滑立刻截一张；不再自动轮询，相册不会刷屏。
 */
public final class ViewShot {

    private static final String TAG = "NoFlagSecure";
    private static final int MAX_SAVE = 200;
    private static final long LOG_MAX = 64 * 1024;

    private static String logLastMsg = "";
    private static long logLastAt = 0L;

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static WeakReference<Activity> ACT = new WeakReference<Activity>(null);
    private static WeakReference<Context> APP = new WeakReference<Context>(null);

    private static Bitmap CANVAS;
    private static int lastHash = 0;
    private static int saved = 0;
    private static boolean reported = false;
    /** SurfaceControlViewHost 里那棵树的根（真正的内容层） */
    private static volatile View hostView;

    // 三指下滑状态机
    private static boolean armed3 = false;
    private static float down3Y = 0f;
    private static long down3T = 0L;
    private static int moveCount = 0;
    private static long lastTouchTime = 0L;
    private static final float SWIPE_PX = 90f;
    private static final long SWIPE_MS = 900L;

    // 双指长按状态机（三指被 ColorOS 吃掉后的主力手势）
    private static boolean armed2 = false;
    private static float down2X = 0f, down2Y = 0f;
    private static final long HOLD_MS = 650L;
    private static final float MOVE_TOL = 70f;

    private static final Runnable TWO_FIRE = new Runnable() {
        @Override
        public void run() {
            if (!armed2) return;
            armed2 = false;
            log("双指长按触发");
            shoot();
        }
    };

    private ViewShot() { }

    // ---------------- 悬浮按钮（唯一不依赖系统手势的入口） ----------------

    private static volatile View shotBtn;

    /**
     * ColorOS 把三指截屏、双指长按（小布识屏）、音量键全占了，输入侧没有可用入口。
     * 直接在 SurfaceControlViewHost 的 contentView 里放一个小圆点：它在内容层，
     * SurfaceView 的 zOrderOnTop 盖不住它，点击即可截图。
     */
    public static void installButton(View host) {
        try {
            if (host == null) return;
            // setView 那一刻常常是 0x0，往上找真正有尺寸的容器
            View target = host;
            if (target.getWidth() <= 0 || target.getHeight() <= 0) {
                View r = rootOf(host);
                if (r != null && r.getWidth() > 0 && r.getHeight() > 0) target = r;
            }
            ViewGroup g = null;
            if (target instanceof ViewGroup) {
                g = (ViewGroup) target;
            } else if (target.getParent() instanceof ViewGroup) {
                g = (ViewGroup) target.getParent();
            }
            if (g == null) { log("button: host 不是容器"); return; }

            View old = shotBtn;
            if (old != null && old.getParent() == g) return;   // 已经装过
            if (old != null && old.getParent() instanceof ViewGroup) {
                try { ((ViewGroup) old.getParent()).removeView(old); } catch (Throwable ignored) { }
            }

            android.widget.TextView btn = new android.widget.TextView(host.getContext());
            btn.setText("截");
            btn.setTextSize(15);
            btn.setTextColor(0xFFFFFFFF);
            btn.setGravity(android.view.Gravity.CENTER);
            btn.setIncludeFontPadding(false);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            bg.setColor(0xCC1A1A1A);
            bg.setStroke(2, 0x66FFFFFF);
            btn.setBackground(bg);

            float d = host.getResources().getDisplayMetrics().density;
            int sz = (int) (46 * d);
            if (g instanceof android.widget.FrameLayout) {
                android.widget.FrameLayout.LayoutParams fl =
                        new android.widget.FrameLayout.LayoutParams(sz, sz);
                fl.gravity = android.view.Gravity.END | android.view.Gravity.BOTTOM;
                fl.rightMargin = (int) (10 * d);
                fl.bottomMargin = (int) (86 * d);
                btn.setLayoutParams(fl);
            } else {
                btn.setLayoutParams(new ViewGroup.LayoutParams(sz, sz));
            }
            btn.setAlpha(0.62f);
            btn.setElevation(6 * d);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    log("点击悬浮按钮");
                    shoot();
                }
            });
            g.addView(btn);
            shotBtn = btn;
            log("按钮已装到 " + g.getClass().getSimpleName()
                    + " " + g.getWidth() + "x" + g.getHeight());
        } catch (Throwable t) {
            log("button fail " + t);
        }
    }

    private static int hideButton() {
        View b = shotBtn;
        if (b == null) return -1;
        try {
            int v = b.getVisibility();
            b.setVisibility(View.INVISIBLE);
            return v;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void showButton(int prev) {
        View b = shotBtn;
        if (b == null || prev < 0) return;
        try { b.setVisibility(prev); } catch (Throwable ignored) { }
    }

    public static void setHostView(View v) {
        if (v == null || v == hostView) return;
        hostView = v;
        log("host view " + v.getClass().getName() + " " + v.getWidth() + "x" + v.getHeight());
    }

    /**
     * 每个 Activity 到前台时调一次。v5.0 起这里是通用入口：
     *   - 记下 Activity / Application Context（写日志、读设置都要用）
     *   - 按配置把「截」圆点贴到 decorView 上
     *   - 按配置装三段式监听
     * 与具体应用无关，不再依赖 SurfaceControlViewHost 的结构。
     */
    public static void attach(Activity a, Config cfg) {
        if (a == null) return;
        ACT = new WeakReference<Activity>(a);
        try { APP = new WeakReference<Context>(a.getApplicationContext()); } catch (Throwable ignored) { }

        if (cfg == null) return;
        if (cfg.button) {
            try {
                android.view.Window w = a.getWindow();
                View root = (w != null) ? w.getDecorView() : null;
                if (root != null) installButton(root);
            } catch (Throwable ignored) { }
        }
        if (cfg.slider) {
            try { installSlider(a); } catch (Throwable ignored) { }
        }
    }

    public static void detach() {
        ACT = new WeakReference<Activity>(null);
    }

    // ---------------- 三段式静音键（一加/OPPO Alert Slider） ----------------

    /**
     * 一加的左侧三段式滑块没有标准 KeyEvent，它最终落到 AudioService 的 ringer mode
     * （静音 0 / 震动 1 / 响铃 2），并写进 Settings.System "mode_ringer"。
     *
     * 三条通道，谁先到算谁（350ms 内合并，避免同一个动作被报三次）：
     *   A. Settings.System mode_ringer / zen_mode 的 ContentObserver
     *   B. RINGER_MODE_CHANGED 广播（带真实新值）
     *   C. system_server 里 hook AudioService.setRingerModeInternal 后直发的自定广播 —— 最快
     *
     * 灵敏度关键：**不再拿当前值跟上次比**。v2.7 那个 `mode == lastSliderMode` 过滤是
     * 主因——快速拨动时 ContentObserver 回调的那一瞬值可能已经拨回去了，读到"响铃"，
     * 与上次相同就直接 return，整次动作被吞掉，所以必须停住才生效。
     *
     * 现在的规则：任何一次拨动都截，但"拨出静音"（刚截过 8 秒内的非静音事件）跳过，
     * 保证一次来回只出一张图。
     */
    private static final String ACTION_SLIDER = "com.you.noflagsecure.SLIDER";
    private static final long DUP_MS = 350L;    // 三通道同一动作合并
    private static final long SAME_MS = 2500L;  // 同档位晚到的重复上报
    private static final long BACK_MS = 8000L;  // 拨出静音的静默期

    private static boolean sliderInstalled = false;
    private static volatile long lastEventAt = 0L;
    private static volatile long lastShotAt = 0L;
    private static volatile int lastMode = -1;
    private static volatile long lastModeAt = 0L;
    private static volatile long installedAt = 0L;

    private static void installSlider(Activity a) {
        if (sliderInstalled) return;

        // A. Settings.System
        try {
            final ContentResolver cr = a.getContentResolver();
            ContentObserver co = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean self) { onSlider("settings", -1); }
                @Override public void onChange(boolean self, Uri uri) { onSlider("settings", -1); }
            };
            cr.registerContentObserver(Settings.System.getUriFor("mode_ringer"), false, co);
            // ColorOS 的静音档有时同时动勿扰，zen_mode 在 Global 里，一并盯着
            cr.registerContentObserver(Settings.Global.getUriFor("zen_mode"), false, co);
            log("slider: settings watch ok, mode=" + modeName(readMode(a)));
        } catch (Throwable t) {
            log("slider settings: " + t);
        }

        // B. RINGER_MODE_CHANGED 广播
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent it) {
                    int m = it.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1);
                    onSlider("broadcast", m);
                }
            };
            IntentFilter f = new IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                a.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                a.registerReceiver(r, f);
            }
            log("slider: broadcast watch ok");
        } catch (Throwable t) {
            log("slider broadcast: " + t);
        }

        // C. system_server 直发（见 MainHook#hookSystemServer 第 12 项）
        //    这里必须用 EXPORTED：system_server 虽属系统，但 NOT_EXPORTED 在部分
        //    机型上会把跨 uid 的显式广播也拦掉。这个 action 只有本模块发，
        //    露出去最多被别的 App 骗截一张图，代价可接受。
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent it) {
                    onSlider("sys", it.getIntExtra("mode", -1));
                }
            };
            IntentFilter f = new IntentFilter(ACTION_SLIDER);
            if (Build.VERSION.SDK_INT >= 33) {
                a.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            } else {
                a.registerReceiver(r, f);
            }
            log("slider: sys bridge ok");
        } catch (Throwable t) {
            log("slider sys: " + t);
        }

        installedAt = SystemClock.uptimeMillis();
        sliderInstalled = true;
    }

    private static int ringerMode(Context c) {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            return am == null ? -1 : am.getRingerMode();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 先读 Settings（AudioService 写入的第一落点，比 binder 取 mRingerMode 早），失败再退回 AudioManager */
    private static int readMode(Context c) {
        if (c == null) return -1;
        try {
            int m = Settings.System.getInt(c.getContentResolver(), "mode_ringer", -1);
            if (m >= 0) return m;
        } catch (Throwable ignored) { }
        return ringerMode(c);
    }

    /** @param fromExtra 广播里带的新值；-1 表示得自己去读 */
    private static void onSlider(String src, int fromExtra) {
        try {
            long now = SystemClock.uptimeMillis();
            if (now - lastEventAt < DUP_MS) return;   // 同一动作的三条通道
            lastEventAt = now;

            // 监听刚装上时的第一两条事件多半是系统补发的当前状态（日志里 18:58:36
            // 那条启动即截就是它），2 秒内先不认。
            if (now - installedAt < 2000L) {
                log("slider " + src + " 启动保护，忽略");
                return;
            }

            Context c = APP.get();
            int mode = fromExtra >= 0 ? fromExtra : readMode(c);
            boolean silent = (mode == AudioManager.RINGER_MODE_SILENT);

            // 同一个档位在 2.5 秒内又被报一次：是另一条通道晚到了（settings 比
            // broadcast 慢约 1 秒），不重复截。
            // 注意别退化成 v2.7 那种"值相同就丢"——这里加了时间窗，
            // 快速拨动 2→0→2 里的 0 仍然会被接受。
            if (mode == lastMode && now - lastModeAt < SAME_MS) {
                log("slider " + src + " ringer=" + modeName(mode) + " 同档重复，跳过");
                return;
            }
            lastMode = mode;
            lastModeAt = now;

            // 拨出静音：这一趟已经截过了，不再出一张
            if (!silent && lastShotAt > 0 && now - lastShotAt < BACK_MS) {
                log("slider " + src + " ringer=" + modeName(mode) + " 拨出，跳过");
                return;
            }
            if (ACT.get() == null) {
                log("slider " + src + " ringer=" + modeName(mode) + " 不在前台，忽略");
                return;
            }
            lastShotAt = now;
            log("slider " + src + " ringer=" + modeName(mode) + " -> shoot");
            shoot();
        } catch (Throwable t) {
            log("slider err " + t);
        }
    }

    private static String modeName(int m) {
        switch (m) {
            case AudioManager.RINGER_MODE_SILENT: return "静音";
            case AudioManager.RINGER_MODE_VIBRATE: return "震动";
            case AudioManager.RINGER_MODE_NORMAL: return "响铃";
            default: return String.valueOf(m);
        }
    }

    // ---------------- 三指下滑 ----------------

    /** @return true 表示这次事件已被消费，不再往下传 */
    public static boolean onTouch(MotionEvent e) {
        try {
            // 三个 hook 入口会收到同一个事件，用 eventTime 去重
            long et = e.getEventTime();
            if (et == lastTouchTime) return false;
            lastTouchTime = et;

            int action = e.getActionMasked();
            int pc = e.getPointerCount();
            long now = SystemClock.uptimeMillis();

            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                if (pc == 2) {
                    armed2 = true;
                    down2X = e.getX(0);
                    down2Y = e.getY(0);
                    H.removeCallbacks(TWO_FIRE);
                    H.postDelayed(TWO_FIRE, HOLD_MS);
                    log("双指按下 y=" + (int) down2Y);
                }
                if (pc >= 3) {
                    armed3 = true;
                    moveCount = 0;
                    down3Y = e.getY(0);
                    down3T = now;
                    // 第三指落下就撤掉双指长按，避免误触
                    armed2 = false;
                    H.removeCallbacks(TWO_FIRE);
                    log("三指按下 y=" + (int) down3Y);
                }
                return false;
            }

            if (action == MotionEvent.ACTION_MOVE) {
                if (armed3 && pc >= 3) {
                    moveCount++;
                    float dy = e.getY(0) - down3Y;
                    long dt = now - down3T;
                    if (dy > SWIPE_PX && dt < SWIPE_MS) {
                        armed3 = false;
                        log("三指下滑触发 dy=" + (int) dy + " dt=" + dt);
                        shoot();
                        return true;
                    }
                }
                if (armed2) {
                    float dx = e.getX(0) - down2X;
                    float dy = e.getY(0) - down2Y;
                    if (dx * dx + dy * dy > MOVE_TOL * MOVE_TOL) {
                        armed2 = false;
                        H.removeCallbacks(TWO_FIRE);
                        log("双指移动超限，取消");
                    }
                }
                return false;
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (armed3) {
                    log("三指抬起未达阈值 dy=" + (int) (e.getY(0) - down3Y) + " moves=" + moveCount);
                }
                armed3 = false;
                armed2 = false;
                H.removeCallbacks(TWO_FIRE);
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** 短按音量下：替 App 调一格音量（因为我们把按键拦下来了） */
    public static void volumeDown() {
        try {
            Activity a = ACT.get();
            if (a == null) return;
            android.media.AudioManager am =
                    (android.media.AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        android.media.AudioManager.ADJUST_LOWER,
                        android.media.AudioManager.FLAG_SHOW_UI);
            }
        } catch (Throwable t) {
            log("vol adjust " + t);
        }
    }

    /** 立即截一张 */
    public static void shoot() {
        H.post(new Runnable() {
            @Override
            public void run() {
                try {
                    grab(true);
                } catch (Throwable t) {
                    log("shoot err " + t);
                }
            }
        });
    }

    // ---------------- 主流程 ----------------

    private static void grab(boolean force) {
        List<View> roots = rootViews();
        if (roots.isEmpty()) { log("no roots"); return; }

        View base = null;
        long best = -1;
        for (View v : roots) {
            if (!usable(v)) continue;
            long area = (long) v.getWidth() * v.getHeight();
            if (area > best) { best = area; base = v; }
        }
        if (base == null) { log("no base"); return; }

        int w = base.getWidth(), h = base.getHeight();
        if (w < 120 || h < 120) { log("too small " + w + "x" + h); return; }

        if (CANVAS == null || CANVAS.getWidth() != w || CANVAS.getHeight() != h) {
            if (CANVAS != null) {
                try { CANVAS.recycle(); } catch (Throwable ignored) { }
            }
            CANVAS = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }

        int prevVis = hideButton();
        Canvas c = new Canvas(CANVAS);
        c.drawColor(0xFF000000);
        int[] bl = new int[2];
        base.getLocationOnScreen(bl);
        for (View v : roots) {
            if (!usable(v)) continue;
            int[] l = new int[2];
            v.getLocationOnScreen(l);
            c.save();
            c.translate(l[0] - bl[0], l[1] - bl[1]);
            try {
                v.draw(c);
            } catch (Throwable t) {
                log("draw " + v.getClass().getSimpleName() + " " + t);
            }
            c.restore();
        }
        showButton(prevVis);

        int[] m = measure(CANVAS);
        int hash = m[0], spread = m[1];
        if (!reported) {
            reported = true;
            log("canvas " + w + "x" + h + " roots=" + roots.size()
                    + " host=" + (hostView != null) + " spread=" + spread);
        }
        if (!force && hash == lastHash) return;
        lastHash = hash;

        if (spread < 6) log("画面近纯色 spread=" + spread);
        saveAsync(CANVAS, w, h);
    }

    // ---------------- 取所有窗口根 View ----------------

    @SuppressWarnings("unchecked")
    private static List<View> rootViews() {
        List<View> out = new ArrayList<View>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object o = f.get(inst);
            if (o instanceof List) {
                List<View> l = (List<View>) o;
                synchronized (l) {
                    out.addAll(l);
                }
            }
        } catch (Throwable t) {
            log("roots " + t);
        }
        // 当前 Activity 的 DecorView 一定要在里面（有的 ROM mViews 不同步）
        Activity a = activityFallback();
        if (a != null) {
            try {
                View d = a.getWindow().getDecorView();
                if (d != null && !out.contains(d)) out.add(d);
            } catch (Throwable ignored) { }
        }
        // SurfaceControlViewHost 里那棵树：真正的内容主体
        View hv = hostView;
        if (hv != null) {
            View use = hv;
            // setView 那一刻还没 layout，尺寸可能是 0；往上找到真正的树根再画
            if (hv.getWidth() <= 0 || hv.getHeight() <= 0) {
                View r = rootOf(hv);
                if (r != null && r.getWidth() > 0 && r.getHeight() > 0) use = r;
            }
            if (!out.contains(use)) out.add(use);
        }
        return out;
    }

    private static View rootOf(View v) {
        try {
            View p = v;
            for (int i = 0; i < 30 && p.getParent() instanceof View; i++) {
                p = (View) p.getParent();
            }
            return p;
        } catch (Throwable t) {
            return v;
        }
    }

    /** ACT 没记上时，从 hostView 的 Context 链里捞 Activity（SCVH 的 contentView 一定挂着） */
    private static Activity activityFallback() {
        Activity a = ACT.get();
        if (a != null) return a;
        View hv = hostView;
        if (hv != null) {
            try {
                Context c = hv.getContext();
                while (c instanceof android.content.ContextWrapper) {
                    if (c instanceof Activity) return (Activity) c;
                    c = ((android.content.ContextWrapper) c).getBaseContext();
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static boolean usable(View v) {
        if (v == null) return false;
        try {
            return v.isShown() && v.getWidth() > 0 && v.getHeight() > 0 && v.getAlpha() > 0f;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---------------- 采样：哈希 + 色彩离散度 ----------------

    private static int[] measure(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int hash = 17;
        int minL = 255, maxL = 0, colors = 0;
        int prev = 0;
        for (int i = 0; i < 24; i++) {
            for (int j = 0; j < 44; j++) {
                int x = (int) ((long) w * j / 44);
                int y = (int) ((long) h * i / 24);
                if (x >= w) x = w - 1;
                if (y >= h) y = h - 1;
                int p = b.getPixel(x, y);
                hash = hash * 31 + p;
                int lum = ((p >> 16 & 0xFF) * 30 + (p >> 8 & 0xFF) * 59 + (p & 0xFF) * 11) / 100;
                if (lum < minL) minL = lum;
                if (lum > maxL) maxL = lum;
                if (p != prev) {
                    colors++;
                    prev = p;
                }
            }
        }
        int spread = (maxL - minL) + Math.min(colors, 40);
        return new int[]{hash, spread};
    }

    // ---------------- 存盘 ----------------

    /**
     * 编码 + 落盘放后台线程。
     * 1440x3168 的 PNG 编码要 700~900ms，原来在主线程跑，等于拨一下卡一秒；
     * 现在主线程只负责 View.draw（约 200~300ms），返回后立刻可以继续用。
     * 注意 CANVAS 是复用的，必须 copy 一份交给后台，否则下次截屏会覆盖它。
     */
    private static void saveAsync(Bitmap src, int w, int h) {
        final Bitmap shot;
        try {
            shot = src.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            log("copy " + t);
            return;
        }
        if (shot == null) return;
        final int fw = w, fh = h;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    save(shot, fw, fh);
                } catch (Throwable x) {
                    log("save err " + x);
                } finally {
                    try { shot.recycle(); } catch (Throwable ignored) { }
                }
            }
        }, "nfs-save");
        t.start();
    }

    private static synchronized void save(Bitmap bmp, int w, int h) {
        if (saved >= MAX_SAVE) return;
        Context a = APP.get();
        if (a == null) { log("save: no context"); return; }
        String name = "nfs_" + new SimpleDateFormat("MMdd_HHmmss", Locale.US).format(new Date()) + ".png";

        Uri uri = null;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NoFlagSecure");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            uri = a.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                OutputStream os = a.getContentResolver().openOutputStream(uri);
                if (os != null) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                    os.flush();
                    os.close();
                }
                cv.clear();
                cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                a.getContentResolver().update(uri, cv, null, null);
            }
        } catch (Throwable t) {
            log("MediaStore " + t);
            uri = null;
        }

        File file = null;
        try {
            File base = a.getExternalFilesDir(null);
            if (base == null) base = a.getFilesDir();
            if (base != null) {
                File d = new File(base, "shots");
                if (d.exists() || d.mkdirs()) {
                    file = new File(d, name);
                    FileOutputStream fos = new FileOutputStream(file);
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                    fos.flush();
                    fos.close();
                }
            }
        } catch (Throwable t) {
            log("file " + t);
        }

        if (uri == null && file == null) { log("save: both failed"); return; }
        saved++;
        final int n = saved;
        log("saved #" + n + " " + w + "x" + h + " -> "
                + (uri != null ? uri.toString() : (file != null ? file.getAbsolutePath() : "?")));
        H.post(new Runnable() {
            @Override public void run() {
                try {
                    Context c = APP.get();
                    if (c != null) {
                        Toast.makeText(c, "NoFlagSecure 已截屏 #" + n + "（相册 / NoFlagSecure）",
                                Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable ignored) { }
            }
        });
    }

    // ---------------- 日志（logcat + 文件双写） ----------------

    /** 给 MainHook 用：hook 安装/命中的日志也落到同一个文件里 */
    public static void hookLog(String msg) {
        log(msg);
    }

    private static void log(String msg) {
        try { Log.i(TAG, "vs: " + msg); } catch (Throwable ignored) { }
        try {
            // 同一句话 1 秒内只记一条，避免 hook 反复触发把文件刷满
            long now = SystemClock.uptimeMillis();
            if (msg.equals(logLastMsg) && now - logLastAt < 1000L) return;
            logLastMsg = msg;
            logLastAt = now;

            Context c = APP.get();
            if (c == null) return;
            File base = c.getExternalFilesDir(null);
            if (base == null) return;
            File d = new File(base, "shots");
            if (!d.exists() && !d.mkdirs()) return;
            File f = new File(d, "log.txt");
            if (f.length() > LOG_MAX) trim(f);
            FileOutputStream fos = new FileOutputStream(f, true);
            OutputStreamWriter w = new OutputStreamWriter(fos, "UTF-8");
            w.write(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date())
                    + "  " + msg + "\n");
            w.flush();
            w.close();
        } catch (Throwable ignored) { }
    }

    /** 超上限就只留尾部 24 KB，日志永远不会无限长大 */
    private static void trim(File f) {
        try {
            byte[] all = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(all);
            in.close();
            if (n <= 0) return;
            int from = Math.max(0, n - 24 * 1024);
            while (from < n && all[from] != '\n') from++;
            if (from >= n - 1) return;
            FileOutputStream out = new FileOutputStream(f, false);
            out.write(all, from + 1, n - from - 1);
            out.flush();
            out.close();
        } catch (Throwable ignored) { }
    }
}
