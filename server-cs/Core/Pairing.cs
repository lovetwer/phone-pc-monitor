using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace MonitorX.Core;

/// <summary>
/// 配对与鉴权（规格 §3.3）。
/// - 首次启动生成 6 位配对码，写进 pairing.json，托盘窗口显示
/// - 手机/浏览器用配对码换长期 token
/// - 之后所有 /api/*（除 /api/pair）与 WS 升级都要 token
/// - 127.0.0.1 永远放行（给 adb reverse 和本机 curl 留路）
/// </summary>
public static class Pairing
{
    public sealed class Client
    {
        public string Token = "";
        public string Name = "";
        public string Ua = "";
        public long Created;
        public long LastSeen;
    }

    static readonly object Gate = new();
    static string _code = "";
    static readonly List<Client> _clients = new();

    public static string Code { get { lock (Gate) return _code; } }

    public static void Load()
    {
        lock (Gate)
        {
            _code = "";
            _clients.Clear();
            try
            {
                if (File.Exists(Paths.PairingFile))
                {
                    var node = JsonNode.Parse(File.ReadAllText(Paths.PairingFile)) as JsonObject;
                    if (node is not null)
                    {
                        _code = SecretStore.Unprotect(node["code"]?.GetValue<string>() ?? "");
                        if (node["clients"] is JsonArray arr)
                        {
                            foreach (var it in arr)
                            {
                                if (it is not JsonObject o) continue;
                                _clients.Add(new Client
                                {
                                    Token = SecretStore.Unprotect(o["token"]?.GetValue<string>() ?? ""),
                                    Name = o["name"]?.GetValue<string>() ?? "",
                                    Ua = o["ua"]?.GetValue<string>() ?? "",
                                    Created = o["created"]?.GetValue<long>() ?? 0,
                                    LastSeen = o["last_seen"]?.GetValue<long>() ?? 0,
                                });
                            }
                        }
                    }
                }
            }
            catch (Exception e) { Log.Warn("pairing.json 读取失败: " + e.Message); }

            if (!IsSixDigits(_code)) _code = NewCode();
            SaveLocked();
        }
        Log.Info($"配对码: {Code}（托盘菜单可查看/重置）");
    }

    static bool IsSixDigits(string s) => s.Length == 6 && s.All(char.IsDigit);

    static string NewCode()
    {
        // 6 位数字，避开全 0 与前导 0 不好念的情况
        for (int i = 0; i < 100; i++)
        {
            var v = RandomNumberGenerator.GetInt32(100000, 1000000);
            return v.ToString();
        }
        return "123456";
    }

    public static string Reset()
    {
        lock (Gate)
        {
            _code = NewCode();
            _clients.Clear();          // 重置配对码同时踢掉所有已配对客户端
            SaveLocked();
        }
        Log.Info($"配对码已重置: {Code}");
        return Code;
    }

    static void SaveLocked()
    {
        try
        {
            var arr = new JsonArray();
            foreach (var c in _clients)
            {
                arr.Add(new JsonObject
                {
                    ["token"] = SecretStore.Protect(c.Token),
                    ["name"] = c.Name,
                    ["ua"] = c.Ua,
                    ["created"] = c.Created,
                    ["last_seen"] = c.LastSeen,
                });
            }
            var o = new JsonObject { ["code"] = SecretStore.Protect(_code), ["clients"] = arr };
            var tmp = Paths.PairingFile + ".tmp";
            File.WriteAllText(tmp, o.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
            File.Move(tmp, Paths.PairingFile, overwrite: true);
        }
        catch (Exception e) { Log.Warn("pairing.json 写入失败: " + e.Message); }
    }

    /// <summary>用配对码换 token。码不对返回 null。remoteKey（来源 IP）参与失败锁定。</summary>
    public static string? Pair(string code, string name, string ua, string remoteKey = "")
    {
        code = (code ?? "").Trim();
        var nowSec = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        // 6 位配对码只有 90 万种：同 IP 连续猜错要锁定，否则局域网内可暴力穷举
        if (RateLimits.PairGuard.IsLocked(remoteKey, nowSec))
        {
            Log.Warn($"配对尝试被锁定（来源 {remoteKey}），请稍后再试");
            return null;
        }
        lock (Gate)
        {
            // 6 位数字只有 100 万种，能时序化的话几轮就能猜出来 —— 同样走定长时间比较
            if (!IsSixDigits(code) || !SecretEquals(code, _code))
            {
                RateLimits.PairGuard.RecordFailure(remoteKey, nowSec);
                return null;
            }
            RateLimits.PairGuard.RecordSuccess(remoteKey);
            // 长期 token 升到 32 字节（256 位）随机；老 16 字节 token 仍可通过 IsValid 校验，不踢已配对设备
            var token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant();
            var c = new Client
            {
                Token = token,
                Name = string.IsNullOrWhiteSpace(name) ? "未命名设备" : name.Trim()[..Math.Min(name.Trim().Length, 40)],
                Ua = (ua ?? "")[..Math.Min((ua ?? "").Length, 160)],
                Created = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
                LastSeen = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
            };
            _clients.Add(c);
            if (_clients.Count > 32) _clients.RemoveRange(0, _clients.Count - 32);
            SaveLocked();
            Log.Info($"新客户端配对: {c.Name} ({c.Ua})");
            return token;
        }
    }

    public static bool IsValid(string? token)
    {
        if (string.IsNullOrEmpty(token)) return false;
        lock (Gate)
        {
            var c = _clients.FirstOrDefault(x => SecretEquals(x.Token, token));
            if (c is null) return false;
            c.LastSeen = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            return true;
        }
    }

    /// <summary>
    /// 密钥比较（配对码 / token / 电源口令）：两侧各自做 SHA-256，再对定长摘要做
    /// CryptographicOperations.FixedTimeEquals。
    ///
    /// 为什么不直接 FixedTimeEquals(UTF8(a), UTF8(b))：那样必须先挡长度不等，
    /// 而这个短路是「长度立刻出结果、长度对才耗满时间」—— 一样是可测的时序差，
    /// 只是把逐字节猜换成了逐长度猜。摘要长度恒定，耗时与口令长度无关。
    /// 空值早退不泄露信息：空 token 在调用点本来就一律拒绝。
    /// </summary>
    public static bool SecretEquals(string? a, string? b)
    {
        if (string.IsNullOrEmpty(a) || string.IsNullOrEmpty(b)) return false;
        var ha = SHA256.HashData(Encoding.UTF8.GetBytes(a!));
        var hb = SHA256.HashData(Encoding.UTF8.GetBytes(b!));
        return CryptographicOperations.FixedTimeEquals(ha, hb);
    }

    public static List<object> PublicClients()
    {
        lock (Gate)
            return _clients.Select(c => (object)new Dictionary<string, object?>
            {
                ["name"] = c.Name,
                ["ua"] = c.Ua,
                ["created"] = c.Created,
                ["last_seen"] = c.LastSeen,
            }).ToList();
    }
}
