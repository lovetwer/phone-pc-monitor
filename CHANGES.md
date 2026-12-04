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
