using System;
using System.IO;
using System.Security.Cryptography;

namespace MonitorX.Core;

/// <summary>
/// 更新包完整性校验（规格：下载后必须校验才允许安装）。
///
/// 现状（诚实标注）：本项目目前没有发布签名私钥/公钥，也没有自动更新下载通道，
/// 所以这里实现的是可落地的两层：
///   1. SHA-256 哈希校验 —— 发布方公布期望哈希，本地算一遍比对，不符拒绝；
///   2. RSA 验签接口（预留）—— 若数据目录放了 updates_pubkey.pem（发布方公钥），
///      VerifyPackage 会额外要求更新包带同名 .sig 签名文件且验签通过；
///      没有公钥文件时只做哈希校验，报告/日志会明确写「未启用签名校验」。
/// 真正的发布验签还差一步：发布流程生成密钥对、把公钥随安装包分发、私钥离线保管。
/// 本类只负责「校验」，不负责下载与安装 —— 校验不过的包，上层不得执行。
/// 纯逻辑、无平台依赖，可独立单元测试（tests/MonitorX.UnitTests）。
/// </summary>
public static class UpdateChecker
{
    public sealed class Result
    {
        public bool Ok;
        public bool SignatureChecked;
        public string Reason = "";
    }

    public static string Sha256Hex(string path)
    {
        using var fs = File.OpenRead(path);
        return Convert.ToHexString(SHA256.HashData(fs)).ToLowerInvariant();
    }

    public static string Sha256Hex(byte[] data) =>
        Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    /// <summary>
    /// 校验更新包。expectedSha256 必填；publicKeyPem 非空时同时验 .sig 签名。
    /// </summary>
    public static Result VerifyPackage(string packagePath, string expectedSha256, string? publicKeyPem = null)
    {
        var r = new Result();
        if (!File.Exists(packagePath)) { r.Reason = "更新包不存在"; return r; }
        if (string.IsNullOrWhiteSpace(expectedSha256)) { r.Reason = "未提供期望 SHA-256，拒绝无校验安装"; return r; }

        string actual;
        try { actual = Sha256Hex(packagePath); }
        catch (Exception e) { r.Reason = "读取更新包失败: " + e.Message; return r; }

        var ha = SHA256.HashData(System.Text.Encoding.ASCII.GetBytes(actual));
        var hb = SHA256.HashData(System.Text.Encoding.ASCII.GetBytes(expectedSha256.Trim().ToLowerInvariant()));
        if (!CryptographicOperations.FixedTimeEquals(ha, hb))
        {
            r.Reason = "SHA-256 不符，更新包可能损坏或被篡改";
            return r;
        }

        if (!string.IsNullOrWhiteSpace(publicKeyPem))
        {
            var sigPath = packagePath + ".sig";
            if (!File.Exists(sigPath)) { r.Reason = "缺少签名文件 " + Path.GetFileName(sigPath); return r; }
            try
            {
                using var rsa = RSA.Create();
                rsa.ImportFromPem(publicKeyPem);
                var data = File.ReadAllBytes(packagePath);
                var sig = File.ReadAllBytes(sigPath);
                var okSig = rsa.VerifyData(data, sig, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                r.SignatureChecked = true;
                if (!okSig) { r.Reason = "RSA 签名验证失败"; return r; }
            }
            catch (Exception e) { r.Reason = "签名验证异常: " + e.Message; return r; }
        }

        r.Ok = true;
        r.Reason = r.SignatureChecked ? "哈希+签名校验通过" : "哈希校验通过（未启用签名校验：无发布公钥）";
        return r;
    }

    /// <summary>约定的公钥文件路径（数据目录 updates_pubkey.pem，放了才启用验签）。</summary>
    public static string PublicKeyPath => Path.Combine(Paths.DataDir, "updates_pubkey.pem");

    /// <summary>读取已配置的发布公钥；没有返回 null（只做哈希校验）。</summary>
    public static string? LoadConfiguredPublicKey()
    {
        try { return File.Exists(PublicKeyPath) ? File.ReadAllText(PublicKeyPath) : null; }
        catch { return null; }
    }
}
