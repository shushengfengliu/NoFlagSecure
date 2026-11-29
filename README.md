# NoFlagSecure

一个 LSPosed 模块。**让系统截屏、系统录屏、`screencap` 在那些"截出来是白的"应用里正常工作。**

不另存图片，不做屏幕录制，不改分辨率——它只做一件事：把应用用来挡截屏的那几个标志位改成关。

```
应用想设标志  →  NoFlagSecure 拦下并改为 false  →  系统截屏拿到真实画面
```

> 状态：`v2.1.0`。应用侧能力 Android 9+ 可用；系统侧能力（检测拦截 / 录屏放行）需 Android 12+。
> v1 在一加 17（Android 17 / ColorOS）实机验证过，v2 的系统侧部分尚未实机回归。

---

## 它解决什么问题

同一个现象——**屏幕看着完全正常，截出来一片白**——在 Android 上至少有 5 种不同的成因，症状几乎一样：

| 手段 | 有提示吗 | 层属性里能查出来吗 |
|---|---|---|
| `FLAG_SECURE` | 有，「禁止截屏」 | 能，`fl=0x2000` |
| `SurfaceView#setSecure(true)` | 有 | 能，`isSecure=true` |
| `SurfaceControl` 的 `setSecure` | 有 | 能 |
| `setProtected(true)` | 无 | 能，`hasProtectedContent=true` |
| **`setSkipScreenshot(true)`** | **无** | **查不出来，`dumpsys` 根本不打印** |
| `View#setContentSensitivity` | 无 | 查不出来 |

前四种能在 `dumpsys SurfaceFlinger` 里看到痕迹，普通模块只解 `FLAG_SECURE` 也能应付大部分应用。

第五种是 Android 14 新增的，语义就一句：**这一层不进任何 capture 输出**。它不黑屏、不弹提示、不影响你看屏幕，`isSecure` 和 `hasProtectedContent` 全是 `false`，buffer 真实存在、`frame` 一直在涨——**所有能查的字段都正常，但截出来就是白**。

本模块把上面六种全部覆盖。这也是它和常见「去 FLAG_SECURE」模块的主要区别。

---

## 三种模式

模式是**能力叠加**，不是三套代码：简单 ⊂ 通用 ⊂ 实验。出问题逐层退回。

| | 简单（默认） | 通用 | 实验 |
|---|---|---|---|
| **应用侧** | 窗口 `FLAG_SECURE` + `setSecure`（4 个入口）+ `setSkipScreenshot`（2 个入口）+ `setProtected`（3 个入口） | 简单 + 圆点「截」按钮 + 三段式静音键 + `setContentSensitivity` | 通用 + `setZOrderOnTop(true)→false` + 全窗口巡逻（800 ms × 30 次） |
| **系统侧** | 清窗口标志、放行窗口 secure 判定、挡掉截屏 / 录屏检测回调 | 简单 + （可选）录屏放行 | 通用 + 截屏管线放行 |
| **适合** | 日常使用。**界面与原生完全一致**，看不出模块存在 | 目标应用用了合成器层面的手段，系统截屏仍拿不到画面时，用自绘图片兜底；或需要录屏 | 上述都没用时的最后一搏 |
| **风险** | 最低。不改任何显示属性，不注入 View | 圆点是真实 View，会被系统截屏/录屏拍进去；极少数应用会检测多出来的 View；滑块在游戏中可能误触；录屏放行会让虚拟屏变成安全屏，少数 ROM 上录屏行为会变 | 最高。悬浮 `SurfaceView`（相机预览、悬浮播放器、部分游戏）可能被遮挡或黑块；截屏管线放行作用于整台设备，银行界面同样能被录到 |
| **开销** | 窗口创建/切换时写几次属性，无常驻线程、无常驻监听 | 每个前台界面多 1 个 View；每进程多 2 个监听 | 每次 `onResume` 起 24 秒的主线程遍历 |

**建议顺序**：先简单模式 + 系统截屏试一次。通了就停在这里——它没有任何副作用。不通再往上升。

---

## 系统侧能力（v2 新增）

前面的应用侧 hook 只在**被勾选的应用进程**里工作，只能改“这个应用自己设的限制”。v2 把 system_server 那一侧也接上了——**但不再单独给开关**，而是按危险程度并进三个模式里。

