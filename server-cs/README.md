# MonitorX（server-cs）

`phone-monitor` 重构的 **PC 端 C# 服务**。单进程、无 Python、无独立 LibreHardwareMonitor GUI，
对外仍是原来那套 JSON 契约（端口 8123 HTTP / 8124 WS，字段名一个没改），
所以旧网页端和新原生客户端可以同时吃同一份数据。

> 规格与验收口径见 **原仓库**的 `_spec.md`（§4 PC 端 / §5 协议 / §8 指标），
> 本机路径 `C:\Users\10292\WorkBuddy\2026-11-26-09-18-47\phone-monitor\_spec.md` —— 本目录没有副本。
> 本目录是**独立目录**，不碰 `app/`、`dashboard.base.html`、`monitor_server.py`。

---

## 1. 跑起来

### 开发

```bat
cd server-cs
dotnet build -c Release
bin\Release\net8.0-windows10.0.19041.0\MonitorX.exe
```

启动后托盘出现图标，菜单里能看到 **配对码** 和局域网地址。

### 发布（单文件自包含）

```bat
dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o out
```

`web\`、`tools\PresentMon.exe`、`assets\monitorx.ico` 会跟着 exe 一起输出，别只拷 exe。
（`tools/` 和 `assets/` 靠 csproj 里一个 `AfterTargets="Publish"` 的 Copy target 补拷，
`None` 的 `CopyToPublishDirectory` 实测拷不过去。）

**三个发布变体的实测数据**（这台机器，跑满 20 秒后取 10 秒均值）：

| 变体 | exe | 常驻 WorkingSet | 冷启动到 HTTP 就绪 |
|---|---|---|---|
| 单文件 + R2R + 压缩 | 102 MB | **327 MB** ✗ | ~1.4 s |
| 单文件 + R2R，不压缩 | 264 MB | 117 MB | ~1.4 s |
| **单文件，不 R2R、不压缩（默认）** | **195 MB** | **104 MB** ✓ | **~1.4 s** |

单文件压缩不能开：压缩后程序集必须解压进内存、不能按需映射，
exe 小了 160 MB，常驻内存却涨了 220 MB，直接击穿 §8 的 ≤120 MB。
R2R 也不划算：多 70 MB 体积只换来约 200 ms 启动。
**安装包体积交给 Inno Setup 的 LZMA 去压**（195 MB 的 exe 主要是托管程序集，压缩率很高）。

> 框架依赖（`--self-contained false`）只要 100 MB 内存、几 MB 体积，
> 但用户机器必须装 .NET 8 Desktop Runtime —— 和「下载即用」的目标冲突，不采用。

### 开发用参数（默认值就是生产值）

| 参数 | 作用 |
|---|---|
| `--port=8123` `--ws-port=8124` | **只为本地开第二实例做双跑对照**。线上必须留默认值（R2：`adb reverse` 和防火墙规则都绑死这两个端口） |
| `--no-tray` | 不开托盘（CI / 远程会话用） |
| `--console` | 附加到父控制台，看实时日志 |
| `--lyrics-probe="歌名\|歌手"` | 只跑一遍歌词链路并打印命中来源，见 §5 |

---

## 2. 配对与鉴权（和旧版最大的行为变化）

旧版 `0.0.0.0:8123` 零校验，同 Wi-Fi 任何人都能远程关机、切歌、写设置。现在：

1. 首次启动生成 **6 位配对码**，写进 `%APPDATA%\MonitorX\pairing.json`，托盘菜单可见。
2. 浏览器第一次访问 `http://<PC-IP>:8123/` 会看到配对页，输码后种 cookie（3650 天）。
3. 原生客户端用 `POST /api/pair {"code","name"}` 换 token，之后每次请求带
   `X-Pair-Token: <token>`（或 `?tok=`、`Authorization: Bearer`）。
4. `/api/*`（除 `/api/pair`）和 WS 握手都要求 token；**127.0.0.1 永远放行**
   （给 `adb reverse` 和本机 curl 留路）。
5. 监听地址默认是 **局域网网卡 IP + 127.0.0.1**，不是 `0.0.0.0`。
6. `/api/power` 另外要 `power_token`（`settings.json`），与配对码互相独立；
   口令为空 = 手机端电源按钮不可用。
7. WS 校验 `Origin` 白名单：本机页面 / 局域网 IP / 不带 Origin 的原生客户端。

配对码忘了或想踢掉旧设备：托盘菜单「重置配对码」。

---

## 3. 温度传感器（不装驱动也能用）

`LibreHardwareMonitorLib` 是**进程内**跑的，不再需要 52 MB 的 LHM GUI。

- **不提权也是完整可用的产品**：CPU/内存/磁盘/网络/频谱/音乐/帧率/海报/电源全部正常。
- 托盘菜单「以管理员运行解锁温度」会以 `runas` 重启自己。
- `/api/selftest` 的 `sensor_driver` 会告诉你是哪种情况：
  `ok` / `blocked`（提权了但驱动被拦）/ `needs_elevation`（没提权）。

### 未提权时到底缺哪几项（2026-12-03 本机实测，`elevated=false`）

