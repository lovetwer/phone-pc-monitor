using System.Security.Cryptography;
using MonitorX.Core;
using Xunit;

namespace MonitorX.UnitTests;

public class UpdateCheckerTests
{
    static string TempFile(byte[] data)
    {
        var p = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N") + ".bin");
        File.WriteAllBytes(p, data);
        return p;
    }

    [Fact]
    public void Sha256Hex_MatchesKnownVector()
    {
        // SHA-256("abc") 标准测试向量
        Assert.Equal(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            UpdateChecker.Sha256Hex("abc"u8.ToArray()));
    }

    [Fact]
    public void VerifyPackage_HashOk()
    {
        var data = new byte[] { 1, 2, 3, 4, 5 };
        var p = TempFile(data);
        try
        {
            var r = UpdateChecker.VerifyPackage(p, UpdateChecker.Sha256Hex(data));
            Assert.True(r.Ok);
            Assert.False(r.SignatureChecked);   // 无公钥时明确只做哈希
        }
        finally { File.Delete(p); }
    }

    [Fact]
    public void VerifyPackage_HashMismatch_Rejected()
    {
        var p = TempFile(new byte[] { 9, 9, 9 });
        try
        {
            var r = UpdateChecker.VerifyPackage(p, new string('0', 64));
            Assert.False(r.Ok);
        }
        finally { File.Delete(p); }
    }

    [Fact]
    public void VerifyPackage_NoExpectedHash_Rejected()
    {
        var p = TempFile(new byte[] { 1 });
        try { Assert.False(UpdateChecker.VerifyPackage(p, "").Ok); }
        finally { File.Delete(p); }
    }

    [Fact]
    public void VerifyPackage_RsaSignature_RoundTrip()
    {
        using var rsa = RSA.Create(2048);
        var pem = rsa.ExportRSAPublicKeyPem();
        var data = new byte[] { 7, 7, 7, 7 };
        var p = TempFile(data);
        try
        {
            var sig = rsa.SignData(data, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            File.WriteAllBytes(p + ".sig", sig);
            var r = UpdateChecker.VerifyPackage(p, UpdateChecker.Sha256Hex(data), pem);
            Assert.True(r.Ok);
            Assert.True(r.SignatureChecked);

            // 篡改签名后必须拒绝
            sig[0] ^= 0xFF;
            File.WriteAllBytes(p + ".sig", sig);
            Assert.False(UpdateChecker.VerifyPackage(p, UpdateChecker.Sha256Hex(data), pem).Ok);
        }
        finally { File.Delete(p); if (File.Exists(p + ".sig")) File.Delete(p + ".sig"); }
    }
}
