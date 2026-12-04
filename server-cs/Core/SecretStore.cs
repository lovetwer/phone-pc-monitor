using System;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace MonitorX.Core;

/// <summary>
/// 敏感字符串落盘加密：Windows 上用 DPAPI（ProtectedData, CurrentUser 作用域），
/// 文件被拷走也读不出明文。值带前缀 "dpapi:v1:" 以便与老明文共存/迁移：
/// - Protect()：明文 → 带前缀的密文（非 Windows 开发环境退回明文，不阻断调试）；
/// - Unprotect()：带前缀 → 解密；无前缀 → 原样返回（老明文，调用方下次保存时自动迁移）。
/// 依赖包 System.Security.Cryptography.ProtectedData（csproj 已加）。
/// </summary>
public static class SecretStore
{
    public const string Prefix = "dpapi:v1:";

    public static bool IsProtected(string? s) =>
        s is not null && s.StartsWith(Prefix, StringComparison.Ordinal);

    public static string Protect(string? plain)
    {
        if (string.IsNullOrEmpty(plain)) return "";
        if (IsProtected(plain)) return plain!;
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return plain!;
        try
        {
            var enc = ProtectedData.Protect(
                Encoding.UTF8.GetBytes(plain), null, DataProtectionScope.CurrentUser);
            return Prefix + Convert.ToBase64String(enc);
        }
        catch (Exception e)
        {
            Log.Warn("DPAPI 加密失败，退回明文存储: " + e.Message);
            return plain!;
        }
    }

    public static string Unprotect(string? stored)
    {
        if (string.IsNullOrEmpty(stored)) return "";
        if (!IsProtected(stored)) return stored!;   // 老明文
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return stored!;
        try
        {
            var dec = ProtectedData.Unprotect(
                Convert.FromBase64String(stored![Prefix.Length..]), null,
                DataProtectionScope.CurrentUser);
            return Encoding.UTF8.GetString(dec);
        }
        catch (Exception e)
        {
            // 换了 Windows 用户/机器拷过来的文件会解不开：返回空而不是抛错，
            // 上层（配对/口令）会因此要求重新配对/重设，而不是崩溃或误放行。
            Log.Warn("DPAPI 解密失败（文件可能来自其他用户/机器），按空值处理: " + e.Message);
            return "";
        }
    }
}
