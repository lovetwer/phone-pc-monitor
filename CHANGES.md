# 改造记录（分支 muse/optimization）

## 第一阶段 · 安全

前提说明（以本地真实代码为准）：仓库此前已有配对 token 鉴权（Pairing.cs）、
电源口令定长时间比较、Web 端/Android 端电源与杀进程的客户端二次确认。
本阶段补的是真实缺口，不重复造已有功能。

- 配对 Token 强化（server-cs/Core/Pairing.cs）
  - 新签发 token 由 16 字节升到 32 字节随机（64 位十六进制）；老 token 仍可校验，不踢已配对设备。
  - 配对码猜测锁定：同 IP 10 分钟错 5 次锁 5 分钟（RateLimits.PairGuard）；/api/pair 另有令牌桶限流。
  - pairing.json 落盘改 DPAPI 加密（配对码 + 全部 token），老明文可读、下次保存自动迁移。
- 密钥/敏感配置落盘加密（server-cs/Core/SecretStore.cs，新增）
  - Windows DPAPI（CurrentUser）；settings.json 的 power_token 同样加密落盘、老明文自动迁移。
  - 注：原代码并无「Crypto 硬编码密钥」——全仓没有自研加密，本项按「敏感数据静态加密」落地。
  - Android 端 token/powerToken 改 AndroidKeyStore 加密存储（见 app-native TokenStore.java，老明文自动迁移）。
- 数据库 SQL 参数化（server-cs/Lyrics/LyricsEngine.cs）
  - 全仓唯一一处 SQL（读洛雪歌词库，只读、无外部输入拼接）已改 $type 参数化；其余模块无 SQL。
- 高危操作二次确认（服务端强制）
  - /api/power、/api/proc/kill 必须带 confirm:true 才执行，未带一律 400 confirmation required。
  - Android（SettingsActivity 电源、Procs 杀进程）与 Web（dashboard powerAct）均已补 confirm:true；
    两端原有的 4 秒「确认?」/模态确认 UI 保留不动。
  - 电源口令猜测锁定：同 IP 10 分钟错 5 次锁 5 分钟（PowerGuard）。
- 限流与上限（server-cs/Core/RateLimiter.cs，新增；HttpRouter 中间件接入）
  - 按 IP 令牌桶：一般 /api 300/分钟、/api/pair 10/分钟、高危写 10/分钟、WS 握手 20/分钟；回环豁免。
  - 本项目无聊天/通知/文件上传端点（原审计汇报与真实代码不符）；唯一文件落盘路径
    Wall 海报下载加单文件上限，取设置 max_file_mb（默认 10MB，settings.json 可配）。
  - 请求体上限沿用 Kestrel 既有 1MB（Program.cs 原有配置）。
- 更新签名校验（server-cs/Core/UpdateChecker.cs，新增）
  - 原项目无 UpdateChecker/自动更新通道。本次实现校验器：SHA-256 必校 +
    预留 RSA 验签（数据目录放 updates_pubkey.pem 才启用）。
  - ⚠️ 未完成部分：真验签还差发布环节的密钥对（私钥离线保管、公钥随包分发），
    当前默认只有哈希校验，不要对外宣称已做签名验证。
- 新增设置项（settings.json，字段新增不改旧字段）：history_retention_days（默认 90）、max_file_mb（默认 10）。
- csproj 新增包 System.Security.Cryptography.ProtectedData 8.0.0（DPAPI）。

验证状态：待工具链装好后补记（见文末「验证」）。

## 第二阶段 · 可维护性

- 服务端 Program.cs（406 行）拆分部类，只搬代码不改行为：
  Program.cs 只剩 Main（204 行）；局域网发现 → Program.Discovery.cs；
  巡检 → Program.Watchdog.cs；歌词自检 → Program.Probe.cs。
- 手机端拆大文件（机械搬移 + 改引用，javac 全量编译验证通过）：
  - Music.java 1267→1190 行：补间类 Tw 与 fmtT/withAlpha/mix → MusicTw.java。
  - Panel.java 1328→1275 行：缓动函数与 NumFx → PanelAnim.java。
  - SettingsActivity.java 1630→1605 行：行模型 Item → SettingsItem.java；
    文本工具 empty/shortTok/dots/textOf → SettingsText.java（textOf 多传一个 noteId 参数）。
  - MainActivity 三处散落的 new Thread 收拢到统一入口 Bg.java（命名+daemon，不改循环逻辑）。
  - 电源/杀进程请求体抽到纯逻辑类 PowerActions.java（SettingsActivity/Procs 改为调用它）；
    顺带修正：旧 esc() 是直接删掉引号/反斜杠，PowerActions 改为标准 JSON 转义。
- 最小测试：
  - server-cs/tests/MonitorX.UnitTests（xUnit）：限流令牌桶、失败锁定、
    UpdateChecker 的 SHA-256 已知向量/哈希不符拒绝/RSA 验签往返。只链纯逻辑文件，
    不引用 Windows 主工程。⚠️ 本机未跑：dotnet 还原需联网拉 NuGet 包，授权确认超时未获批准。
  - app-native/tests/PowerActionsTest.java（纯 JVM）：已实跑通过（all passed）。
  - 既有 server-cs/tests/security-checks.sh（对真实实例的安全回归）保留，说明汇总在
    server-cs/tests/README-tests.md。
