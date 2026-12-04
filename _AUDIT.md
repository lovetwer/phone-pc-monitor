# 全量功能核对 · 2026-12-03

对象：`app-native`（原生 Java）+ `server-cs`（C#）对旧基线 `phone-monitor/dashboard.html` + `monitor_server.py`。
方式：4 路并行静态比对 + 真机逐页跑（U20AVBPL22JBK，C# dev 实例 8133/8134）。

## 0. 先说一个会影响所有结论的前提

**旧基线有两个文件，几何以 `dashboard.html` 为准，不是 `dashboard.base.html`。**

| | base.html | dashboard.html（实际下发） |
|---|---|---|
| `#stage` height | 432px | **540px**（`:937 #stage#stage` 覆盖） |
| `STG_H` | 432 | **540**（`:2193`） |
| sat / rows 宽 | 207 / 320（`:881-882`） | **225 / 298**（`:948-949` 覆盖） |
| clock 字号 | 32 | **36** |

`base.html` 是未标定源，`dashboard.html` 是 `apply_cal.py` 的标定产物。
**逻辑常量两边完全一致**（`PAUSE_BACK_MS=2500`、`muFirst`、CPU≥85、GPU≥88、`alarmpulse .85s×3`），
所以下面的 A/B 类结论都成立；但**纯尺寸/字号类结论必须按 `dashboard.html` 判**，
按 base.html 比会得到一批假阳性（见 §4）。

新客户端用 960×540 是对的。

## 1. 真机复现到的（有图）

| 现象 | 证据 | 根因 |
|---|---|---|
| 没播放却进音乐页 | `_tools/cold_t2.png`（冷启动 2s，图标还是 ▶） | `Renderer.java:101-115` 缺旧 `:2995` 的 `muFirst && !playing && !hold` 守卫；服务端 SMTC 会带上一首标题（实测 `playing:false, hold:false, title:"越界…"`） |
| 麦克风直通按钮 100% 失效 | `curl` 实测 `start`/`stop` → **400 bad action**，`toggle`/`on`/`off` → 200 | 客户端 `MainActivity.java:326-327` 发 `start/stop`，服务端 `HttpRouter.cs:225-231` 只认 `on/off/toggle` |
| 设置页是原生默认控件 | `_tools/set2.png`、`set4.png`（灰按钮只印「›」、系统蓝 Switch、「浅色✓」用字符） | `SettingsActivity.java` 用 `LinearLayout`+`Button`+`Switch` 直接拼 |
| 「跳过配对」后必然空屏 | 代码确认 | `PairActivity.java:96-101` 不写 token，`HttpRouter.cs:67` 除 `/api/pair` 全 401；`Net.java` 对 401 **零处理**，无提示 |

我先前误判、已排除的两条（别再改）：
- N/A 时表盘画红色高温弧 —— 旧版 `:1295` 也照样画，**新版正确**。
- 曲线冷启动只贴在左边 —— 旧版 `x = W*i/(SPK.n-1)`（`:2894`）也是索引→x，**新版正确**。

## 2. A 类 · 旧有新版完全没有（13 项工单）

**页面调度**
- `muFirst` 冷启动守卫（#9）
- `SET.stay` 停留音乐 / 自动返回两档（#11）；`PAUSE_BACK_MS` 2500 → 新硬编码 8000

**手势**（`MainActivity` 全项目无 `ACTION_MOVE`，#13）
- 音乐页左滑回面板（旧 `dx≤-60`、`|dx|≥1.5|dy|`、`≤1200ms`）
- 游戏页左滑收手柄 + **游戏页任何点击都无响应**（`Game.java` 无 `hit()`）
- 悬浮唱片整套（`fdisc` 58×58、18s 转、拖动落点存 `ppm-fd`、轻点回音乐页、无音频自动收、切歌重配封面）
- 悬浮手柄整套（`fgpad` + `ppm-fg`）

**报警**（#12，差异最大）
- 阈值 CPU≥85 / GPU≥88（新均 ≥90）
- 连续 2 次越界才报、60s 重震节流、可静默（点红条，10→80min 存盘）
- 风扇停转（曾转过→现 0 且 CPU≥75）、帧率骤降（gaming 且 fps<12）、掉线 >8s
- 震动 `vibrate([220,90,220])`（Manifest 未申请 `VIBRATE`）、`alarmpulse .85s×3` 红描边
- **红条只在 PANEL 分支画**，音乐/游戏/待机页完全没有（旧 `#alert` z-index 1400 全局）

**音乐**
- 逐字开关 `kar`、提前量 `lead`（缺 → 恒定慢约 0.12s）（#16）
- 音量 `vol_down/mute/vol_up` 三键（新只有 mute）
- 麦克风增益滑杆 + 状态行（`Data.java` 已解析 `micErr/micLeft` 但 UI 从不显示）
- 封面失败重试（3s/7s）+ ♫ 兜底盘；**换歌封面不清 → 新歌显示上一首封面**（#15）
- 换歌不清歌词、歌词响应不校验 `key` → 慢响应覆盖新歌
- 进场动画 `gsap.from('#mtitle,#martist,.discwrap',{y:18,autoAlpha:0,.55s,stagger .09})`、按钮 `back.out(2.2)`

