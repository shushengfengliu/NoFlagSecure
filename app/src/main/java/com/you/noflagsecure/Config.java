package com.you.noflagsecure;

import android.content.Context;
import android.content.SharedPreferences;

import de.robv.android.xposed.XSharedPreferences;

/**
 * 配置。
 *
 * 存放：模块自己的 SharedPreferences("nfs")，界面写、被注入的进程用 XSharedPreferences 读
 * （LSPosed 会把模块 prefs 透给 hook 进程，不需要 world-readable）。
 *
 * 只有一层：工作模式（简单 / 通用 / 实验），能力逐层叠加，系统侧和 App 侧都跟着模式走。
 * 之所以不拆成“应用侧 + 系统侧两套独立开关”，是因为那样界面上会出现互斥组合
 * （比如系统侧放行了、应用侧没拆），用户很难判断到底哪一项在起作用。
 *
 *  简单：App 侧拆安全性位 + 系统侧清窗口标志 + 挡检测回调
 *  通用：简单 + 圆点 / 三段式（可关）+ 录屏放行（可关）
 *  实验：通用 + setZOrderOnTop 降级 + 全量巡逻 + 截屏管线放行
 */
public final class Config {

    public static final String PKG = "com.you.noflagsecure";
    public static final String PREF = "nfs";
    public static final String KEY_MODE = "mode";
    public static final String KEY_SLIDER = "slider";
    public static final String KEY_BUTTON = "button";
    /** 通用模式子开关：录屏虚拟屏强制 secure，默认关 */
    public static final String KEY_RECORD = "sys_record";

    /** 简单：只解 secure / skipScreenshot / protected，看不见任何界面元素 */
    public static final int MODE_SIMPLE = 0;
    /** 通用：简单 + 圆点按钮 + 三段式快门（各自可关）+ 录屏放行（可关） */
    public static final int MODE_GENERAL = 1;
    /** 实验：通用 + setZOrderOnTop 降级 + 全量巡逻 + 截屏管线放行，副作用最大 */
    public static final int MODE_EXPERIMENT = 2;

    public final int mode;
    public final boolean slider;
    public final boolean button;

    /** 挡检测回调：所有模式恒开，它只影响“应用能不能收到通知”，不影响显示 */
    public final boolean detect;
    /** 录屏放行：通用模式起可用，由子开关控制 */
    public final boolean record;
    /** 截屏管线放行：只有实验模式开，全设备生效 */
    public final boolean captureBypass;

    private Config(int mode, boolean slider, boolean button, boolean record) {
        this.mode = (mode < 0 || mode > 2) ? MODE_SIMPLE : mode;
        boolean general = this.mode >= MODE_GENERAL;
        // 简单模式下即便 prefs 里留着 true 也不生效，避免切回简单模式后残留副作用
        this.slider = general && slider;
        this.button = general && button;
        this.detect = true;
        this.record = general && record;
        this.captureBypass = this.mode >= MODE_EXPERIMENT;
    }

    public boolean general() { return mode >= MODE_GENERAL; }

    public boolean experiment() { return mode >= MODE_EXPERIMENT; }

    /** 被注入进程里读配置。读不到就退回最简单、最保守的一套，绝不因为配置缺失而放大权限 */
    public static Config read() {
        try {
            XSharedPreferences p = new XSharedPreferences(PKG, PREF);
            p.reload();
            return new Config(
                    p.getInt(KEY_MODE, MODE_SIMPLE),
                    p.getBoolean(KEY_SLIDER, false),
                    p.getBoolean(KEY_BUTTON, false),
                    p.getBoolean(KEY_RECORD, false));
        } catch (Throwable ignored) {
            return new Config(MODE_SIMPLE, false, false, false);
        }
    }

    /** 界面写入 */
    public static SharedPreferences writable(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String name(int mode) {
        switch (mode) {
            case MODE_GENERAL: return "通用模式";
            case MODE_EXPERIMENT: return "实验模式";
            default: return "简单模式";
        }
    }

    /** 每个模式的能力 / 风险 / 开销，界面里直接显示，不藏 */
    public static String describe(int mode, boolean slider, boolean button, boolean record) {
        StringBuilder sb = new StringBuilder();
        boolean general = mode >= MODE_GENERAL;
        switch (mode) {
            case MODE_GENERAL:
                sb.append("【能力】简单模式全部能力");
                if (button) sb.append(" + 屏幕右下角「截」圆点");
                if (slider) sb.append(" + 三段式静音键截屏");
                if (record) sb.append(" + 录屏放行");
                sb.append("\n【风险】");
                sb.append(button ? "圆点会浮在界面最上层，可能被应用自己的截图/录屏拍进去；极少数应用会检测多出来的 View。" : "应用侧无额外风险。");
                sb.append(slider ? " 滑块每次拨到静音都会截一张，打字或游戏时可能误触。" : "");
                sb.append(record ? " 录屏放行会把虚拟屏标成安全屏，少数 ROM 上录屏行为会变，且录到的是整屏，含其他应用的 secure 界面。" : "");
                sb.append("\n【开销】");
                sb.append(button ? "每个前台界面多 1 个 View，可忽略；" : "");
                sb.append(slider ? "每个进程多 2 个监听（ContentObserver + 广播），常驻但极轻；" : "");
                sb.append("截屏时 1 帧 View 树软件绘制（含 1 张全屏 Bitmap）。");
                break;
            case MODE_EXPERIMENT:
                sb.append("【能力】通用模式全部能力 + setZOrderOnTop 强制降级 + 全量窗口巡逻（每 800ms 扫一次，持续 24 秒）+ 截屏管线放行");
                sb.append("\n【风险】最高。setZOrderOnTop 改成 false 会让某些应用的悬浮 SurfaceView（相机预览、悬浮播放器、部分游戏）显示层级改变，可能出现被遮挡或黑块；巡逻会增加主线程占用，低端机上可能掉帧；截屏管线放行作用于整台设备，这一层拿不到「谁在请求截图」，银行、支付的 secure 界面同样会被任何有录屏权限的应用录到。");
                sb.append("\n【开销】主线程每 800ms 遍历一次窗口树，持续 24 秒；其余同通用模式。");
                break;
            default:
                sb.append("【能力】解除窗口 FLAG_SECURE、图层 setSecure、setProtected、setSkipScreenshot；系统侧同步清窗口标志、放行窗口的 secure 判定；并挡住「有人正在截我」的官方回调（截屏 / 录屏检测）。");
                sb.append("\n【风险】最低。不改任何显示属性，不注入任何 View，界面与原生完全一致；检测拦截只让应用收不到通知，不影响显示和其他功能。");
                sb.append("\n【开销】仅在窗口创建/切换时执行几次属性写入，无常驻线程、无常驻监听。");
                break;
        }
        if (general) {
            sb.append("\n\n以上系统侧部分需在 LSPosed 里勾选「系统框架」（android），否则只生效应用侧部分。");
        }
        return sb.toString();
    }
}