- GitHub Actions（.github/workflows/build.yml）：windows-latest 上 dotnet build 服务端
  + dotnet test；Android 用仓库 build.sh（新增 MONITORX_JDK_HOME 环境变量覆盖 JDK 路径）。
  ⚠️ GitHub 侧未实际执行验证（未 push），runner 上 build-tools 版本差异等需首跑后校准。

## 第三阶段 · 仓库收尾

- 根目录新增 README.md（介绍/架构/构建/安全说明）与 LICENSE（MIT）。
- 历史清理：game_sessions 在原有「最近 30 局」上限外，再按保留天数清理——
  settings.json 的 history_retention_days（默认 90 天），Load 与每局结束时各剪一次。
- 传感器降级：HardwareSensors 短暂读空（1~2 次）不再直接清空——回填上次好值并在
  整包里置 sensors_stale=true；连续 3 次无数据才清空重建（原行为）；采样抛错同样先降级。
  手机端 Data.java 已解析 sensors_stale（字段 sensorsStale），UI 是否展示由后续决定。

## 验证汇总（2026-12-04，本机 Linux）

- ✅ Android：javac（JDK 17 + android-33 android.jar）全量编译通过（含全部拆分与安全改动）；
  桩 R.java 仅用于本地编译（正式构建由 aapt2 生成真 R）。PowerActionsTest 实跑通过。
- ⚠️ 服务端 C#：未完成完整编译验证。dotnet SDK 8.0.428 已装好，但 dotnet build 的
  NuGet 还原需要联网授权，本次授权确认超时、未获批准，按规则未重试。
  已做的替代检查：用 SDK 自带 Roslyn csc 对全部改动过的 C# 文件做无引用语法编译，
  结果零语法错误（CS1xxx 为 0；其余报错均为缺引用的预期项 CS0518/CS0246 等）。
  语义/类型级正确性仍需在能 restore 的环境 `dotnet build` 一次才算数。
- ⚠️ 未做真机/Windows 实测：DPAPI 加解密、服务端实际启动、配对全流程、CI 首跑，
  都需要用户在 Windows 电脑/手机上配合（见交付报告「需要用户操作」清单）。

## 追加功能 · 真·副屏串流（2026-12-04）

定位：把电脑主屏以低延迟 H.264 视频流推到手机，手机当触控副屏（能看、能点、能打字）。
目标机型魅蓝 U20（安卓 6 / Helio P10），设计按弱机上限：720p30 起步、硬解直通 Surface、
解码积压直接丢帧追实时。复用既有鉴权，不开新入口。

### 冻结协议（两端同份实现）
- 传输：WebSocket `ws://{host}:{wsPort}/stream`，与统计通道同端口 8124、同中间件
  X-Pair-Token 鉴权；服务端按路径前缀 /stream 分流到 StreamHub。settings.json 新增
  stream_enabled（默认 true），关闭时 /stream 握手回 403。
- 服务端→手机：一条 WS binary 消息 = 一个 H.264 access unit。帧头 18 字节小端：
  [0]=0x01；[1] flags（0x01 关键帧，0x02 payload 开头带 SPS/PPS）；[2..3] 宽；[4..5] 高；
  [6..9] seq（会话内单调递增，编码器重建不重置）；[10..17] 采集 Unix 毫秒。
  payload = Annex-B H.264，关键帧前拼 SPS/PPS（来自 MF_MT_MPEG_SEQUENCE_HEADER）。
- 手机→服务端（文本 JSON）：{"t":"kf"} 请求关键帧；down/move/up + rclick（归一化坐标
  0..1）；{"t":"text","s"} Unicode 文本；{"t":"key","k"} 命名按键；{"t":"q","tier"} 画质上限。
- 档位：0=854x480@700k，1=960x540@1200k，2=1280x720@2500k（默认），3=1920x1080@4500k，
  目标 30fps，引擎在客户端 cap 内自适应升降档。

### 服务端（server-cs/Stream/，命名空间 MonitorX.Stream）
- ScreenCapture.cs：IScreenCapture + BgraFrame（紧凑 BGRA），抓主显示器整屏。
- DxgiCapture.cs：DXGI Desktop Duplication 全 COM 互操作（无第三方库）。
  AcquireNextFrame 超时返回无帧，其余失败（含 ACCESS_LOST）抛异常触发降级；
  优先 MapDesktopSurface 直读，失败走 staging 纹理（CreateTexture2D+CopyResource+Map）。
- GdiCapture.cs：CopyFromScreen 抓屏 + 32x32 采样 FNV-1a 哈希变化检测（同 WinShot 风格）。
  引擎策略：DXGI 初始化/运行失败只切一次到 GDI 并记 Log.Warn。