原因是：应用侧和系统侧分开开关，会出现“系统侧放行了、应用侧没拆”这种用户没法判断的组合。现在只要选一个模式，两侧就是配套的。

| 能力 | 归属 | 做什么 | 代价 |
|---|---|---|---|
| 挡截屏 / 录屏检测 | **所有模式** | 拦掉 `registerScreenCaptureObserver`（A14+）、`registerScreenRecordingCallback`（A15+），应用收不到“有人正在截我” | 无。只挡官方回调，挡不住应用自己的探测手段 |
| 录屏放行 | 通用起，**开关控制，默认关** | 把 MediaProjection 用的虚拟屏标成 secure，录屏才拿得到原本被保护的内容 | 少数 ROM 上虚拟屏行为会变，需实测 |
| 截屏管线放行 | **仅实验模式** | 兜底：让截屏请求把**残留**的 secure 层也带上 | 作用于整台设备，拿不到请求者包名 |
| 建层阶段保护 | 所有模式 | `createSurfaceLocked` / `setInitialSurfaceControlProperties` 调用栈里不改 `isSecureLocked` 的返回值，只放行截屏查询 | 无。避免图层从创建起就不带 secure 标记，减少对投屏 / DRM / 录制通路的连带影响 |

最后一项为什么只放在实验模式、也不做成“按应用”：

> 这一层在 `ScreenCapture.CaptureArgs` 里只有捕获参数，没有“谁在请求截图”。按包名放行在这里做不到——这是设计限制，不是没实现。开了之后，残留的银行 secure 界面同样会被任何有录屏权限的应用录到。

系统侧还需要在 LSPosed 里勾选**系统框架**（`android`）才会加载；不勾就只有应用侧能力，模式选择本身不受影响。系统侧还会顺带做 OEM 适配（HyperOS / One UI / ColorOS 的私有判定方法），挂不上就静默跳过，不影响主流程。

Android 16 起 `CaptureArgs` 的布尔字段换成了 `mSecureContentPolicy` 枚举，代码优先反射读取类里的 `SECURE_CONTENT_POLICY_ALLOW` 常量，读不到才回退——不硬编码数字，因为不同分支里 `1` 的语义并不一致。

界面上只有三块：模式选择、模式内的能力开关、当前模式说明——系统侧能力不出现在开关列表里，选了模式就一并带上。

---

## 怎么自测（没有现成的防截屏应用也能验）

`probe/` 是一个截图靶子，13 KB，和主模块用同一个签名，可以共存：

```sh
SDK=~/Android/Sdk KEYSTORE=~/nfs.ks ./probe/build.sh
```

装好后打开，点「切换防护手段」循环六档，每档截一张对比：

| 档位 | 手段 | 期望（模块生效时） |
|---|---|---|
| 0 | 无防护 | 青绿底 + 黑字 PROBE |
| 1 | `FLAG_SECURE` | 同上（不生效时应该是白/黑） |
| 2 | `SurfaceView.setSecure(true)` | 同上 |
| 3 | `Transaction.setSkipScreenshot(true)` | 同上 —— 这就是最早让我们绕了十几轮的那一种 |
| 4 | `Transaction.setProtected(true)` | 同上（部分机型即使解开也是黑帧，属正常） |
| 5 | `View.setContentSensitivity(SENSITIVE)` | 同上，但**需要「通用模式」以上**，简单模式不处理这一项 |

判定很直接：**青绿底能截到 = 限制被解除；纯白或纯黑 = 还挡着**。第 0 档先截一张做基线，确认“能截到长什么样”，再往上切换。

两种截图方式都行：按键/三指，或者 `su -c 'screencap -p /sdcard/p.png'`（后者更适合反复对比，不受手抖影响）。

**截屏检测那一项没法用靶子测**：`ScreenCaptureObserver` 是 `@SystemApi`，普通应用注册不了。它只能从日志确认 hook 挂上了：

```sh
su -c 'logcat -d -b all -s NoFlagSecure | grep "registerScreenCapture"'
```

---

## 安装

