using System;
using System.Text;
using System.Threading;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;
using MonitorX.Core;

namespace MonitorX.Audio;

/// <summary>
/// 麦克风直通：默认录音设备 → 默认播放设备（WASAPI 共享模式，伴奏照常放）。
/// 规格 §4.2 Audio.MicThrough：默认关、增益 ≤0.90、15 分钟自动断。
/// 唯一的物理风险是啸叫，所以增益锁死上限、关掉立刻释放设备。
/// </summary>
public static class MicThrough
{
    const double GainDef = 0.45;
    const double GainMax = 0.90;
    const int MaxSec = 900;
    const double LvlFloor = -76.0;
    const double LvlSpan = 30.0;

    static readonly object Gate = new();
    static bool _on;
    static double _gain = GainDef;
    static double _level;
    static string? _err;
    static double _onSince;
    static int _sr, _inCh, _outCh;
    static long _written;

    static readonly ManualResetEventSlim WantOn = new(false);
    static readonly ManualResetEventSlim Shutdown = new(false);

    public static bool IsOn { get { lock (Gate) return _on; } }

    /// <summary>当前输入电平 0~100，给 12 fps 轻帧用（手机端麦克风特效跟声音大小）。</summary>
    public static double Level { get { lock (Gate) return _level; } }

    public static void Apply(bool? on, double? gain)
    {
        lock (Gate)
        {
            if (gain is not null && !double.IsNaN(gain.Value))
                _gain = Math.Clamp(gain.Value, 0, GainMax);
            if (on is not null)
            {
                _on = on.Value;
                _err = null;
                _level = 0;
                _written = 0;
                if (_on)
                {
                    _onSince = State.Now();
                    WantOn.Set();
                }
                else
                {
                    WantOn.Reset();
                }
            }
        }
        Log.Info($"麦克风直通: {(_on ? "开" : "关")}（增益 {_gain:0.00}）");
    }

    public static string PublicJson()
    {
        lock (Gate)
        {
            var sb = new StringBuilder(160);
            sb.Append('{');
            sb.Append("\"on\":").Append(_on ? "true" : "false");
            sb.Append(",\"gain\":").Append(Math.Round(_gain, 3).ToString("0.###", System.Globalization.CultureInfo.InvariantCulture));
            sb.Append(",\"level\":").Append(Math.Round(_level, 1).ToString("0.#", System.Globalization.CultureInfo.InvariantCulture));
            sb.Append(",\"err\":");
            State.AppendString(sb, _err);
            sb.Append(",\"sr\":").Append(_sr);
            sb.Append(",\"in_ch\":").Append(_inCh);
            sb.Append(",\"out_ch\":").Append(_outCh);
            int left = _on ? Math.Max(0, (int)(MaxSec - (State.Now() - _onSince))) : 0;
            sb.Append(",\"left\":").Append(left);
            sb.Append(",\"written\":").Append(_written);
            sb.Append('}');
            return sb.ToString();
        }
    }

    public static void Run()
    {
        Log.Info("MicThrough 启动（默认关，不占录音设备）");
        double backoff = 0.5;
        while (!Shutdown.IsSet)
        {
            if (!WantOn.Wait(200)) continue;
            Exception? err = null;
            try
            {
                Session();
            }
            catch (Exception e)
            {
                err = e;
            }
            if (Shutdown.IsSet) break;

            if (err is not null)
            {
                Log.Warn("麦克风直通异常: " + err.Message);
                lock (Gate)
                {
                    _on = false;
                    _err = err.Message.Length > 120 ? err.Message[..120] : err.Message;
                }
                WantOn.Reset();
                Thread.Sleep(TimeSpan.FromSeconds(backoff));
                backoff = Math.Min(backoff * 2, 5.0);
            }
            else
            {
                backoff = 0.5;
                lock (Gate) { if (!_on) _level = 0; }
            }
        }
    }