- Nv12Convert.cs：双线性缩放 + BT.601 limited 整数公式 BGRA→NV12，目标尺寸向下取偶。
- H264Encoder.cs：Media Foundation CMSH264EncoderMFT 互操作。输出先行配置、从输出类型
  读 sequence header；输出做 Annex-B 归一化（Annex-B 原样 / AVCC 4 字节长度转起始码），
  首 NAL 类型 5 判关键帧。改尺寸/码率与强制关键帧都走整机 Recreate（重建后首帧必为
  SPS/PPS+IDR），不使用 ICodecAPI。
- StreamEngine.cs：采集→缩放转换→编码→组帧头→广播回调。seq 会话内单调；
  自适应每 2 秒评估：有丢帧降一档，连续 5 窗口无丢帧且未到 cap 升一档。
- StreamHub.cs：每客户端发送队列上限 20 帧 / 1.2MB；非关键帧遇满丢弃并标记 desync
  （期间非关键帧全丢），关键帧到达清队列并解除 desync；全部客户端 desync 时向引擎
  请求关键帧。输入消息走 Core.RateLimiter 限速（240/s）。首个客户端 Start 引擎、
  末个断开 Stop。接收侧分发 down/move/up/rclick/text/key/kf/q。
- InputInjector.cs：SendInput 互操作。触控归一化坐标用 MOUSEEVENTF_ABSOLUTE|VIRTUALDESK
  映射；text 逐 UTF-16 code unit 以 KEYEVENTF_UNICODE 注入；key 按 VK 表（回车/Esc/退格/
  Tab/方向/Del/Win）。
- 接线：AppSettings 加 StreamEnabled（stream_enabled 的 Load/Save/Public 的 stream_on/
  SetStreamEnabled）；HttpRouter.Map 增 StreamHub 参数，WS 中间件在既有鉴权通过后按
  /stream 分流、stream_enabled=false 时 Accept 前 403；POST /api/settings 增 stream_enabled
  （与 standby_hold 同口径）；Program.cs 创建 StreamHub 传入。

### 手机端（app-native）
- StreamProto.java：纯 Java 协议解析（帧头/Annex-B NAL 扫描/SPS·PPS 摘取），无 android
  依赖，可单测。起始码兼容 3/4 字节，csd 按含起始码摘取。
- StreamClient.java：照 Net.java 手写 WS（路径 /stream、带 X-Pair-Token、ping 必回 pong、
  45s 读超时、二进制分片拼接），无自动重连，断开由 UI 决定。
- StreamDecoder.java：MediaCodec("video/avc") 硬解直通 Surface，禁止 byte[] 拷贝路径。
  seq 跳变且非关键帧 → desync + 节流 1 次/秒请求关键帧，desync 期间只收关键帧；
  dequeueInputBuffer 5ms 拿不到即丢帧追实时；尺寸变化或 SPS 变化 release 后等关键帧重配；
  surface 销毁释放 codec 但保留 SPS/PPS 供快速重配。异常自停并回调，不崩 UI。
- Stream.java：覆盖层（加到 android.R.id.content）：居中 letterbox 的 SurfaceView +
  状态字 + ✕/⌨ 按钮 + 底部键盘面板（输入框/发送/键帽排）。触摸按 SurfaceView 自身
  宽高归一化：DOWN/MOVE(33ms 节流)/UP，长按 600ms 且位移 <12px → 先 up 再 rclick 并
  消费本次触摸，只认主指针。连上先发 {"t":"q","tier":2}。suspend（onPause）全停并显示
  「已暂停，点按恢复」，点覆盖层 resume；未配对显示提示且不连接。
- Mirror.java：列表态/镜像态顶栏加「整屏串流」按钮（725..855, 24..64），UP 时在 × 与
  行选择之前命中置 streamWanted；既有手势未动。
- MainActivity.java：Mirror.touch 后检查 streamWanted → 关 Mirror 开 Stream；
  onBackPressed 先关 Stream；onPause 调 Stream.suspend()。其余逻辑未动。

### 验证状态（2026-12-04，本机 Linux，集成时复跑）
- ✅ Android：javac（JDK 17 + android-33 android.jar + 桩 R）全量编译通过，0 error；
  tests/StreamProtoTest.java 纯 JVM 实跑 all passed（帧头字段、SPS/PPS 逐字节、
  3/4 字节起始码、坏帧拒绝）。
- ⚠️ 服务端 C#：仍未做完整编译（NuGet 还原联网授权限制，未重试）。替代检查复跑：
  Roslyn csc /nostdlib 对 server-cs 全部 45 个 .cs 语法编译，CS1xxx 语法错误 = 0，
  其余为缺引用预期错误（CS0518/CS0246/CS0103 等）。
- ⚠️ 未验证（需真机/Windows）：DXGI vtable 槽位（尤其 DeviceContext 的 Map/CopyResource
  计数）、MF 编码器类型协商与首帧 SPS/PPS+IDR 输出、COM out object 的引用计数配平、
  显示器旋转未处理（竖屏画面会带旋转）、U20 上硬解兼容与端到端延迟、触控手感。
  服务端 DxgiCapture 任一失败会自动降级 GDI 路径，首测可先看日志确认实际走的哪条。