**面板**（#19）
- 5 条发丝分隔线、表盘外发光 `GLOW`、`.bezel`/`.rail-bar` 投影
- **起步自检入场动画**（打满→两次回弹，含 3 主轨+全核心+内存格+双表盘+`scale 1.005→1`）
- `-- 线程` / `-- 卷` 缺省占位、负载 >88 变红、颜色过渡（`background .5s`、`.val color .4s`）
- 老机档 `Cfg.oldMode` **全项目无任何绘制分支读取 = 死开关**（#21）

**数据/入口**
- 最近战绩 `GET /api/game/sessions`（服务端已就绪，客户端从不调）
- `standby_hold` 服务端可读写，客户端 0 调用
- 电源口令 `power_token` 不持久化（`SettingsActivity.java:82-87` 从不写 Cfg，每次重开要重输）
- 电源四键缺旧版 4s「确认?」二次确认
- 设备名不可编辑（只取 `Build.MODEL`）

## 3. B 类 · 有但口径不对（摘要）

- 进度无 `age` 钳制、无漂移平滑（旧 `age>0&&age<3` 才加、`|err|>1.0` 硬对齐、否则 `local+err*0.5`）→ 每秒整包位置跳变
- 播放键按本地 `mPlaying` 猜 `play`/`pause`，旧发 `toggle` → 状态滞后时二次点击无效
- 歌词节流只比 `mLrev`、阈值 900ms（旧 `lrev>=0 && (key变||rev变) && >4000ms`）
- 频谱：服务端 28 段、客户端画 44 根靠索引重复拉伸；暂停时新 `t=0` 柱形塌底，旧是冻结相位
- 帧率历史：新仅 `hasFps` 入队（断流期曲线静止），旧每包都 push 含 null（出现断口）
- FPS 无值配色用绿 `0xFF4DFF88`，旧用灰 `#8a93ad`；本局时长 `45s` vs 旧 `0m45s`
- 缺值显示 `0` 而非 `--`（`Data.java:104` net 默认 0、`d.cpu>=0` 恒真）
- 海报请求不带 `k=<exe>`、服务端也忽略 → 换游戏瞬间可能把上一款海报永久贴住
- 待机页配色抄旧原生 `standby.html`（蓝灰+琥珀），当前 Web 基线是绿调+白字；翻页新 340ms 两段，基线只折上半 0.3s
- 待机页「点一下唤醒」注释与实际不符：`forceDraw()` 后 `pick` 仍判 stale → 回到待机
- 网络曲线新强制 ≥1000ms 推点，旧每包一格 → 快帧下曲线被拉宽 5 倍
- spark 空值新记 0（曲线坠底），旧保留 null（断线）
- 磁盘数字着色：旧只在 `percent>88` 整段转红，新按 `loadLv` 给整串上色
- 浅色在线点误用深色值（`Ui.java:142` 应 `#12804a`）
- 主题刷新 30s（旧每 1s），且 `Ui.java:23 dark=true` 初值会闪深
- `ver` 字段存而不用（旧用它热重载前端）
- WS 整包每秒重复带 28 段 spec（Python 整包无 spec），流量近乎翻倍；`Net.java:209` 用 `length<400` 猜帧类型，整包变大后判定脆弱
- 时钟交互：旧单击切明暗 + 380ms 双击回自动 + 无提示；新单击三态循环 + Toast
- 点唱片：旧 auto 档点唱片不该有反应，新无条件 `dismissMusic`，缺 600ms 幽灵 click 抑制
- 口令比较 `token != want` 非常量时间（Python 用 `hmac.compare_digest`），未截断 64 字符
- `Discovery` 只在配对页跑，换网后不重新发现
- `/api/lyrics?title=&artist=` 参数被服务端忽略（按当前 `State.Music` 判定）
- `game_sessions` 新记录传 exe、旧存 null → 同一字段历史内容不一致（字段名仍冻结）

## 4. 假阳性（已排除，别改）

按 `base.html`/`dash_cal.html` 比出来的这批，按 `dashboard.html` 全部正确：
clock 36 ✓、host 16 ✓、rail 高 14 ✓、cells 15 ✓、core .cv 12 ✓、磁盘轨 10 ✓、歌词行 44/21px ✓。
唯一真实的宽度差：`rows` 298 vs 新 264（窄 34px）、`sat` 225 vs 222（差 3px，可忽略）。

## 5. 契约差集

- 服务端产出但新客户端不解析：`ts`、`ws_port`（`Cfg.wsPort` 永不更新）、`ver`、`power_on`、`mic.sr/in_ch/out_ch/written` 部分
- 新客户端解析但不在冻结契约里：`music.hold`（Python 从不产出该键，属新加；未破坏旧前端）
- `idx`/`nl` 双方都解析后闲置（旧前端同样不用）
- 端点：客户端调的 6 个服务端全存在；服务端有但客户端不调：`/api/game/sessions`、`GET/POST /api/settings`、`/api/wsclients`

## 6. 待用户定

1. 待机页配色按 Web 绿调，还是保留琥珀（历史上你定过「待机不跑 JS，靠 title 上色」）。
2. 悬浮唱片 / 悬浮手柄要不要（工作量最大的一块，含拖动落点持久化）。
3. 渲染 CPU ≤8% 门槛：接受约 1 核 @60fps，还是封顶帧率（约减半到 ~50%）。
4. 代码签名三选一（OV 证书 / Microsoft Store / 不签名）。
5. `music.hold` 要不要正式写进契约。
