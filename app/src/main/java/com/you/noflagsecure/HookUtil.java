package com.you.noflagsecure;

import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * hook 的公共零件：日志、按名挂方法、反射读写字段、LayoutParams 拆位。
 *
 * 所有方法都吞异常 —— 在 system_server 里抛出去会直接带走整台设备的 UI。
 * 挂不上只记一条日志，不影响其它 hook 继续装。
 */
final class HookUtil {

    private static final String TAG = "NoFlagSecure";
    private static String PKG = "";
    private static final HashMap<String, Integer> HITS = new HashMap<String, Integer>();

    private HookUtil() { }

    static void setPkg(String p) { PKG = (p == null) ? "" : p; }

    static String pkg() { return PKG; }

    /** 三写：LSPosed 日志 + logcat + shots/log.txt（logcat 缓冲被冲掉也能查） */
    static void log(String msg) {
        try { XposedBridge.log("[NoFlagSecure] " + msg); } catch (Throwable ignored) { }
        try { android.util.Log.i(TAG, msg); } catch (Throwable ignored) { }
        try { ViewShot.hookLog(msg); } catch (Throwable ignored) { }
    }

    /** 每个（进程, hook 点）最多 3 条，避免刷屏淹没关键信息 */
    static synchronized void logOnce(String where) {
        String key = PKG + "|" + where;
        Integer n = HITS.get(key);
        int c = (n == null) ? 0 : n;
        if (c < 3) {
            HITS.put(key, c + 1);
            log(PKG + " -> " + where);
        }
    }

    static Class<?> cls(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按名字挂全部重载。不用 XposedBridge.hookAllMethods —— 它在“类里没有这个方法”时
     * 会抛 NoSuchMethodError，而我们在 system_server 里要一口气试十几个 ROM 私有类，
     * 每个都 try/catch 会把调用处写成灾难。
     */
    static int hookMethods(Class<?> c, String name, XC_MethodHook cb) {
        if (c == null) return 0;
        int n = 0;
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                if (m.isBridge() || m.isSynthetic()) continue;
                try {
                    XposedBridge.hookMethod(m, cb);
                    n++;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        if (n > 0) logOnce("hook " + c.getSimpleName() + "#" + name + " x" + n);
        else logOnce("miss " + c.getSimpleName() + "#" + name);
        return n;
    }

    /** 沿继承链找字段（SurfaceControl 之类经常把字段放在父类） */
    static Field field(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    static Object of(Object host, String fieldName) {
        if (host == null) return null;
        try {
            Field f = field(host.getClass(), fieldName);
            return (f == null) ? null : f.get(host);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean bool(Object host, String fieldName, boolean def) {
        Object v = of(host, fieldName);
        return (v instanceof Boolean) ? (Boolean) v : def;
    }

    // ---------------- FLAG_SECURE ----------------

    static void stripIntArgs(XC_MethodHook.MethodHookParam p) {
        if (p.args == null) return;
        for (int i = 0; i < p.args.length; i++) {
            if (p.args[i] instanceof Integer) {
                p.args[i] = ((Integer) p.args[i]) & ~WindowManager.LayoutParams.FLAG_SECURE;
            }
        }
    }

    static void stripParamArgs(XC_MethodHook.MethodHookParam p) {
        if (p.args == null) return;
        for (Object a : p.args) {
            if (a instanceof WindowManager.LayoutParams) {
                ((WindowManager.LayoutParams) a).flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
            }
        }
    }

    /** system_server 侧：参数是 WindowState，flags 藏在它的 mAttrs 里 */
    static void clearWindowArgs(XC_MethodHook.MethodHookParam p) {
        stripParamArgs(p);
        if (p.args == null) return;
        for (Object a : p.args) {
            if (a == null || !a.getClass().getName().equals("com.android.server.wm.WindowState")) continue;
            if (isKeptWindow(a)) continue;
            WindowManager.LayoutParams wl = attrsOf(a);
            if (wl != null && (wl.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                wl.flags &= ~WindowManager.LayoutParams.FLAG_SECURE;
                logOnce("WindowState.mAttrs flag cleared");
            }
        }
    }

    static WindowManager.LayoutParams attrsOf(Object windowState) {
        Object lp = of(windowState, "mAttrs");
        return (lp instanceof WindowManager.LayoutParams) ? (WindowManager.LayoutParams) lp : null;
    }

    /** 这个窗口是不是属于保留名单（银行/支付/密码管理器） */
    static boolean isKeptWindow(Object windowState) {
        try {
            WindowManager.LayoutParams wl = attrsOf(windowState);
            return wl == null || MainHook.keep(wl.packageName);
        } catch (Throwable ignored) {
            return true;   // 拿不到就当作要保护，宁可不截也不误伤
        }
    }
}
