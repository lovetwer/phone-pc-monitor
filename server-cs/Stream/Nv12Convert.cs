using System;

namespace MonitorX.Stream;

/// <summary>
/// BGRA → NV12：双线性缩放 + BT.601 limited-range 整数公式。
/// 编码器只吃 NV12，这里是纯 CPU 实现（弱机在手机那头，PC 这边扛得住 1080p30 以内）。
/// </summary>
public static class Nv12Convert
{
    /// <summary>
    /// bgra 为紧凑 BGRA（stride = sw*4）。输出紧凑 NV12：Y 平面 tw*th + UV 交错平面 tw*th/2。
    /// 目标宽高向下取偶（NV12 色度 2x2 子采样要求偶数尺寸）。
    /// </summary>
    public static byte[] Convert(byte[] bgra, int sw, int sh, int tw, int th)
    {
        if (bgra is null) throw new ArgumentNullException(nameof(bgra));
        if (sw <= 0 || sh <= 0) throw new ArgumentOutOfRangeException(nameof(sw));
        tw &= ~1;
        th &= ~1;
        if (tw <= 0 || th <= 0) throw new ArgumentOutOfRangeException(nameof(tw));
        if (bgra.Length < (long)sw * sh * 4) throw new ArgumentException("BGRA 缓冲区长度不足", nameof(bgra));

        var dst = new byte[tw * th * 3 / 2];
        int yPlane = tw * th;

        // ── Y 平面：双线性采样源图 ──
        for (int y = 0; y < th; y++)
        {
            double sy = (y + 0.5) * sh / (double)th - 0.5;
            int y0 = (int)Math.Floor(sy);
            double fy = sy - y0;
            int y1 = y0 + 1;
            if (y0 < 0) { y0 = 0; fy = 0; }
            if (y1 >= sh) y1 = sh - 1;
            if (y0 >= sh) y0 = sh - 1;

            int row0 = y0 * sw * 4, row1 = y1 * sw * 4;
            int drow = y * tw;
            for (int x = 0; x < tw; x++)
            {
                double sx = (x + 0.5) * sw / (double)tw - 0.5;
                int x0 = (int)Math.Floor(sx);
                double fx = sx - x0;
                int x1 = x0 + 1;
                if (x0 < 0) { x0 = 0; fx = 0; }
                if (x1 >= sw) x1 = sw - 1;
                if (x0 >= sw) x0 = sw - 1;

                Bilinear(bgra, row0, row1, x0, x1, fx, fy, out int r, out int g, out int b);
                dst[drow + x] = (byte)(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
            }
        }

        // ── UV 平面：每个 2x2 目标块取其中心对应的源像素（色度采样中心）──
        for (int cy = 0; cy < th / 2; cy++)
        {
            // 目标 2x2 块中心在目标坐标 (2cx+0.5, 2cy+0.5) 一带，映射回源图取最近像素
            double sy = (cy * 2 + 1) * sh / (double)th - 0.5;
            int yy = Clamp((int)Math.Round(sy), 0, sh - 1);
            int drow = yPlane + cy * tw;
            for (int cx = 0; cx < tw / 2; cx++)
            {
                double sx = (cx * 2 + 1) * sw / (double)tw - 0.5;
                int xx = Clamp((int)Math.Round(sx), 0, sw - 1);
                int i = (yy * sw + xx) * 4;
                int b = bgra[i], g = bgra[i + 1], r = bgra[i + 2];
                int o = drow + cx * 2;
                dst[o] = (byte)(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                dst[o + 1] = (byte)(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
            }
        }
        return dst;
    }

    static int Clamp(int v, int lo, int hi) => v < lo ? lo : (v > hi ? hi : v);

    static void Bilinear(byte[] src, int row0, int row1, int x0, int x1, double fx, double fy,
        out int r, out int g, out int b)
    {
        int i00 = row0 + x0 * 4, i10 = row0 + x1 * 4, i01 = row1 + x0 * 4, i11 = row1 + x1 * 4;
        double w00 = (1 - fx) * (1 - fy), w10 = fx * (1 - fy), w01 = (1 - fx) * fy, w11 = fx * fy;
        b = (int)(src[i00] * w00 + src[i10] * w10 + src[i01] * w01 + src[i11] * w11 + 0.5);
        g = (int)(src[i00 + 1] * w00 + src[i10 + 1] * w10 + src[i01 + 1] * w01 + src[i11 + 1] * w11 + 0.5);
        r = (int)(src[i00 + 2] * w00 + src[i10 + 2] * w10 + src[i01 + 2] * w01 + src[i11 + 2] * w11 + 0.5);
    }
}