缺的是**要读 MSR 的那几项**，不是「全部温度」：

| 字段 | 未提权 | 说明 |
|---|---|---|
| `cpu_temp` / `cpu_power_w` / `cpu_clock_mhz` | 留空 → `N/A` / `-- W` / `-- GHz` | 走 CPU MSR，被拦 |
| `fans` | 留空 | 走 SuperIO |
| `gpu_temp` / `gpu_load` / `gpu_mem_*` | **照常出**（41°C / 5.4% / 0.87/4G） | 走显卡驱动接口，不需要提权 |
| `cpu_volt_v` | **照常出**（1.550V） | 来自**主板 SMBus 的 Vcore**，不是 CPU 传感器 |

所以规格 §3.1 预估的「6 个字段留空」偏保守：实际只有 4 个留空。GPU 那两项本来就该白捡回来
（§3.1 自己写了「GPU 温度优先走 NVAPI/ADL，通常不需要提权」，实测确实如此），
`cpu_volt_v` 走主板 SMBus 是实测新发现，不在规格预期里。

### 一个很阴的坑：NaN 会被序列化成 `"0"`

驱动被拦时 LHM 给的**不是缺省，而是 `0` 或 `NaN`**。而 `State.Num()` 把 NaN/Infinity
统一写成 `"0"`，于是面板画出 `0°C / 0W / 0.00GHz` 当成真实读数，`sensor_driver` 也会
因为「`CpuTemp` 不为 null」误报 `ok`。

`HardwareSensors.Live()` 负责把「没有读数」收敛成 `null`（null / NaN / Infinity / ≤0 四种），
收敛发生在 `Read()` 出口，`DriverStatus` 的判定在收敛之后才做，所以两边口径一致。

修完后未提权的实测输出：`cpu_temp=null`、`cpu_power_w=null`、`cpu_clock_mhz=null`、
`cpu_volt_v=1.55`、`gpu_temp=41`，`sensor_driver=needs_elevation`。

---

## 4. 歌词：只认洛雪音乐（发布前置条件）

按规格 §3.4，网易云 / lrclib 抓取分支已删除（那是切歌进度冻结 25 秒的根因）。
现在的降级顺序是：

```
lx.data.db 的 lxlyric 增强歌词（逐字，字级时间与播放同源）
  └─ 没命中 → 洛雪 /lyric 的行级 LRC（前端按字均分，动画照跑但字与声不同步）
       └─ 还没有 → 无歌词
```

`/api/selftest` 的 `lyric_source` 直接告诉你当前走的是哪一条（`lx 逐字` / `洛雪行` / `无歌词`）。

**用户必须满足**（写进安装说明第一屏）：

1. 装 **洛雪音乐桌面版**；
2. 设置里打开 **「开放 API」**（默认端口 23330，端口会从 `config_v2.json` 自动读）；
3. 这首歌**在洛雪里上屏播放过一次** —— 逐字数据来自它的本地缓存 `lx.data.db`，
   没播过就没有缓存条目。

本机实测：`lx.data.db` 里 1466 条 `lxlyric`，其中 969 条带「歌名 - 歌手」首行，
可以用首两行匹配到；其余（QQ 源常见）没有 `[ti:]` 也没有标题行，只能走行级兜底。

---

## 5. 自检

```bat
curl -s http://127.0.0.1:8123/api/selftest
```

重点看：

| 字段 | 含义 |
|---|---|
| `src{psutil,lhm,smtc,lx,pm,spec}` | 每一路**距上次有数据多少秒**。`null` = 从没成功过 |
| `threads{}` | 每个后台循环是否还活着 |
| `sensor_driver` | 温度驱动状态（见 §3） |
| `lyric_source` / `lyric_lines` | 歌词走的哪条路、多少行 |
| `lx_ok` / `lx_port` | 洛雪开放 API 是否在线 |
| `presentmon` | 采帧子进程是否在跑 |

歌词单曲诊断（不起服务）：

```bat
MonitorX.exe --lyrics-probe="年少有为|李荣浩"
```

输出命中来源、行数、逐字命中行数，以及前 3 行的时间轴数组。

---

## 6. 与旧 Python 服务做双跑对照

规格 §8 要求两条实现同时跑、同一时刻比 JSON 关键字段。因为端口是冻死的，
第二实例要显式换端口：

```bat
MonitorX.exe --no-tray --port=8133 --ws-port=8134 --discovery-port=8135
```

安全项回归用 `tests/security-checks.sh`（token 401/200、`?k=` 穿越、海报响应头、
时序观测）。鉴权要从**局域网 IP** 打，不能用 `127.0.0.1` —— 本机永远放行，
401 那条分支根本不会执行：

```bash
# --test-wall=<图片> 只在本机没跑游戏时用一张本地图填进海报缓存，
# 好让 /api/game/wall 的 200 分支（出图 + Cache-Control）真的能被 curl 验到。
MonitorX.exe --no-tray --port=8133 --ws-port=8134 --discovery-port=8135 --test-wall=_ui_parity.png
BASE=http://<局域网IP>:8133 bash tests/security-checks.sh
```

