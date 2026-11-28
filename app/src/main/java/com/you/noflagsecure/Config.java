package com.you.noflagsecure;

import android.content.Context;
import android.content.SharedPreferences;

import de.robv.android.xposed.XSharedPreferences;

/**
 * 三种模式的配置。
 *
 * 存放：模块自己的 SharedPreferences("nfs")，界面写、被注入的进程用 XSharedPreferences 读
 * （LSPosed 会把模块 prefs 透给 hook 进程，不需要 world-readable）。
 *
 * 模式分层原则：往后每一层只"加"能力，不改变前一层的行为，出问题可以逐层退回。
 */
public final class Config {

    public static final String PKG = "com.you.noflagsecure";
    public static final String PREF = "nfs";
    public static final String KEY_MODE = "mode";
    public static final String KEY_SLIDER = "slider";
    public static final String KEY_BUTTON = "button";

    /** 简单：只解 secure / skipScreenshot / protected，看不见任何界面元素 */
    public static final int MODE_SIMPLE = 0;
    /** 通用：简单 + 圆点按钮 + 三段式快门（各自可关） */
    public static final int MODE_GENERAL = 1;
    /** 实验：通用 + setZOrderOnTop 降级 + 全量巡逻，副作用最大 */
    public static final int MODE_EXPERIMENT = 2;

    public final int mode;
    public final boolean slider;
    public final boolean button;

    private Config(int mode, boolean slider, boolean button) {
        this.mode = (mode < 0 || mode > 2) ? MODE_SIMPLE : mode;
        this.slider = slider;
        this.button = button;
    }

    public boolean general() { return mode >= MODE_GENERAL; }

    public boolean experiment() { return mode >= MODE_EXPERIMENT; }

    /** 被注入进程里读配置。读不到就退回简单模式，绝不因为配置缺失而放大权限 */
    public static Config read() {
        try {
            XSharedPreferences p = new XSharedPreferences(PKG, PREF);
            p.reload();
            return new Config(
                    p.getInt(KEY_MODE, MODE_SIMPLE),
                    p.getBoolean(KEY_SLIDER, false),
                    p.getBoolean(KEY_BUTTON, false));
        } catch (Throwable ignored) {
            return new Config(MODE_SIMPLE, false, false);
        }
    }

    /** 界面写入 */
    public static SharedPreferences writable(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private Config() { this(MODE_SIMPLE, false, false); }

    public static String name(int mode) {
        switch (mode) {
            case MODE_GENERAL: return "通用模式";
            case MODE_EXPERIMENT: return "实验模式";
            default: return "简单模式";
        }
    }

    /** 每个模式的能力 / 风险 / 开销，界面里直接显示，不藏 */
    public static String describe(int mode, boolean slider, boolean button) {
        StringBuilder sb = new StringBuilder();
        switch (mode) {
            case MODE_GENERAL:
                sb.append("【能力】简单模式全部能力");
                if (button) sb.append(" + 屏幕右下角「截」圆点");
                if (slider) sb.append(" + 三段式静音键截屏");
                sb.append("\n【风险】");
                sb.append(button ? "圆点会浮在界面最上层，可能被应用自己的截图/录屏拍进去；极少数应用会检测多出来的 View。" : "无额外风险，与简单模式相同。");
                sb.append(slider ? " 滑块每次拨到静音都会截一张，打字或游戏时可能误触。" : "");
                sb.append("\n【开销】");
                sb.append(button ? "每个前台界面多 1 个 View，可忽略；" : "");
                sb.append(slider ? "每个进程多 2 个监听（ContentObserver + 广播），常驻但极轻；" : "");
                sb.append("截屏时 1 帧 View 树软件绘制（含 1 张全屏 Bitmap）。");
                break;
            case MODE_EXPERIMENT:
                sb.append("【能力】通用模式全部能力 + setZOrderOnTop 强制降级 + 全量窗口巡逻（每 800ms 扫一次，持续 24 秒）");
                sb.append("\n【风险】最高。setZOrderOnTop 改成 false 会让某些应用的悬浮 SurfaceView（相机预览、悬浮播放器、部分游戏）显示层级改变，可能出现被遮挡或黑块；巡逻会增加主线程占用，低端机上可能掉帧。");
                sb.append("\n【开销】主线程每 800ms 遍历一次窗口树，持续 24 秒；其余同通用模式。");
                break;
            default:
                sb.append("【能力】解除窗口 FLAG_SECURE、图层 setSecure、setProtected、setSkipScreenshot，让系统截屏和录屏能拿到画面。");
                sb.append("\n【风险】最低。不改任何显示属性，不注入任何 View，界面与原生完全一致。");
                sb.append("\n【开销】仅在窗口创建/切换时执行几次属性写入，无常驻线程、无常驻监听。");
                break;
        }
        return sb.toString();
    }
}
