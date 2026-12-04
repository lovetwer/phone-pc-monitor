using System;
using System.Threading;
using MonitorX.Core;
using NAudio.Wave;

namespace MonitorX.Audio;

/// <summary>
/// 声卡回环 → 28 段频谱（0–100）。规格 §4.2 Audio.Spectrum。
/// 量纲已烤进前端公式（apply_cal.py:158：v = 0.10 + 0.90*(sp[k]/100)），
/// 所以频段数、0–100 刻度、60Hz–12kHz 对数分布都不能改。
/// </summary>
public static class Spectrum
{
    public const int Bands = 28;
    const int NFft = 2048;
    const double Gain = 2.5;      // 底噪归一后的放大（对应 SPEC_GAIN 默认值）
    const double Floor = 0.3;

    static readonly object Gate = new();
    static readonly float[] Ring = new float[NFft];
    static readonly float[] Window = new float[NFft];
    static readonly float[] Smoothed = new float[Bands];

    static readonly float[] Re = new float[NFft];
    static readonly float[] Im = new float[NFft];
    static readonly int[] BitRev = new int[NFft];
    static readonly float[] CosT = new float[NFft / 2];
    static readonly float[] SinT = new float[NFft / 2];

    static int[] _bounds = Array.Empty<int>();
    static int _bandRate;

    static Spectrum()
    {
        for (int i = 0; i < NFft; i++) Window[i] = (float)(0.5 - 0.5 * Math.Cos(2 * Math.PI * i / (NFft - 1)));
        int bits = (int)Math.Log2(NFft);
        for (int i = 0; i < NFft; i++)
        {
            int r = 0;
            for (int b = 0; b < bits; b++) if ((i & (1 << b)) != 0) r |= 1 << (bits - 1 - b);
            BitRev[i] = r;
        }
        for (int i = 0; i < NFft / 2; i++)
        {
            CosT[i] = (float)Math.Cos(-2 * Math.PI * i / NFft);
            SinT[i] = (float)Math.Sin(-2 * Math.PI * i / NFft);
        }
    }

    public static void Run()
    {
        Log.Info("Spectrum 启动（WASAPI 环回）");
        double backoff = 0.5;
        while (true)
        {
            bool produced = false;
            string reason = "error";
            try
            {
                reason = Session(ref produced);
            }
            catch (Exception e)
            {
                Log.Warn("频谱采集异常: " + e.Message);
            }

            lock (State.SpecGate) State.Spec = null;
            if (produced) backoff = 0.5;

            double wait = reason == "stale" ? 0.5 : backoff;
            if (reason != "stale") backoff = Math.Min(backoff * 2, 5.0);
            Thread.Sleep(TimeSpan.FromSeconds(wait));
        }
    }

    /// <summary>跑一轮采集，返回结束原因：'stop' / 'stale' / 'error'。</summary>
    static string Session(ref bool produced)
    {
        using var capture = new WasapiLoopbackCapture();
        var fmt = capture.WaveFormat;
        if (fmt.Encoding != WaveFormatEncoding.IeeeFloat)
            throw new NotSupportedException($"回环格式不是 float32（{fmt.Encoding} {fmt.BitsPerSample}bit）");

        int channels = fmt.Channels;
        double sr = fmt.SampleRate;
        BuildBands(sr);

        var lastPkt = State.Now();
        double lastCalc = 0;
        bool prod = false;

        void OnData(object? sender, WaveInEventArgs e)
        {
            if (e.BytesRecorded <= 0) return;
            lastPkt = State.Now();
            try
            {
                int n = e.BytesRecorded / 4;
                var samples = new float[n];
                Buffer.BlockCopy(e.Buffer, 0, samples, 0, n * 4);

                int frames = n / channels;
                lock (Gate)
                {
                    if (frames >= NFft)
                    {
                        int start = (frames - NFft) * channels;
                        for (int i = 0; i < NFft; i++)
                        {
                            float acc = 0;
                            for (int c = 0; c < channels; c++) acc += samples[start + i * channels + c];
                            Ring[i] = acc / channels;
                        }
                    }
                    else
                    {
                        Array.Copy(Ring, frames, Ring, 0, NFft - frames);
                        for (int i = 0; i < frames; i++)
                        {
                            float acc = 0;
                            for (int c = 0; c < channels; c++) acc += samples[i * channels + c];
                            Ring[NFft - frames + i] = acc / channels;
                        }
                    }
                }

                var now = State.Now();
                if (now - lastCalc < 1.0 / 10) return;
                lastCalc = now;

                float[] snapshot;
                lock (Gate) snapshot = (float[])Ring.Clone();
                var spec = Compute(snapshot);
                lock (State.SpecGate) State.Spec = spec;
                Src.Spec = State.Now();
                prod = true;
            }
            catch (Exception ex)
            {
                Log.Warn("频谱计算失败: " + ex.Message);
            }
        }

        capture.DataAvailable += OnData;
        capture.RecordingStopped += (_, _) => { };

        capture.StartRecording();
        try
        {
            while (true)
            {
                Thread.Sleep(500);
                if (State.Now() - lastPkt > 5.0)
                {
                    Log.Warn("频谱 5s 无音频包，重解析默认输出设备");
                    return "stale";
                }
            }
        }
        finally
        {
            produced = prod;
            try { capture.StopRecording(); } catch { }
        }
    }

