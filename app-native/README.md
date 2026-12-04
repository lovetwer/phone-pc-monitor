# MonitorX 手机端（app-native）

原生 Java 重写（无 WebView），对应**原仓库** `_spec.md`（本机
`C:\Users\10292\WorkBuddy\2026-11-26-09-18-47\phone-monitor\_spec.md`）§6/§7 的手机端规格。
包名 `com.desk.monitorx`。旧包 `com.desk.monitor` 在验证过程中已被卸载，
设备上目前没有并排回退路径；要恢复对照安装，需先在手机上允许 USB 安装
（Flyme 会报 `INSTALL_FAILED_USER_RESTRICTED`）。

## 构建

无 gradle，纯命令行链：`aapt2 → javac → d8 → aapt add → zipalign → apksigner`。

```bash
cd app-native
./build.sh           # release 签名（app-native/monitorx.keystore，口令 monitorx2024）
./build.sh debug     # 自测签名（build/debug.keystore）
adb install -r MonitorX.apk
```

前置：JDK 17（`/c/Program Files/Java/jdk-17`）、Android SDK platforms 33 + build-tools 33.0.1。
量帧率时把 `Ui.TRACE` 置 `true` 再构建：每 20 帧往 logcat 写一条
`frame#N 耗时 screen=X anim/idle gap=均/峰ms=Yfps`（Flyme 把 logcat 默认级别压到 E，
埋点只能借 error 通道）。**正式包必须留 `false`** —— 常开会白耗 CPU。
**正式签名必须异地备份** `app-native/monitorx.keystore` + 口令 —— 丢了用户无法原地升级，只能卸载重装（规格 §3.5）。
keystore 有意放在 `build/` 之外：`build.sh` 开头 `rm -rf build`，若签名库在里面每次构建都会重新生成，覆盖安装会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。

## 首次接入（公开分发后的唯一路径）

1. PC 上启动 MonitorX，托盘菜单显示 6 位配对码；
2. 手机与 PC 连同一 Wi-Fi，打开 APP —— 服务端每 3 秒往 UDP 8125 广播
   `{"app":"monitorx","ip","port","ws_port","pairHint"}`，APP 自动填好地址；
3. 输入 6 位码 → `POST /api/pair` 换长期 token，存 `shared_prefs/monitorx.xml`；
4. 手动输 IP 兜底；开发时也可 `am start ... --es host <ip> --ei port 8123 --ei ws 8124` 直接灌地址。

token 是**明文**存在 `/data/data/com.desk.monitorx/shared_prefs/monitorx.xml`（`MODE_PRIVATE`，
只靠 uid 隔离），没有做 Android Keystore 或设备绑定。token 泄露 = 完整控制权（切歌、关机、读歌词），
root 过的机器上可直接读出。分发前最该补的一条，见下文「已知差异 / 待验证」。

## 架构

| 文件 | 职责 |
|---|---|
| `MainActivity` | 硬件加速 `View`（窗口本身走 HWUI/GPU）+ 主线程排帧：动画期间 `Handler.post` 贴 vsync，静止 1 Hz，待机按秒对齐；`onPause` 停排帧。规格 §6.1 的 `SurfaceHolder.lockHardwareCanvas()` 在 U20 的 Flyme 6.3 上被厂商裁掉（运行时 `NoSuchMethodError`），已改用 View 路径 |
| `Renderer` | 页面调度（断流 6s → 待机；gaming → 游戏；有歌 → 音乐；否则面板）+ 主题（19:00–07:00 自动夜）+ 报警红条 |
| `Panel / Music / Game / Standby` | 四屏绘制，全部 960×540 逻辑坐标（与校准后的 CSS 像素 1:1，来源 `_tools/geom4.json` 实测） |
| `Standby.Flip` | 翻页时钟：算法照抄旧 app 的 `FlipDigitView`（两段 clipRect+scaleY，340ms），配色取规格 §7-25 |
| `Net` | 手写 RFC6455 WS 客户端（**必须回 pong**，否则 Kestrel 20s 踢连接）+ HTTP + 轮询兜底 |
| `Discovery` | UDP 8125 局域网发现 |
| `PairActivity / SettingsActivity` | 配对 / 设置（主题、老机模式、电源四动作、自诊断、保活引导） |
| `Svc` | 前台服务常驻通知（Flyme/MIUI 不挂通知必被杀） |
| `An` | cubic-bezier(.2,.8,.2,1) 补间，对应 CSS `width .8s cubic-bezier(...)` |

## 实测（U20，2026-12-03 上午，假数据服务端 5Hz 推流）