1. 手机已装 **LSPosed**（Zygisk 或 Riru 均可，API ≥ 93）
2. 安装 `NoFlagSecure-v2.1.0.apk`
3. LSPosed 里启用模块，作用域勾两类：**目标应用** + **系统框架**（`android`）。只想用应用侧能力，可以不勾系统框架
   - 想让 ColorOS / MIUI / One UI 自带截屏也生效，再把 `com.android.systemui`、`com.oplus.screenshot`、`com.miui.screenshot` 一并勾上
4. 打开桌面上的 NoFlagSecure 图标，选模式
5. **强制停止目标应用，再重新打开** —— 模块在进程启动时注入，不重启进程跑的还是旧代码

第 5 步最容易漏。判断是否生效：日志里能看到 `INJECTED 包名 / 进程名`。

---

## 使用

### 系统截屏（推荐）

简单模式下什么都不用做。选好模式 → 重启目标应用 → 用你平时的截屏方式（按键 / 三指 / 控制中心），画面应该正常。

这一条是模块的主要目的：**截的是系统真实画面，不是模块自己画的图。**

### 圆点「截」按钮（通用 / 实验模式）

右下角浮一个半透明圆点，点一下把当前界面用 `View.draw()` 软件光栅化存进相册。

用途：某些应用的画面在独立 surface 里，系统截屏确实拿不到，只能靠这一条兜底。代价是这个圆点本身会被系统截屏拍进去。

### 三段式静音键（通用 / 实验模式）

一加 / OPPO 左侧那个滑块，拨到静音档触发一次截图，一次拨动只出一张。

实现上没有标准 `KeyEvent` 可用（AOSP 里没有对应 keycode），所以挂了两条通道：

| 通道 | 位置 | 延迟 |
|---|---|---|
| `RINGER_MODE_CHANGED` 广播 | AudioService 发出 | 中 |
| `mode_ringer` / `zen_mode` ContentObserver | SettingsProvider 派发 | 较高 |

两条都到时会合并（350 ms 内去重；同一档位 2.5 秒内再报视为另一通道晚到，不再截）。

### 图片存哪

`/sdcard/Pictures/NoFlagSecure/`，同时进相册的 `NoFlagSecure` 相簿。

### 日志

`/sdcard/Android/data/<目标包名>/files/shots/log.txt`

上限 64 KB，超了只留尾部 24 KB；同一句话 1 秒内只写一条。正常截一次只产生 2~3 行。

```sh
su -c 'L=$(find /sdcard/Android/data/<包名> -name log.txt 2>/dev/null | head -1); tail -20 "$L"'
```

---

## 保留名单

以下包名写在 `MainHook.KEEP` 里，模块**完全不介入**（连 `FLAG_SECURE` 都不动）：

```
工商 / 建行 / 交行 / 招行 / 中行 / 银联 / 支付宝 / 微信
Bitwarden / LastPass / 1Password / 1Password(agilebits)
```

理由：这些应用的 `FLAG_SECURE` 是**真的在保护你**（密码、卡号、余额）。把它们放开等于让任何有截屏权限的应用都能读走。

想改这个名单，编辑 `MainHook.KEEP` 重新编译。作用域里也不要勾它们——名单是第二道保险。

---

## 工作原理

```
应用进程                                system_server
─────────                                ─────────────
Window.addFlags / setFlags
SurfaceView.setSecure                 →  WindowState.mAttrs.flags 清 SECURE 位
SurfaceControl$Builder.setSecure         WindowState.isSecureLocked() → false
SurfaceControl$Transaction.setSecure     WindowState 反优化（防内联，v2）
SurfaceControl$Builder.setSkipScreenshot
SurfaceControl$Transaction.setSkipScreenshot   ← Android 14，白屏主因
setProtected（Builder / Transaction / SC）
View.setContentSensitivity                     ← Android 15
SurfaceView.setZOrderOnTop                     ← 仅实验模式

                                          ScreenCapture.nativeCapture* 带上安全层（开关）
                                          ScreenshotHardwareBuffer.containsSecureLayers → false
                                          DisplayControl / VirtualDisplayAdapter 强制 secure（开关）
                                          ATMS.registerScreenCaptureObserver → 不注册（开关）
                                          WMS.registerScreenRecordingCallback → 不注册（开关）
                                          OEM：HyperOS / One UI / ColorOS 私有判定放行
```

