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
