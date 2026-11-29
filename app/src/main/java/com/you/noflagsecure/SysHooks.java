package com.you.noflagsecure;

import android.os.Build;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * system_server 与 OEM 截屏进程里的 hook。
 *
 * 和 App 侧的分工：
 *   App 侧（MainHook）管“这个应用自己设了哪些限制”，按作用域逐包生效，能靠包名放行银行；
 *   系统侧（这里）管“系统在截屏/录屏时认不认这些限制”，一次装全系统生效，拿不到请求者包名。
 *
 * 所以凡是“放行”性质的开关（截屏管线、录屏虚拟屏）都默认关闭，并且必须让用户看见代价。
 */
final class SysHooks {

    private SysHooks() { }

    /** 这些包不是普通应用，装错了会互相打架，单独走 OEM 分支 */
    /** 截屏相关类在这三个地方之一，按新到旧试 */
    private static final String[] CAPTURE_CLASSES = {
            "android.window.ScreenCaptureInternal",
            "android.window.ScreenCapture",
            "android.view.SurfaceControl",
    };

    private static final String[] OEM_PKGS = {
            "com.android.systemui",
            "com.miui.screenshot",
            "com.oplus.screenshot",
            "com.oplus.appplatform",
            "com.oplus.screenrecorder",
            "com.flyme.systemuiex",
    };

    static boolean isOemProcess(String pkg) {
        for (String p : OEM_PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    // ---------------- 入口 ----------------

    static void install(ClassLoader cl, Config cfg) {
        Deopt.run(cl);
        hookWindowState(cl);
        hookWmsAttrs(cl);
        hookScreenCapture(cl, cfg);
        hookScreenshotBuffer(cl);
        hookOemServer(cl);
        if (cfg.record) hookVirtualDisplay(cl);
        if (cfg.detect) hookDetection(cl);
    }

    /** SystemUI / 各家截屏 App：截屏动作在这里发生，也要挂一遍 */
    static void installOemApp(ClassLoader cl, String pkg, Config cfg) {
        hookScreenCapture(cl, cfg);
        hookScreenshotBuffer(cl);
        switch (pkg) {
            case "com.oplus.screenshot":
                hookOplusCaptureArgs(cl);
                hookOplusBuffer(cl);
                break;
            case "com.oplus.screenrecorder":
                hookOplusBuffer(cl);
                hookOplusInfoMonitor(cl);
                break;
            default:
                break;
        }
    }

    // ---------------- 窗口判定 ----------------

    /**
     * WindowState#isSecureLocked()：截屏链路判断“这块区域能不能截”最终落到它身上。
     *
     * 恒返回 false 是主路线——窗口根本不被认作 secure，截屏天然成功。
     * 截屏管线放行是叠加在上面的兜底：只处理“还有残留 secure 层”的情况，不替代这里。
     */
    private static void hookWindowState(ClassLoader cl) {
        Class<?> ws = HookUtil.cls(cl, "com.android.server.wm.WindowState");
        if (ws == null) {
            HookUtil.logOnce("WindowState 不存在");
            return;
        }
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (HookUtil.isKeptWindow(p.thisObject)) return;
                // 建层阶段保留原值：此刻返回 false 会让图层从创建起就不带 secure 标记，
                // 影响的不只是截屏，还有投屏、DRM、录制通路。截屏查询阶段再放开即可。
                if (inSurfaceCreationCall()) return;
                p.setResult(Boolean.FALSE);
                HookUtil.logOnce("WindowState.isSecureLocked -> false");
            }
        };
        HookUtil.hookMethods(ws, "isSecureLocked", cb);
        HookUtil.hookMethods(ws, "isSecure", cb);
    }