全部是 `beforeHookedMethod` 改参数后放行，不吞方法、不改返回值，所以应用侧行为完全正常。

被 hook 的都是 `@hide` 或公开 API 的现有方法，**不依赖应用的具体实现**。换应用、换版本都不用改代码——只要在 LSPosed 里勾上即可。

详细排查过程写成了方法论，见 [`docs/排查方法论.md`](docs/排查方法论.md)：一张截图是怎么产生的、七种防截屏手段对照表、怎么判断卡在哪一层、以及踩过的坑。

---

## 构建

不依赖 Gradle 也能构建（`app/build.gradle` 只是给 Android Studio 用的）：

```sh
export SDK=~/Android/Sdk
export XPOSED_JAR=/path/to/api-82.jar   # https://api.xposed.info/
export KEYSTORE=/path/to/your.keystore  # 不设则输出未签名 APK
./build.sh
```

脚本做的事：`aapt2 compile/link` → `javac --release 17` → `d8 --min-api 29`
→ 塞 `classes.dex` 与 `assets/xposed_init` → `zipalign` → `apksigner`。

`assets/xposed_init` 只有一行，指向入口类：

```
com.you.noflagsecure.MainHook
```

---

## 已知边界

有些情况确实无解，模块也不会假装能解决：

1. **protected buffer**（`GRALLOC_USAGE_PROTECTED`）—— buffer 在分配时就被标记，HWC 能直出到屏、GPU 读不了。Java 层拿不到分配过程。`hasProtectedContent` 只能反映 Java 侧标志，对 native 分配一无所知。
2. **厂商私有过滤** —— ColorOS 的 `isOplusSecure` / `ignoreSecure` 这类字段 AOSP 里没有，逻辑在私有 SurfaceFlinger 里。除非替换 SF 二进制，代价比内核模块还大。
3. **`View.draw()` 的天花板** —— 软件光栅化只能画 View 树，`SurfaceView` / `TextureView` 里的视频帧画不出来。所以圆点按钮只能兜底，不能当主力。
4. **DRM 内容**（Netflix、部分流媒体）—— 即使解了标志位，硬件安全通路本身就不给 GPU 读。

---

## 免责声明

- 本模块**绕过的是应用主动设置的隐私保护**。请只在你有权查看的内容上使用——自己的设备、自己的内容、已获授权的调试与取证。
- 不要用它去截取他人隐私、付费内容、或任何受版权与保密协议保护的材料。
- 保留名单存在是有原因的。把银行和密码管理器加进去，风险由你自己承担。
- 修改系统行为可能导致应用异常、风控判定、账号受限。出问题请先退回简单模式，或关掉模块。
- 作者不对使用后果承担任何责任。**继续使用即表示你已理解上述内容。**

---

## License

[GPL-3.0](LICENSE)

---

## 参考与致谢

系统侧的实现思路来自这两个项目，本模块是独立重写（旧 Xposed API，带白名单与开关分层），逻辑对应但代码不共用：

- [LSPosed/DisableFlagSecure](https://github.com/LSPosed/DisableFlagSecure) —— GPL-3.0。`WindowState` 反优化、截屏管线放行、检测回调拦截、OEM 适配的出处
- [veeti/DisableFlagSecure](https://github.com/veeti/DisableFlagSecure) —— Apache-2.0。2014 年的原版，`Window.setFlags` + `SurfaceView.setSecure` 两个 hook

- [Android 14 `SurfaceControl#setSkipScreenshot`](https://developer.android.com/reference/android/view/SurfaceControl#setSkipScreenshot(android.view.SurfaceControl,%20boolean)) —— 官方文档对这个 API 的描述只有一句「不进入截图」，没有说明它同时影响 `MediaProjection`
- [AOSP `SurfaceFlinger` capture 路径](https://cs.android.com/android/platform/superproject/main/+/main:frameworks/native/services/surfaceflinger/SurfaceFlinger.cpp) —— `CaptureArgs.LayerFilter` 的过滤逻辑
- [LSPosed 开发文档](https://github.com/LSPosed/LSPosed/wiki/Development)
