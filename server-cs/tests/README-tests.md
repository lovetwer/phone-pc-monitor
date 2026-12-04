# 测试说明

## 单元测试（server-cs/tests/MonitorX.UnitTests）
覆盖纯逻辑：限流令牌桶、失败锁定、更新包 SHA-256/RSA 验签。
主工程是 net8.0-windows + WinForms，测试工程只链入可独立编译的 Core 文件，
所以 Windows / Linux 都能跑：

```bat
cd server-cs
dotnet test tests\MonitorX.UnitTests
```

## 安全回归（server-cs/tests/security-checks.sh）
对着一个跑起来的 dev 实例打真请求（无 token 401、错 token 时序、海报 key 穿越等），
用法见脚本头部注释。注意必须用局域网 IP 打，回环地址被服务端豁免鉴权。

## 手机端
app-native/tests/PowerActionsTest.java 是纯 JVM 的请求体拼装测试（无 Android 依赖）：
```bash
cd app-native
javac -encoding UTF-8 -d /tmp/mxt src/com/desk/monitorx/PowerActions.java tests/PowerActionsTest.java
java -cp /tmp/mxt com.desk.monitorx.PowerActionsTest
```