    private static void hookWmsAttrs(ClassLoader cl) {
        Class<?> wms = HookUtil.cls(cl, "com.android.server.wm.WindowManagerService");
        if (wms == null) return;
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                HookUtil.clearWindowArgs(p);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                HookUtil.clearWindowArgs(p);
            }
        };
        HookUtil.hookMethods(wms, "addWindow", cb);
        HookUtil.hookMethods(wms, "relayoutWindow", cb);
        HookUtil.hookMethods(wms, "setWindowFlags", cb);
    }

    // ---------------- 截屏管线 ----------------

    /**
     * 分辨率最高的那一层：不问 App 设了什么，直接让截屏请求把 secure 层也带上。
     *
     *   A14  android.window.ScreenCapture#nativeCaptureDisplay/nativeCaptureLayers
     *        CaptureArgs.mCaptureSecureLayers = true
     *   A16  android.window.ScreenCaptureInternal，字段换成 mSecureContentPolicy = 1
     *   A13- android.view.SurfaceControl#nativeCapture*
     *
     * 它是兜底而不是替代：主路线已经把窗口的 secure 拆掉了，这里只处理“拆不掉的残留层”。
     * 代价：这一层拿不到“谁在请求截图”，无法按包名放行，残留的银行界面也会被带上。
     * 故默认关闭，界面上用红字写明。
     */
    private static void hookScreenCapture(ClassLoader cl, final Config cfg) {
        if (!cfg.captureBypass) return;

        // A16.1 叫 ScreenCaptureInternal，A14/15 叫 ScreenCapture，A13 及以前在 SurfaceControl 上。
        // 版本号不一定对得上（36.0 还是老的），所以三个都试，谁在就用谁。
        Class<?> c = null;
        Field f = null;
        String base = null;
        for (String cand : CAPTURE_CLASSES) {
            Class<?> k = HookUtil.cls(cl, cand);
            if (k == null) continue;
            Class<?> argsCls = HookUtil.cls(cl, cand + "$CaptureArgs");
            if (argsCls == null) continue;
            Field field = HookUtil.field(argsCls, "mCaptureSecureLayers");
            if (field == null) field = HookUtil.field(argsCls, "mSecureContentPolicy");
            if (field == null) continue;
            c = k;
            f = field;
            base = cand;
            break;
        }
        if (c == null || f == null) {
            HookUtil.logOnce("ScreenCapture 不可用");
            return;
        }
        final Field field = f;
        final boolean isBool = (field.getType() == boolean.class);
        final int allow = isBool ? 0 : securePolicyAllow(HookUtil.cls(cl, base));
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0 || p.args[0] == null) return;
                try {
                    if (isBool) field.setBoolean(p.args[0], true);
                    else field.setInt(p.args[0], allow);
                    HookUtil.logOnce("CaptureArgs 包含 secure 层");
                } catch (Throwable ignored) { }
            }
        };
        HookUtil.hookMethods(c, "nativeCaptureDisplay", cb);
        HookUtil.hookMethods(c, "nativeCaptureLayers", cb);
    }

    /**
     * A16 把布尔字段换成了枚举 mSecureContentPolicy。优先读类里的
     * SECURE_CONTENT_POLICY_ALLOW 常量，读不到才回退 —— 不要硬编码数字，
     * 不同分支里 1 可能是 SECURE_ONLY，写错只会静默无效。
     */
    private static int securePolicyAllow(Class<?> owner) {
        if (owner != null) {
            try {
                return owner.getDeclaredField("SECURE_CONTENT_POLICY_ALLOW").getInt(null);
            } catch (Throwable ignored) { }
        }
        HookUtil.logOnce("SecureContentPolicy 常量缺失，回退 2");
        return 2;
    }

    /** 建层调用栈：这几个方法里 isSecureLocked 的返回值会参与图层创建，不能篡改 */
    private static boolean inSurfaceCreationCall() {
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        for (StackTraceElement e : st) {
            String m = e.getMethodName();
            if ("createSurfaceLocked".equals(m) || "setInitialSurfaceControlProperties".equals(m)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 截屏结果的“含安全层”判定。返回 false 才不会让上层直接放弃合成，
     * 也顺带让 SystemUI 不弹“无法截取”的提示。
     */
    static void hookScreenshotBuffer(ClassLoader cl) {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        };
        for (String base : CAPTURE_CLASSES) {
            HookUtil.hookMethods(HookUtil.cls(cl, base + "$ScreenshotHardwareBuffer"),
                    "containsSecureLayers", cb);
        }
    }

    // ---------------- 录屏 ----------------

    /**
     * MediaProjection 走的是虚拟屏，虚拟屏本身不标 secure 就拿不到 secure 层的内容，
     * 表现就是“截图正常、录屏全黑/全白”。这里把虚拟屏强制标成 secure。
     */
    private static void hookVirtualDisplay(ClassLoader cl) {
        int sdk = Build.VERSION.SDK_INT;

        Class<?> dc = (sdk >= 34)
                ? HookUtil.cls(cl, "com.android.server.display.DisplayControl")
                : HookUtil.cls(cl, "android.view.SurfaceControl");
        if (dc != null) {
            XC_MethodHook cb = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null) return;
                    for (int i = 1; i < p.args.length; i++) {
                        if (p.args[i] instanceof Boolean) {
                            p.args[i] = Boolean.TRUE;
                            HookUtil.logOnce("虚拟屏 -> secure");
                            return;
                        }
                    }
                }
            };
            HookUtil.hookMethods(dc, sdk >= 35 ? "createVirtualDisplay" : "createDisplay", cb);
        }

        Class<?> vda = HookUtil.cls(cl, "com.android.server.display.VirtualDisplayAdapter");
        if (vda == null) return;

        int secure = 4;   // DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE
        Class<?> dm = HookUtil.cls(cl, "android.hardware.display.DisplayManager");
        try {
            Field f = dm.getField("VIRTUAL_DISPLAY_FLAG_SECURE");
            secure = f.getInt(null);
        } catch (Throwable ignored) { }
        final int bit = secure;

        HookUtil.hookMethods(vda, "createVirtualDisplayLocked", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                // 按签名找唯一的 int 形参（flags），不要瞎猜“第一个 Integer”
                Class<?>[] types;
                try {
                    types = ((Method) p.method).getParameterTypes();
                } catch (Throwable t) {
                    return;
                }
                for (int i = 0; i < types.length && i < p.args.length; i++) {
                    if (types[i] == int.class && p.args[i] instanceof Integer) {
                        p.args[i] = ((Integer) p.args[i]) | bit;
                        HookUtil.logOnce("VirtualDisplayAdapter flags |= SECURE");
                    }
                }
            }
        });
    }

    // ---------------- 截屏 / 录屏检测 ----------------

    /**
     * Android 14 起，App 可以注册“有人正在截我”的回调；不少应用收到通知后立刻黑屏或藏内容。
     * Android 15 起同样有录屏回调。把注册接口挡掉，App 就收不到通知。
     *
     * 这只挡官方回调，不挡 App 自己用别的方式探测（比如读 /proc、hook 自己）。
     */
    private static void hookDetection(ClassLoader cl) {
        int sdk = Build.VERSION.SDK_INT;

        if (sdk >= 34) {
            Class<?> atms = HookUtil.cls(cl, "com.android.server.wm.ActivityTaskManagerService");
            HookUtil.hookMethods(atms, "registerScreenCaptureObserver", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    p.setResult(null);      // void 方法：setResult 即跳过原方法
                    HookUtil.logOnce("registerScreenCaptureObserver 已挡");
                }
            });
        }

        if (sdk >= 35) {
            Class<?> wms = HookUtil.cls(cl, "com.android.server.wm.WindowManagerService");
            HookUtil.hookMethods(wms, "registerScreenRecordingCallback", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    // 这个方法返回 void，setResult 只用来跳过原方法；
                    // 别传 Boolean.FALSE，类型对不上时部分 LSPosed 版本会记一条警告
                    p.setResult(null);
                    HookUtil.logOnce("registerScreenRecordingCallback 已挡");
                }
            });
        }

        // Android 12–13：黑屏截取权限校验，直接换成普通读帧权限
        if (sdk >= 31 && sdk < 34) {
            Class<?> ams = HookUtil.cls(cl, "com.android.server.am.ActivityManagerService");
            HookUtil.hookMethods(ams, "checkPermission", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length == 0) return;
                    if ("android.permission.CAPTURE_BLACKOUT_CONTENT".equals(p.args[0])) {
                        p.args[0] = "android.permission.READ_FRAME_BUFFER";
                        HookUtil.logOnce("CAPTURE_BLACKOUT -> READ_FRAME_BUFFER");
                    }
                }
            });
        }
    }

    // ---------------- OEM ----------------

    private static void hookOemServer(ClassLoader cl) {
        int sdk = Build.VERSION.SDK_INT;

        // 小米 HyperOS
        if (sdk >= 34) {
            Class<?> c = HookUtil.cls(cl, "com.android.server.wm.WindowManagerServiceImpl");
            HookUtil.hookMethods(c, "notAllowCaptureDisplay", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.FALSE);
                }
            });
        }

        // 三星 One UI
        Class<?> one = HookUtil.cls(cl, "com.android.server.wm.WmScreenshotController");
        HookUtil.hookMethods(one, "canBeScreenshotTarget", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        });

        // OPPO / 一加 长截屏的 secure 判定
        Class<?> op = HookUtil.cls(cl, "com.android.server.wm.OplusLongshotMainWindow");
        HookUtil.hookMethods(op, "hasSecure", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        });
    }

    /** ColorOS 截屏 App 会给 CaptureArgs 带上 uid 做校验，-1 表示不校验 */
    private static void hookOplusCaptureArgs(ClassLoader cl) {
        Class<?> b = HookUtil.cls(cl, "com.oplus.screenshot.OplusScreenCapture$CaptureArgs$Builder");
        HookUtil.hookMethods(b, "setUid", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length > 0) p.args[0] = -1L;
                HookUtil.logOnce("Oplus CaptureArgs.setUid(-1)");
            }
        });
    }

    private static void hookOplusBuffer(ClassLoader cl) {
        Class<?> c = HookUtil.cls(cl, "com.oplus.screenshot.OplusScreenCapture$ScreenshotHardwareBuffer");
        HookUtil.hookMethods(c, "containsSecureLayers", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        });
    }

    /** 录屏器会订阅 SF 的 secure 事件，收到就停录；这里把这条订阅吞掉 */
    private static void hookOplusInfoMonitor(ClassLoader cl) {
        Class<?> c = HookUtil.cls(cl, "com.oplus.display.OplusInfoMonitor");
        HookUtil.hookMethods(c, "registerSfEvent", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length < 3) return;
                Object tag = p.args[2];
                Object listener = p.args[0];
                if ("com.oplus.screenrecordersecure".equals(tag) && listener != null
                        && listener.getClass().getName().startsWith("com.oplus.screenrecorder.")) {
                    p.setResult(null);
                    HookUtil.logOnce("Oplus screenrecordersecure 订阅已挡");
                }
            }
        });
    }

    // ---------------- 反优化 ----------------

    /**
     * isSecureLocked() 只有一行位运算，ART 极可能把它内联进调用方，hook 就永远不触发，
     * 而且日志里看不出来（只显示装了、没显示命中）。
     *
     * 做法不是去反优化它自己（内联已经发生），而是把“调用它的那几个方法”反优化，
     * 让 ART 重新编译调用点，从内联版退回真实调用。
     */
    static final class Deopt {

        /** api-82 的编译桩里没有这个方法，LSPosed 运行时才有，只能反射调用 */
        private static Method DEOPT;

        private Deopt() { }

        static void deoptOne(Method m) {
            try {
                if (DEOPT == null) {
                    DEOPT = XposedBridge.class.getMethod("deoptimizeMethod", java.lang.reflect.Member.class);
                }
                DEOPT.invoke(null, m);
            } catch (Throwable ignored) { }
        }

        static void run(ClassLoader cl) {
            deopt(cl, "com.android.server.wm.WindowStateAnimator", "createSurfaceLocked");
            deopt(cl, "com.android.server.wm.WindowManagerService", "relayoutWindow");

            for (int i = 0; i < 20; i++) {
                Class<?> l = HookUtil.cls(cl, "com.android.server.wm.RootWindowContainer$$ExternalSyntheticLambda" + i);
                deoptClass(l, "accept");
                Class<?> d = HookUtil.cls(cl, "com.android.server.wm.DisplayContent$" + i);
                deoptClass(d, "test");
            }
        }

        private static void deopt(ClassLoader cl, String cls, String... names) {
            deoptClass(HookUtil.cls(cl, cls), names);
        }

        private static void deoptClass(Class<?> c, String... names) {
            if (c == null) return;
            try {
                for (Method m : c.getDeclaredMethods()) {
                    for (String n : names) {
                        if (!m.getName().equals(n)) continue;
                        Deopt.deoptOne(m);
                    }
                }
            } catch (Throwable ignored) { }
        }
    }
}