发现信标（UDP `--discovery-port`，默认 8125）：每 3 秒往各网卡子网广播地址发
`{app,ip,port,ws_port,pairHint,hostname}`，字段名按手机侧 `Discovery.java:77-83`
的解析代码冻结；同时应答发到该端口的查询，AP 屏蔽定向广播时手机还能自己问出来。

本机实测（2026-12-02，同一时刻各取 3 次）：

| 字段 | Python | C# | 结论 |
|---|---|---|---|
| `cpu_percent` | 11.6 / 22.3 / 25.8 | 10.9 / 22.1 / 24.3 | ±1.5% ✓（门槛 ±2%） |
| `ram_used_gb` | 10.84 | 10.84 | 完全一致 ✓ |
| `swap_percent` | 1.3 | 1.3 | 完全一致 ✓ |
| `gpu_mem_total_gb` | 4.0 | 4 | ✓ |
| `cpu_temp` | 52.8 | 50.1 | 传感器采样瞬间差，非口径差 |
| `disks[]` | C: 95.8 / D: 96.7 | 同 | ✓ |

`swap_percent` 这一项一开始是 76%，原因是用了 `CommitTotal/CommitLimit`；
psutil 在 Windows 上统计的是**页面文件本身**（`NtQuerySystemInformation(SystemPageFileInformation)`），
改成同口径后两边都是 1.3%。

界面一致性：同一页面分别由两套服务提供，Playwright 960×540@2x 截图并排，
像素差 0.93%（全部来自数值本身和网络曲线形状），布局/字号/配色一致。图见 `_ui_parity.png`。

---

## 7. 文件契约（字段名冻结，路径已挪到 `%APPDATA%\MonitorX`）

| 文件 | 说明 |
|---|---|
| `games.json` | 游戏白名单。`{"exe","name","main"}` 或纯字符串；`main:true` = 游戏本体。按 mtime 热加载 |
| `settings.json` | `standby_hold`（3–60，钳位）、`power_token`（仅 127.0.0.1 可改） |
| `game_sessions.json` | 最近 30 局 `{name,exe,start,end,dur_s,avg,low1,peak}` |
| `pairing.json` | 配对码 + 已配对客户端 token |
| `game_walls\` | 游戏海报缓存（本地优先，用户可自己丢图进去，按进程名命名） |
| `logs\app-YYYYMMDD.log` | Serilog 滚动日志，保留 7 天 |

首次运行会从 `web\games.json` 播种一份默认白名单。

---

## 8. 验收数据（本机实测）

| 规格 §8 门槛 | 实测 | 结论 |
|---|---|---|
| 常驻 WorkingSet ≤120 MB | 104 MB（发布版，20s 后） | ✓ |
| CPU 稳态 ≤2% | 0.07–0.20% | ✓ |
| 冷启动到首个 `/api/stats` 200 ≤3 s | ~1.4 s | ✓ |
| 安装包 ≤120 MB | `ISCC installer.iss` → **58.4 MB**（195 MB exe + web/tools/assets，lzma2/max） | ✓ 2026-12-03 |
| 温度源不可用时其余正常 | 未提权时只有 4 项留空（见 §3），GPU 温度/负载/显存和主板 Vcore 照常 | ✓ 2026-12-03 本机实测 |
| PresentMon 强杀后 60 s 无残留 | Job Object 已接，**未开游戏实测** | 待验 |
| 双跑对照（负载 ±2%、内存 ±0.1 GB） | 见 §6 | ✓ |

对比现状：Python 服务 46.9 MB + LHM GUI 52.4 MB = 99.3 MB 两个进程；
C# 一个进程 104 MB，**且不再需要 LHM GUI**（内嵌进进程了）。

---

## 9. 还没做的 / 待决策

- **代码签名（规格 §3.2）**：三条路必须选一条，否则 SmartScreen 蓝窗会把普通人挡在门外。
  1. OV 证书（约 ¥1–2k/年）+ Inno Setup；
  2. Microsoft Store 分发（免费签名）；
  3. 不签名，文档教用户点「更多信息 → 仍要运行」（转化率最低）。
  **未定。P6 之前必须定。** 定了之后 `PresentMon.exe`、安装包、主 exe 三个都要签。
- **Inno Setup 安装包**：已编译通过，`out/MonitorX-Setup-1.0.exe` 58.4 MB（2026-12-03，
  Inno 6.x + `ArchitecturesInstallIn64BitMode=x64compatible`）。`installer.iss` 里
  `[Files]` 原来写 `out\publish\…`，而发布是 `dotnet publish -o out`，已改成 `out\…`。
  仍未做：Authenticode 签名（见上一条决策）、装后静默启动的实测。
- **PresentMon 孤儿进程**：已用 Job Object（`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`）兜住，
  服务被强杀时内核关句柄会连子进程一起收掉；**但还没有真开一局游戏实测**。
- **手机端 `app-native/`**：不在本目录范围（规格 §6，P5）。
- **UDP 自动发现**：服务端已在广播（UDP 8125，3 秒一次，
  `{"app":"monitorx","ip","port","ws_port","pairHint"}`），手机端监听逻辑待 P5。
