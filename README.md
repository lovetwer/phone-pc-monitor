# MonitorX（phone-pc-monitor）

把 Android 手机变成 Windows 电脑的第二块监控屏：局域网内实时显示
CPU/GPU/内存/磁盘/网络/温度/风扇/功耗、音乐播放与逐字歌词、游戏帧率，
并可远程锁屏/睡眠/重启/关机、结束进程、查看窗口镜像。

## 架构

| 端 | 目录 | 技术 |
|---|---|---|
| PC 服务端 | `server-cs/` | C# / .NET 8 + Kestrel + WinForms 托盘，LibreHardwareMonitorLib 进程内采集 |
| 手机客户端 | `app-native/` | 原生 Java（无 Gradle、无第三方库），手写 RFC6455 WebSocket |
| 网页端 | `server-cs/web/` | 服务端自带 dashboard，与手机端吃同一份 JSON 契约 |

通信：UDP 8125 局域网发现 → HTTP 8123（页面与 /api）→ WebSocket 8124
（1 Hz 整包 + 12 fps 频谱轻帧）。端口与 JSON 字段名是冻结契约，不要改。

## 构建

服务端（Windows）：
```bat
cd server-cs
dotnet build -c Release
dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o out
```

手机端（无 Gradle，命令行工具链 aapt2 → javac → d8 → apksigner）：
```bash
cd app-native
./build.sh          # release 签名；./build.sh debug 为自测签名
```
前置：JDK 17、Android SDK platform 33 + build-tools 33.0.1。
路径可用环境变量覆盖：`ANDROID_HOME`、`MONITORX_JDK_HOME`。

测试：`dotnet test server-cs/tests/MonitorX.UnitTests`；
另有对真实实例的安全回归脚本 `server-cs/tests/security-checks.sh`，
说明见 `server-cs/tests/README-tests.md`。CI 见 `.github/workflows/build.yml`。

## 首次接入与安全

1. PC 启动 MonitorX，托盘菜单显示 **6 位配对码**；
2. 手机与 PC 同一 Wi-Fi，打开 APP 自动发现，输码换长期 token
   （`POST /api/pair`，token 为 32 字节随机，请求头 `X-Pair-Token`）；
3. 除配对外的全部 /api 与 WS 握手都要 token；127.0.0.1 本机豁免。

安全设计（改造后）：
- 配对码/电源口令定长时间比较；同 IP 连续猜错 5 次锁定 5 分钟；
  /api 按 IP 令牌桶限流（一般 300/分钟、配对与高危写 10/分钟、WS 握手 20/分钟）。
- pairing.json（配对码+token）与 settings.json 的 power_token 落盘用
  **Windows DPAPI** 加密；手机端 token/口令用 **AndroidKeyStore** 加密存储。
  老明文配置可读，保存时自动迁移。
- 关机/重启/睡眠/锁屏与结束进程：客户端有二次确认 UI，服务端强制要求
  请求带 `confirm:true`，没带的直接拒绝。
- /api/power 另需独立的电源口令（settings.json 的 `power_token`，只有本机能改）。
- 更新包校验器 `UpdateChecker`：SHA-256 必校；数据目录放 `updates_pubkey.pem`
  后额外做 RSA 验签。⚠️ 发布签名密钥对尚未生成，当前默认只有哈希校验。

其余约定：服务端只绑局域网网卡 IP + 127.0.0.1（不绑 0.0.0.0）；
WS 校验 Origin 白名单。详细改造记录见 `CHANGES.md`，
历史功能核对见 `_AUDIT.md`。

## 目录

- `app-native/` 手机端源码、构建脚本、自带 README（实测数据与已知差异）
- `server-cs/` 服务端源码、自带 README（发布变体、传感器口径、歌词链路）
- `_tools/` 开发期探针与标定工具（非运行时必需）

## License

MIT，见 `LICENSE`。