    static void Session()
    {
        using var capture = new WasapiCapture();     // 默认录音设备，共享模式
        var fmt = capture.WaveFormat;
        bool isFloat = fmt.Encoding == WaveFormatEncoding.IeeeFloat;

        using var enumerator = new MMDeviceEnumerator();
        using var render = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        var mix = render.AudioClient.MixFormat;

        lock (Gate)
        {
            _sr = mix.SampleRate;
            _inCh = fmt.Channels;
            _outCh = mix.Channels;
        }

        var buffered = new BufferedWaveProvider(fmt)
        {
            BufferDuration = TimeSpan.FromMilliseconds(200),
            DiscardOnBufferOverflow = true,
        };

        ISampleProvider sp = buffered.ToSampleProvider();
        if (sp.WaveFormat.SampleRate != mix.SampleRate)
            sp = new WdlResamplingSampleProvider(sp, mix.SampleRate);
        if (sp.WaveFormat.Channels == 1 && mix.Channels >= 2)
            sp = new MonoToStereoSampleProvider(sp);
        else if (sp.WaveFormat.Channels > 2)
            sp = new StereoToMonoSampleProvider(sp);

        using var output = new WasapiOut(AudioClientShareMode.Shared, 100);
        output.Init(sp);

        double agc = 1.0;      // AGC 增益跨回调保持（起振快、回落慢）
        capture.DataAvailable += (_, e) =>
        {
            if (e.BytesRecorded <= 0) return;
            double gain;
            lock (Gate) gain = _gain;

            if (isFloat)
            {
                int n = e.BytesRecorded / 4;
                var f = new float[n];
                Buffer.BlockCopy(e.Buffer, 0, f, 0, n * 4);

                // AGC：把输入拉到固定响度（KTV 口感——离麦远近都听得清自己），
                // 只补不削，最多补 ~15dB；起振快回落慢，避免泵动。
                double peak = 0;
                for (int i = 0; i < n; i++) peak = Math.Max(peak, Math.Abs(f[i]));
                double want = peak > 1e-5 ? 0.45 / peak : 1.0;
                want = Math.Clamp(want, 1.0, 6.0);
                agc += (want - agc) * (want > agc ? 0.35 : 0.02);

                double sum = 0;
                for (int i = 0; i < n; i++)
                {
                    double y = Math.Tanh(f[i] * agc * gain * 2.2);   // 软限幅：卷曲不削波，杜绝爆音
                    f[i] = (float)y;
                    sum += y * y;
                }
                var outb = new byte[n * 4];
                Buffer.BlockCopy(f, 0, outb, 0, n * 4);
                buffered.AddSamples(outb, 0, outb.Length);

                int ch = Math.Max(1, fmt.Channels);
                double rms = Math.Sqrt(sum / n);
                double db = rms > 1e-9 ? 20.0 * Math.Log10(rms) : -120.0;
                double lvl = Math.Clamp((db - LvlFloor) * 100.0 / LvlSpan, 0, 100);
                lock (Gate)
                {
                    _written += n / ch;
                    _level = lvl >= _level ? lvl : Math.Max(lvl, _level - 4.0);
                }
            }
            else
            {
                // 非 float 混音格式：不做增益，原样转发（至少能出声）
                buffered.AddSamples(e.Buffer, 0, e.BytesRecorded);
                lock (Gate) _written += e.BytesRecorded / Math.Max(1, fmt.BlockAlign);
            }
        };

        capture.StartRecording();
        output.Play();
        double t0 = State.Now();
        try
        {
            while (WantOn.IsSet && !Shutdown.IsSet)
            {
                Thread.Sleep(50);
                if (State.Now() - t0 > MaxSec)
                {
                    lock (Gate)
                    {
                        _err = $"已自动关闭（连续 {MaxSec / 60} 分钟）";
                        _on = false;
                    }
                    WantOn.Reset();
                    break;
                }
            }
        }
        finally
        {
            try { output.Stop(); } catch { }
            try { capture.StopRecording(); } catch { }
        }
    }
}