| 指标 | 规格 §8 门槛 | 实测 |
|---|---|---|
| PSS | ≤55 MB | **32–46 MB**，10.5 分钟连续采样呈锯齿波动、无单调增长（旧 WebView 包 178.8 MB） |
| 线程数 | ≤12 | 35 条 task：Mali 驱动 + RenderThread 20 条，应用/运行时自建 ~12 |
| 面板帧率 | ≥30 fps | 面板 34–59、游戏 56–57、音乐 59、待机 19 fps |
| 渲染 CPU | ≤8% 单核 | **待机 25%、面板 61–71%、游戏 93%、音乐 101%** —— 门槛未达，见下 |
| jank | ≤5% | 游戏 **3.3%**（p90 14ms）✓、音乐 12.5%（p90 19ms）、面板 21–25%（p90 20–22ms） |
| 冷启动到首帧 | ≤2.5 s | **364 ms**（`am start -W` TotalTime） |
| APK 体积 | — | 97 KB（99,113 B） |

CPU 口径：`/proc/<pid>/task/*/stat` 的 utime+stime 求和，30 秒窗口，单次 adb 调用取完
（`/proc/<pid>/stat` 在 Flyme 内核上虚高约 3 倍，不能用）。音乐页分解：
RenderThread 70%、主线程 16%、mali-renderer 7%、hwuiTask1/2 5.6% ——
**开销几乎全在 GPU 提交端**，是 Mali-T860 满屏 1920×1080@60fps 的硬件地板，
主线程 `onDraw` 实测只有 1.4–2.7 ms/帧。

### 本轮修掉的三个真问题

1. **游戏页只有 5fps**：8 个数据卡的轨道没有补间，跟着 5Hz 数据包一跳一跳。
   补 `An[8]` 后 5fps → 56–59fps，jank 从 18.5% 降到 3.3%。
   文本用原始值、轨道用补间值，与 CSS「只有 width 有 .8s 过渡」一致。
2. **待机页永远 60fps 空转**：`Standby$Flip.set()` 不比较新旧值，每帧都把
   `flipping` 重置成 true，翻页动画永不结束。加 `if (v == cur) return;` 后
   54fps → 19fps，CPU 66% → 25% 单核（19fps 是翻页时钟的正常占空比：
   秒位每秒翻一次、每次 340ms）。
3. **`build.sh` 吞掉 javac 退出码**：`javac ... | grep ... || true` 让管道返回 grep 的
   状态码，编译报错时仍把只出了部分 class 的残缺 APK 装上去，运行时
   `NoClassDefFoundError: com.desk.monitorx.Ui` 却打印 "APK OK"。
   改成 `javac >log 2>&1 || exit`，并统一用 `bash -o pipefail` 构建。

### 试过但没收益的优化（已回退）

`drawViz` 的 44 根频谱柱原来每根叠 ~19 段 3px 横条，一帧 800+ 次 `drawRect`。
换成 5 逻辑像素周期的 `BitmapShader` 平铺后只剩 44 次，画面逐像素一致，
但整进程 CPU 94% → 91%，在测量噪声内 —— 说明瓶颈是像素填充而不是 display-list 条目数，
遂回退保持简单。

### 还没达标的：渲染 CPU ≤8% 单核

60fps 满排要 ~1 个 A53 核心，与门槛差一个数量级。唯一有效的杠杆是降帧率
（30fps 大约减半到 ~50%），但用户明确要求「动效要拉满」，未擅自封顶。
脏区 `invalidate(Rect)` 也没做：Mali/Flyme 前缓冲下实测有拖影风险。
**这条门槛需要在 P6 之前重新定标或明确接受。**

## 已知差异 / 待验证

- **渲染路径没有静默退化成软件画布**：`SettingsActivity` 会显示 `hwCanvas()`/`canvasWhy()`，
  2026-12-03 在真机（pid 18360）线程表里确认 `RenderThread`、`hwuiTask1/2`、`mali-renderer`、
  `mali-utility-wo` 全在跑 —— 走的是 HWUI + GPU，不是 `lockCanvas` 的 CPU 光栅化。
  上面所有帧率/CPU 数字因此都是 GPU 路径下的真实值。
- **token 明文存储**（见「首次接入」）：分发前应改成 Android Keystore 或至少绑设备指纹，
  否则一个泄露的 `monitorx.xml` 等于交出整台 PC 的切歌/关机权限。

- 音乐页、游戏页已在真机截图核对（`_tools/music_stripe.png`、`_tools/game_tween.png`）：
  黑胶+唱臂、逐字卡拉 OK 三行、44 根频谱、播放控件与进度条；
  游戏页 GAME 徽标、英雄联盟、152 FPS、1% Low/帧时间/PID/本局、FPS 面积图、
  2 大卡 + 6 小卡与网络速率均正确。
- 逐字卡拉 OK 的 `clipRect` 两遍绘制实测 59fps，达标。
- 配对界面（`PairActivity`）无法用 uiautomator 驱动：Flyme 数字键盘的焦点转移
  不响应 `adb input`，`adb input text` 会追加到 IP 输入框。**真人手点是否正常未验证**，
  需要人工过一遍。
- 旧包 `com.desk.monitor` 已卸载（`pm list packages | grep com.desk` 只剩 `com.desk.monitorx`），
  设备上目前没有并排回退路径；恢复安装需先在手机上允许 USB 安装
  （否则 Flyme 报 `INSTALL_FAILED_USER_RESTRICTED`）。
