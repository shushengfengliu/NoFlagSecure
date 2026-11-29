package com.you.noflagsecure;

import android.os.Build;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 解除 FLAG_SECURE + 清除 secure surface，带保留名单。
 *
 * 四层：
 *   1) Window.setFlags / addFlags / setAttributes
 *   2) WindowManagerGlobal.addView 的 LayoutParams.flags（现代 App 主流路径）
 *   3) SurfaceView.setSecure + SurfaceControl$Transaction.setSecure
 *   4) 定时清扫：遍历所有窗口里的 SurfaceView，把它的 SurfaceControl 强制设成非 secure
 *      —— 这一层专门对付 native 层（.so 里 JNI 直连 SurfaceControl）重新设 secure 的情况，
 *         也是"能截图但全白"的唯一解法。
 *
 * WindowManagerGlobal / SurfaceView#getSurfaceControl / SurfaceControl 全是 @hide，
 * 编译期不能引用，一律 Class.forName + 反射。
 */
public class MainHook implements IXposedHookLoadPackage {

    /** 保留名单：这些包名保持原样。按前缀匹配。 */
    private static final String[] KEEP = {
            "com.icbc", "com.ccb", "com.bankcomm", "com.cmbchina",
            "com.chinamworld", "com.unionpay", "com.eg.android.AlipayGphone",
            "com.tencent.mm",
            "com.bitwarden", "com.lastpass", "com.onepassword", "com.agilebits",
    };

    private static boolean keep(String pkg) {
        if (pkg == null) return true;
        for (String p : KEEP) {
            if (pkg.equals(p) || pkg.startsWith(p + ".")) return true;
        }
        return false;
    }

    private static volatile Config CFG = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        PKG = lp.packageName;
        // 每个被注入的进程都打一条，用来确认作用域到底勾没勾对
        xlog("INJECTED " + lp.packageName + " / " + lp.processName);

        // 自己的设置界面不注入，否则界面里也会被塞「截」圆点
        if (Config.PKG.equals(lp.packageName)) return;

        if ("android".equals(lp.packageName)) {
            hookSystemServer(lp.classLoader);
            return;
        }

        if (keep(lp.packageName)) {
            xlog("keep " + lp.packageName);
            return;
        }

        if ("com.oplus.screenrecorder".equals(lp.packageName)) {
            hookOplusRecorderMonitor(lp.classLoader);
        }

        CFG = Config.read();
        xlog("cfg mode=" + Config.name(CFG.mode) + " slider=" + CFG.slider + " btn=" + CFG.button);

        // 任何模式都做：窗口 FLAG_SECURE + 图层 secure + 巡逻清扫
        hookClient(lp.classLoader);
        hookSurfaceSweep(lp.classLoader);

        // 任何模式都做：setSkipScreenshot / setProtected（这两个才是"截图白屏"的真凶）
        hookCaptureFlags(lp.classLoader, CFG);