    static void BuildBands(double sr)
    {
        if ((int)sr == _bandRate && _bounds.Length == Bands + 1) return;
        _bandRate = (int)sr;
        var edges = new double[Bands + 1];
        double hi = Math.Min(12000, sr / 2 - 100);
        for (int i = 0; i <= Bands; i++)
            edges[i] = Math.Log(60) + (Math.Log(hi) - Math.Log(60)) * i / Bands;

        var bounds = new int[Bands + 1];
        int maxBin = NFft / 2 - 1;
        for (int i = 0; i <= Bands; i++)
        {
            int b = (int)(Math.Exp(edges[i]) / (sr / 2) * NFft / 2);
            bounds[i] = Math.Clamp(b, 1, maxBin);
        }
        for (int i = 1; i <= Bands; i++)
            if (bounds[i] <= bounds[i - 1]) bounds[i] = Math.Min(bounds[i - 1] + 1, maxBin);
        _bounds = bounds;
    }

    static int[] Compute(float[] samples)
    {
        Array.Copy(samples, Re, NFft);
        for (int i = 0; i < NFft; i++) { Re[i] *= Window[i]; Im[i] = 0; }

        Fft();

        var mag = new float[NFft / 2];
        for (int i = 0; i < NFft / 2; i++)
            mag[i] = (float)Math.Sqrt(Re[i] * Re[i] + Im[i] * Im[i]);

        var vals = new float[Bands];
        for (int i = 0; i < Bands; i++)
        {
            int a = _bounds[i], b = _bounds[i + 1];
            if (b <= a) { vals[i] = mag[a]; continue; }
            float sum = 0;
            for (int k = a; k < b; k++) sum += mag[k];
            vals[i] = sum / (b - a);
        }

        var outv = new int[Bands];
        for (int i = 0; i < Bands; i++)
        {
            float v = (float)Math.Clamp((vals[i] - Floor) * Gain, 0, 100);
            if (float.IsNaN(v)) v = 0;
            Smoothed[i] = Math.Max(v, Smoothed[i] * 0.82f);
            outv[i] = (int)Smoothed[i];
        }
        return outv;
    }

    /// <summary>原地 radix-2 Cooley-Tukey（长度 2048，固定）。</summary>
    static void Fft()
    {
        for (int i = 0; i < NFft; i++)
        {
            int j = BitRev[i];
            if (j <= i) continue;
            (Re[i], Re[j]) = (Re[j], Re[i]);
            (Im[i], Im[j]) = (Im[j], Im[i]);
        }

        for (int len = 2; len <= NFft; len <<= 1)
        {
            int half = len >> 1;
            int step = NFft / len;
            for (int i = 0; i < NFft; i += len)
            {
                for (int k = 0; k < half; k++)
                {
                    float wr = CosT[k * step], wi = SinT[k * step];
                    int a = i + k, b = a + half;
                    float tr = Re[b] * wr - Im[b] * wi;
                    float ti = Re[b] * wi + Im[b] * wr;
                    Re[b] = Re[a] - tr; Im[b] = Im[a] - ti;
                    Re[a] += tr; Im[a] += ti;
                }
            }
        }
    }
}