        // 通用模式起：内容层注入 + 触发器
        if (CFG.general()) {
            hookUi(lp.classLoader, CFG);
        }
    }

    // ---------------- 客户端：窗口标志 ----------------

    private void hookClient(ClassLoader cl) {
        // 1. setFlags(int, int) / addFlags(int)
        hookAll(Window.class, new String[]{"setFlags", "addFlags"}, new HookFactory() {
            @Override
            public XC_MethodHook make() {
                return new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        stripIntArgs(p);
                    }
                };
            }
        });

        // 2. setAttributes(LayoutParams)
        hookAll(Window.class, new String[]{"setAttributes"}, new HookFactory() {
            @Override
            public XC_MethodHook make() {
                return new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        stripParamArgs(p);
                    }
                };
            }
        });

        // 3. WindowManagerGlobal.addView(...)：真正的大头
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal", false, cl);
            XposedBridge.hookAllMethods(wmg, "addView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    stripParamArgs(p);
                }
            });
        } catch (Throwable t) {
            xlog("wmg: " + t);
        }

        // 3.1 旧版本 / 厂商封装可能直接走 WindowManagerImpl.addView
        try {
            Class<?> wmi = Class.forName("android.view.WindowManagerImpl", false, cl);
            XposedBridge.hookAllMethods(wmi, "addView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    stripParamArgs(p);
                }
            });
        } catch (Throwable t) {
            xlog("wmi: " + t);
        }
    }

    // ---------------- 客户端：secure surface ----------------

    /**
     * 图层级 setSecure 的四条入口 + 挂载后清扫。
     *
     * 说清楚一件事：对只用 setSkipScreenshot 的应用，这一整段其实是无效的
     * （它从头到尾没设过 secure）。留着是因为它对另一类应用仍然有效 —— 那些真的用
     * FLAG_SECURE / setSecure 的，走的就是这里。两种手段并存，所以两套都要。
     */
    private void hookSurfaceSweep(ClassLoader cl) {
        // 4. SurfaceView.setSecure(boolean) —— 应用层主动调用
        try {
            XposedBridge.hookAllMethods(android.view.SurfaceView.class, "setSecure", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args.length > 0) p.args[0] = Boolean.FALSE;
                    logOnce("SurfaceView.setSecure");
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object o = p.thisObject;
                    if (o instanceof android.view.SurfaceView) {
                        scheduleSweep((android.view.SurfaceView) o);
                    }
                }
            });
        } catch (Throwable t) {
            xlog("SurfaceView.setSecure: " + t);
        }

        // 5. Transaction.setSecure —— native 直连合成器最常走这条
        try {
            final Class<?> txn = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            XposedBridge.hookAllMethods(txn, "setSecure", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    if (p.args.length > 0 && p.args[0] != null) remember(p.args[0]);
                    logOnce("Transaction.setSecure");
                }
            });
        } catch (Throwable t) {
            xlog("sc txn: " + t);
        }

        // 5.1 Builder.setSecure —— 建层时就带上，不经过 Transaction
        try {
            Class<?> builder = Class.forName("android.view.SurfaceControl$Builder", false, cl);
            XposedBridge.hookAllMethods(builder, "setSecure", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    logOnce("Builder.setSecure");
                }
            });
        } catch (Throwable t) {
            xlog("sc builder: " + t);
        }

        // 5.2 Transaction.apply() —— 最后一道闸：对已知 SurfaceControl 末尾追加 setSecure(false)
        try {
            final Class<?> txn = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            XposedBridge.hookAllMethods(txn, "apply", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - LAST_PATCH < 120) return;
                    LAST_PATCH = now;
                    try {
                        Method m = p.thisObject.getClass().getMethod("setSecure",
                                Class.forName("android.view.SurfaceControl"), boolean.class);
                        Object[] scs;
                        synchronized (KNOWN) {
                            scs = KNOWN.keySet().toArray();
                        }
                        for (Object sc : scs) {
                            try {
                                m.invoke(p.thisObject, sc, false);
                            } catch (Throwable ignored) { }
                        }
                        if (scs.length > 0) logOnce("apply patch " + scs.length);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            xlog("sc apply: " + t);
        }

        // 6. SurfaceControl 本体的 setSecure（部分 ROM 走这条）
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl", false, cl);
            XposedBridge.hookAllMethods(sc, "setSecure", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    logOnce("SurfaceControl.setSecure");
                }
            });
        } catch (Throwable ignored) { }

        // 7. SurfaceControlViewHost 自己的 SurfaceControl
        try {
            Class<?> vh = Class.forName("android.view.SurfaceControlViewHost", false, cl);
            XposedBridge.hookAllConstructors(vh, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object host = p.thisObject;
                    for (String fn : new String[]{"mSurfaceControl", "mSurface"}) {
                        try {
                            Field f = vh.getDeclaredField(fn);
                            f.setAccessible(true);
                            Object sc = f.get(host);
                            if (sc != null && sc.getClass().getName().contains("SurfaceControl")) {
                                remember(sc);
                                unsecureSC(sc);
                                logOnce("SurfaceControlViewHost." + fn);
                                break;
                            }
                        } catch (Throwable ignored) { }
                    }
                }
            });
        } catch (Throwable ignored) { }

        // 8. SurfaceView 挂载后连打几枪（native 可能在 attach 之后再设一次）
        try {
            XposedBridge.hookAllMethods(android.view.SurfaceView.class, "onAttachedToWindow",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            Object o = p.thisObject;
                            if (o instanceof android.view.SurfaceView) {
                                scheduleSweep((android.view.SurfaceView) o);
                            }
                        }
                    });
        } catch (Throwable ignored) { }

        xlog("secure hooks installed");

        // 9. 全窗口巡逻只放在实验模式：每 800ms 遍历一次窗口树，持续 24 秒，
        //    对普通应用是纯浪费，对顽固应用是唯一能压住 native 反复重设的手段。
        if (CFG != null && CFG.experiment()) {
            startPeriodicSweep();
            try {
                XposedBridge.hookAllMethods(android.app.Activity.class, "onResume", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        startPeriodicSweep();
                    }
                });
            } catch (Throwable ignored) { }
        }
    }

    // ---------------- 截图/录屏限制：真正的两层 ----------------

    /**
     * 这十几轮排查最终确认，让系统截屏白屏的从来不是 FLAG_SECURE，而是这两层：
     *
     *   setSkipScreenshot —— Android 14 引入。语义就是「这一层不进入任何 capture 输出」，
     *     系统截屏 / MediaProjection 录屏 / screencap 三条路一起跳过，但屏幕显示完全正常，
     *     不弹「禁止截屏」、不叠水印。层属性里 isSecure / hasProtectedContent 全是 false，
     *     dumpsys 也根本不打印这个字段 —— Android 14+ 上最难查的一种。
     *
     *   setProtected —— DRM 那套，buffer 分配时打上，HWC 能直出到屏、GPU 读不了。
     *
     * 策略是「有就清、没有就跳过」：对不设防的应用零影响，也不会改变任何显示属性。
     * 每个入口最多记 3 条日志，命中本身就是排查线索。
     */
    private void hookCaptureFlags(ClassLoader cl, final Config cfg) {
        // ---- 1. setSkipScreenshot：Builder（建层时设）与 Transaction（建完再改）----
        try {
            Class<?> builder = Class.forName("android.view.SurfaceControl$Builder", false, cl);
            XposedBridge.hookAllMethods(builder, "setSkipScreenshot", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    logOnce("Builder.setSkipScreenshot -> false");
                }
            });
        } catch (Throwable ignored) { }

        try {
            final Class<?> txn = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            XposedBridge.hookAllMethods(txn, "setSkipScreenshot", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    if (p.args.length > 0 && p.args[0] != null) remember(p.args[0]);
                    logOnce("Transaction.setSkipScreenshot -> false");
                }
            });
            xlog("skipScreenshot hooks installed");
        } catch (Throwable t) {
            xlog("skipScreenshot: " + t);
        }

        // ---- 2. setProtected：三个可能的位置都挂 ----
        try {
            Class<?> builder = Class.forName("android.view.SurfaceControl$Builder", false, cl);
            XposedBridge.hookAllMethods(builder, "setProtected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    logOnce("Builder.setProtected -> false");
                }
            });
        } catch (Throwable ignored) { }

        try {
            final Class<?> txn = Class.forName("android.view.SurfaceControl$Transaction", false, cl);
            XposedBridge.hookAllMethods(txn, "setProtected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    if (p.args.length > 0 && p.args[0] != null) remember(p.args[0]);
                    logOnce("Transaction.setProtected -> false");
                }
            });
        } catch (Throwable ignored) { }

        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl", false, cl);
            XposedBridge.hookAllMethods(sc, "setProtected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    for (int i = 0; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) p.args[i] = Boolean.FALSE;
                    }
                    logOnce("SurfaceControl.setProtected -> false");
                }
            });
        } catch (Throwable ignored) { }

        // ---- 3. View 级敏感标记（Android 15+）---- 通用模式起才处理
        if (cfg.general()) {
            try {
                int notSensitive = -1;
                try {
                    notSensitive = android.view.View.class
                            .getField("CONTENT_SENSITIVITY_NOT_SENSITIVE").getInt(null);
                } catch (Throwable ignored) { }
                if (notSensitive >= 0) {
                    final int v = notSensitive;
                    XposedBridge.hookAllMethods(android.view.View.class, "setContentSensitivity",
                            new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam p) {
                                    if (p.args != null && p.args.length > 0) {
                                        p.args[0] = v;
                                        logOnce("View.setContentSensitivity -> notSensitive");
                                    }
                                }
                            });
                }
            } catch (Throwable ignored) { }
        }

        // ---- 4. setZOrderOnTop 降级：只有实验模式才动 ----
        // 正常应用里这个属性是很正经的（相机预览、悬浮播放器都靠它），
        // 全局改 false 会改变显示层级，所以单独关在实验模式里。
        if (cfg.experiment()) {
            try {
                XposedBridge.hookAllMethods(android.view.SurfaceView.class, "setZOrderOnTop",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam p) {
                                if (p.args != null && p.args.length > 0
                                        && Boolean.TRUE.equals(p.args[0])) {
                                    p.args[0] = Boolean.FALSE;
                                    logOnce("SurfaceView.setZOrderOnTop true->false");
                                }
                            }
                        });
            } catch (Throwable ignored) { }
        }
    }

    // ---------------- 内容层触发器（通用模式） ----------------

    /**
     * 圆点按钮 + 三段式快门。都注入在 Activity 的 decorView 上，与具体应用无关，
     * 所以不再需要知道目标应用的内部结构。
     *
     * 代价（界面上也写明了）：圆点是真实 View，会被系统截屏/录屏拍进去；
     * 极少数应用会检测多出来的 View。所以默认关闭，开关由用户自己开。
     */
    private void hookUi(ClassLoader cl, final Config cfg) {
        try {
            Class<?> ins = Class.forName("android.app.Instrumentation", false, cl);
            XposedBridge.hookAllMethods(ins, "callActivityOnResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0
                            && p.args[0] instanceof android.app.Activity) {
                        ViewShot.attach((android.app.Activity) p.args[0], CFG);
                    }
                }
            });
            XposedBridge.hookAllMethods(ins, "callActivityOnPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    ViewShot.detach();
                }
            });
            xlog("ui: instrumentation hooks installed");
        } catch (Throwable t) {
            xlog("ui instrumentation: " + t);
        }
    }

    /** 巡逻代际：新的一轮开始时，旧的那轮自动退出，避免重复叠加 */
    private static final java.util.concurrent.atomic.AtomicInteger GEN =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 一轮 30 次 × 800ms ≈ 24 秒，每次 Activity.onResume 都会重开一轮 */
    private static void startPeriodicSweep() {
        final int my = GEN.incrementAndGet();
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final int[] n = {0};
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (GEN.get() != my) return;
                try {
                    int hit = sweepAllWindows();
                    if (hit > 0) logOnce("patrol hit " + hit);
                } catch (Throwable ignored) { }
                if (++n[0] < 30) h.postDelayed(this, 800);
            }
        };
        h.postDelayed(r, 800);
    }

    /** 对一个 SurfaceView 连打几枪：secure 一旦被 native 设上，只能靠事务覆盖回来 */
    private static void scheduleSweep(final android.view.SurfaceView sv) {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final int[] delays = {0, 60, 200, 500, 1200, 2500};
        for (final int d : delays) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    forceUnsecure(sv);
                }
            }, d);
        }
    }

    /** 每秒扫一次所有窗口里的 SurfaceView，持续 20 次 */
    private static int sweepAllWindows() {
        int n = 0;
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            if (inst == null) return 0;
            Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object viewsObj = f.get(inst);
            if (!(viewsObj instanceof List)) return 0;
            List<?> views = (List<?>) viewsObj;
            Object[] copy;
            synchronized (views) {
                copy = views.toArray();
            }
            for (Object o : copy) {
                if (o instanceof android.view.View) n += sweepView((android.view.View) o);
            }
        } catch (Throwable ignored) { }
        return n;
    }

    private static int sweepView(android.view.View v) {
        int n = 0;
        if (v instanceof android.view.SurfaceView) {
            forceUnsecure((android.view.SurfaceView) v);
            n++;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) n += sweepView(g.getChildAt(i));
        }
        return n;
    }

    private static void forceUnsecure(android.view.SurfaceView sv) {
        // 先把 Java 侧的 mSecure 拨回 false，避免后续 updateSurface 又按 secure 重建
        try {
            Field f = android.view.SurfaceView.class.getDeclaredField("mSecure");
            f.setAccessible(true);
            f.setBoolean(sv, false);
        } catch (Throwable ignored) { }

        Object sc = surfaceControlOf(sv);
        if (sc != null) {
            remember(sc);
            unsecureSC(sc);
        }
    }

    private static Object surfaceControlOf(android.view.SurfaceView sv) {
        try {
            Method m = android.view.SurfaceView.class.getDeclaredMethod("getSurfaceControl");
            m.setAccessible(true);
            Object sc = m.invoke(sv);
            if (sc != null) return sc;
        } catch (Throwable ignored) { }
        try {
            Field f = android.view.SurfaceView.class.getDeclaredField("mSurfaceControl");
            f.setAccessible(true);
            return f.get(sv);
        } catch (Throwable ignored) { }
        return null;
    }

    /** 对任意 SurfaceControl 提交一个 setSecure(false) 事务 */
    private static void unsecureSC(Object sc) {
        try {
            Class<?> txnCls = Class.forName("android.view.SurfaceControl$Transaction");
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Object txn = txnCls.getDeclaredConstructor().newInstance();
            Method setSecure = txnCls.getMethod("setSecure", scCls, boolean.class);
            setSecure.invoke(txn, sc, false);
            txnCls.getMethod("apply").invoke(txn);
            logOnce("unsecureSC ok");
        } catch (Throwable t) {
            logOnce("unsecureSC fail " + t.getClass().getSimpleName());
        }
    }

    // ---------------- system_server ----------------

    private void hookSystemServer(ClassLoader cl) {
        // 10. WMS 的三个入口，before + after 各清一次
        //     注意：参数是 WindowState 而不是 LayoutParams，flags 藏在它的 mAttrs 里，
        //     之前的 stripParamArgs 只认 LayoutParams，所以 system_server 侧一次都没清到。
        try {
            Class<?> wms = Class.forName("com.android.server.wm.WindowManagerService", false, cl);
            for (String m : new String[]{"addWindow", "relayoutWindow", "setWindowFlags"}) {
                try {
                    XposedBridge.hookAllMethods(wms, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            clearWindowArgs(p);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            clearWindowArgs(p);
                        }
                    });
                } catch (Throwable ignored) { }
            }
            xlog("wms hooks installed");
        } catch (Throwable t) {
            xlog("wms: " + t);
        }

        hookScreenCapturePipeline(cl);
        hookCaptureObservers(cl);
        hookBlackoutPermission(cl);
        hookVendorSecureChecks(cl);

        // 11. WindowState.isSecureLocked() 直接判 false
        //     截图链路里判断"这块区域能不能截"最终会落到它身上，比改 flags 更硬。
        //     但 Surface 创建 / relayout 阶段要保留原始 secure 判断，避免改变图层创建结果；
        //     只在截屏查询阶段放开非保留窗口。
        try {
            Class<?> ws = Class.forName("com.android.server.wm.WindowState", false, cl);
            for (String m : new String[]{"isSecureLocked", "isSecure"}) {
                try {
                    XposedBridge.hookAllMethods(ws, m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            // 银行/支付宝/微信这类窗口必须原样保留，否则等于把它们也放开了
                            if (isKeptWindow(p.thisObject)) return;
                            if (inSurfaceCreationCall()) return;
                            p.setResult(Boolean.FALSE);
                            logOnce("WindowState." + m + " -> false");
                        }
                    });
                } catch (Throwable ignored) { }
            }
            xlog("windowstate hooks installed");
        } catch (Throwable t) {
            xlog("windowstate: " + t);
        }
    }

    // ---------------- system_server：截屏 / 录屏链路 ----------------

    /**
     * Hook Display / Layer 捕获参数。应用进程侧只能改 SurfaceControl 属性；
     * 系统截屏、MediaProjection 和 screencap 最终仍会在 system_server / SurfaceFlinger
     * 侧根据 CaptureArgs 决定是否跳过 secure 图层。这里把 secure 图层纳入捕获结果。
     */
    private void hookScreenCapturePipeline(ClassLoader cl) {
        String captureClass;
        if (Build.VERSION.SDK_INT >= 36) {
            captureClass = "android.window.ScreenCaptureInternal";
        } else if (Build.VERSION.SDK_INT >= 34) {
            captureClass = "android.window.ScreenCapture";
        } else {
            captureClass = "android.view.SurfaceControl";
        }

        try {
            Class<?> capture = Class.forName(captureClass, false, cl);
            String[] methods = {
                    "nativeCaptureDisplay", "nativeCaptureLayers",
                    "captureDisplay", "captureLayers"
            };
            for (String method : methods) {
                try {
                    XposedBridge.hookAllMethods(capture, method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            clearSecureCaptureArgs(p.args);
                        }
                    });
                } catch (Throwable ignored) { }
            }
            xlog("screen capture pipeline hooks installed");
        } catch (Throwable t) {
            xlog("screen capture pipeline: " + t);
        }
    }

    /** 注册截屏观察器 / 录屏回调后直接吞掉，避免系统回调把 secure 状态反馈给应用。 */
    private void hookCaptureObservers(ClassLoader cl) {
        try {
            Class<?> atms = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl);
            XposedBridge.hookAllMethods(atms, "registerScreenCaptureObserver", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(null);
                    logOnce("registerScreenCaptureObserver swallowed");
                }
            });
        } catch (Throwable t) {
            xlog("screen capture observer: " + t);
        }

        try {
            Class<?> wms = Class.forName("com.android.server.wm.WindowManagerService", false, cl);
            XposedBridge.hookAllMethods(wms, "registerScreenRecordingCallback", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.FALSE);
                    logOnce("screen recording callback swallowed");
                }
            });
        } catch (Throwable t) {
            xlog("screen recording callback: " + t);
        }
    }

    /** Android 13 及更早：把 blackout 内容捕获权限检查改走 frame buffer 读取权限。 */
    private void hookBlackoutPermission(ClassLoader cl) {
        if (Build.VERSION.SDK_INT >= 34) return;
        try {
            Class<?> ams = Class.forName("com.android.server.am.ActivityManagerService", false, cl);
            XposedBridge.hookAllMethods(ams, "checkPermission", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length == 0) return;
                    if ("android.permission.CAPTURE_BLACKOUT_CONTENT".equals(p.args[0])) {
                        p.args[0] = "android.permission.READ_FRAME_BUFFER";
                        logOnce("blackout permission -> READ_FRAME_BUFFER");
                    }
                }
            });
        } catch (Throwable t) {
            xlog("blackout permission: " + t);
        }
    }

    /** 厂商 ROM 在 system_server 里的私有 secure 判断；方法不存在时静默跳过。 */
    private void hookVendorSecureChecks(ClassLoader cl) {
        // AOSP / 厂商共用的截图硬件缓冲：是否包含 secure 图层。
        String bufferClass;
        if (Build.VERSION.SDK_INT >= 36) {
            bufferClass = "android.window.ScreenCaptureInternal$ScreenshotHardwareBuffer";
        } else if (Build.VERSION.SDK_INT >= 34) {
            bufferClass = "android.window.ScreenCapture$ScreenshotHardwareBuffer";
        } else {
            bufferClass = "android.view.SurfaceControl$ScreenshotHardwareBuffer";
        }
        vendorHook(cl, bufferClass, "containsSecureLayers", Boolean.FALSE);

        // ColorOS / OPlus 截图硬件缓冲。
        vendorHook(cl,
                "com.oplus.screenshot.OplusScreenCapture$ScreenshotHardwareBuffer",
                "containsSecureLayers", Boolean.FALSE);

        // ColorOS / OPlus 长截图窗口的 secure 判断。
        vendorHook(cl,
                "com.android.server.wm.OplusLongshotMainWindow",
                "hasSecure", Boolean.FALSE);

        // One UI：窗口是否允许作为截屏目标。
        vendorHook(cl,
                "com.android.server.wm.WmScreenshotController",
                "canBeScreenshotTarget", Boolean.TRUE);

        // HyperOS：显示是否禁止被捕获。
        vendorHook(cl,
                "com.android.server.wm.WindowManagerServiceImpl",
                "notAllowCaptureDisplay", Boolean.FALSE);
    }

    private void vendorHook(ClassLoader cl, String className, String method, Object result) {
        try {
            Class<?> cls = Class.forName(className, false, cl);
            XposedBridge.hookAllMethods(cls, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(result);
                    logOnce(className + "." + method + " -> " + result);
                }
            });
        } catch (Throwable ignored) { }
    }

    /** OPlus 录屏进程里注册的 secure SF 事件监控；非目标 tag / listener 原样放行。 */
    private void hookOplusRecorderMonitor(ClassLoader cl) {
        try {
            Class<?> monitor = Class.forName("com.oplus.display.OplusInfoMonitor", false, cl);
            XposedBridge.hookAllMethods(monitor, "registerSfEvent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length < 3 || p.args[0] == null || p.args[2] == null) return;
                    Object listener = p.args[0];
                    Object tag = p.args[2];
                    if ("com.oplus.screenrecordersecure".equals(String.valueOf(tag))
                            && listener.getClass().getName().startsWith("com.oplus.screenrecorder.")) {
                        p.setResult(null);
                        logOnce("OPlus recorder secure monitor swallowed");
                    }
                }
            });
        } catch (Throwable t) {
            xlog("oplus recorder monitor: " + t);
        }
    }

    private static void clearSecureCaptureArgs(Object[] args) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg == null) continue;
            if (!arg.getClass().getName().contains("CaptureArgs")) continue;
            try {
                if (Build.VERSION.SDK_INT >= 36) {
                    Field f = findField(arg.getClass(), "mSecureContentPolicy");
                    if (f != null) {
                        f.setAccessible(true);
                        f.setInt(arg, 1); // SECURE_CONTENT_POLICY_ALLOW
                        logOnce("CaptureArgs.mSecureContentPolicy=ALLOW");
                    }
                } else {
                    Field f = findField(arg.getClass(), "mCaptureSecureLayers");
                    if (f != null) {
                        f.setAccessible(true);
                        f.setBoolean(arg, true);
                        logOnce("CaptureArgs.mCaptureSecureLayers=true");
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /** 识别 Surface 创建调用栈；这些阶段不覆盖原始 secure 判断。 */
    private static boolean inSurfaceCreationCall() {
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        for (StackTraceElement element : stack) {
            String method = element.getMethodName();
            if (method == null) continue;
            if (method.equals("setInitialSurfaceControlProperties")
                    || method.equals("createSurfaceLocked")) {
                return true;
            }
        }
        return false;
    }

    /** 参数里如果带 WindowState，就把它的 mAttrs.flags 里的 SECURE 位清掉 */
    private static void clearWindowArgs(XC_MethodHook.MethodHookParam p) {
        stripParamArgs(p);
        for (Object a : p.args) {
            if (a == null) continue;
            String cn = a.getClass().getName();
            if (!cn.equals("com.android.server.wm.WindowState")) continue;
            if (isKeptWindow(a)) continue;
            try {
                WindowManager.LayoutParams wl = attrsOf(a);
                if (wl != null) {
                    wl.flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
                    logOnce("WindowState.mAttrs flag cleared");
                }
            } catch (Throwable ignored) { }
        }
    }

    private static WindowManager.LayoutParams attrsOf(Object windowState) {
        try {
            Field f = windowState.getClass().getDeclaredField("mAttrs");
            f.setAccessible(true);
            Object lp = f.get(windowState);
            if (lp instanceof WindowManager.LayoutParams) return (WindowManager.LayoutParams) lp;
        } catch (Throwable ignored) { }
        return null;
    }

    /** 这个窗口是不是属于保留名单（银行/支付/密码管理器） */
    private static boolean isKeptWindow(Object windowState) {
        try {
            WindowManager.LayoutParams wl = attrsOf(windowState);
            return wl != null && keep(wl.packageName);
        } catch (Throwable ignored) {
            return true;   // 拿不到就当作要保护，宁可不截也不误伤
        }
    }

    // ---------------- utils ----------------

    private static String PKG = "";
    private static final java.util.HashMap<String, Integer> HITS = new java.util.HashMap<String, Integer>();

    /** 见过的 SurfaceControl（弱引用，surface 回收后自动出队） */
    private static final java.util.Map<Object, Boolean> KNOWN =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, Boolean>());
    private static volatile long LAST_PATCH = 0;

    private static void remember(Object sc) {
        if (sc == null) return;
        try { KNOWN.put(sc, Boolean.TRUE); } catch (Throwable ignored) { }
    }

    /** 双写：LSPosed 日志 + logcat + shots/log.txt（不依赖 logcat，缓冲区被冲掉也能查） */
    private static void xlog(String msg) {
        try {
            XposedBridge.log("[NoFlagSecure] " + msg);
        } catch (Throwable ignored) { }
        try {
            android.util.Log.i("NoFlagSecure", msg);
        } catch (Throwable ignored) { }
        try {
            ViewShot.hookLog(msg);
        } catch (Throwable ignored) { }
    }

    /**
     * 每个（包名, hook 点）组合最多记 3 条。
     * 早先只按 hook 点计数，system_server 里前 3 条被 com.oplus.athena 之类的系统进程
     * 占满，导致目标应用明明命中了却什么都看不到 —— 那是误判来源，这里按包名分开计数。
     */
    private static synchronized void logOnce(String where) {
        String key = PKG + "|" + where;
        Integer n = HITS.get(key);
        int c = (n == null) ? 0 : n;
        if (c < 3) {
            HITS.put(key, c + 1);
            xlog(PKG + " -> " + where);
        }
    }

    private static void stripIntArgs(XC_MethodHook.MethodHookParam p) {
        for (int i = 0; i < p.args.length; i++) {
            if (p.args[i] instanceof Integer) {
                p.args[i] = ((Integer) p.args[i]) & ~WindowManager.LayoutParams.FLAG_SECURE;
            }
        }
    }

    /** 扫参数，找出 LayoutParams 并清 SECURE 位 */
    private static void stripParamArgs(XC_MethodHook.MethodHookParam p) {
        for (Object a : p.args) {
            if (a instanceof WindowManager.LayoutParams) {
                ((WindowManager.LayoutParams) a).flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
            }
        }
    }

    private interface HookFactory { XC_MethodHook make(); }

    private static void hookAll(Class<?> clazz, String[] methods, HookFactory f) {
        for (String m : methods) {
            try {
                XposedBridge.hookAllMethods(clazz, m, f.make());
            } catch (Throwable t) {
                xlog(clazz.getSimpleName() + "." + m + ": " + t);
            }
        }
    }
}
