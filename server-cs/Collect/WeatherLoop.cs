using System;
using System.Collections.Generic;
using System.Net.Http;
using System.Text.Json;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 天气实况（手机待机钟左侧）：ip-api 定位 + open-meteo 取当前温度/天气码，无密钥。
/// 半小时刷一次；失败保留上一次的值。
/// </summary>
public static class WeatherLoop
{
    static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(12) };

    public static void Run()
    {
        Log.Info("WeatherLoop 启动");
        while (true)
        {
            try { Fetch(); }
            catch (Exception e) { Log.Info("天气刷新失败：" + e.Message); }
            Thread.Sleep(30 * 60 * 1000);
        }
    }

    static void Fetch()
    {
        var geo = Http.GetStringAsync("http://ip-api.com/json/?fields=status,lat,lon,city&lang=zh-CN")
            .GetAwaiter().GetResult();
        using var g = JsonDocument.Parse(geo);
        if (g.RootElement.GetProperty("status").GetString() != "success") return;
        double lat = g.RootElement.GetProperty("lat").GetDouble();
        double lon = g.RootElement.GetProperty("lon").GetDouble();
        string city = g.RootElement.GetProperty("city").GetString() ?? "";

        var url = "https://api.open-meteo.com/v1/forecast?latitude=" +
                  lat.ToString("0.####", System.Globalization.CultureInfo.InvariantCulture) +
                  "&longitude=" + lon.ToString("0.####", System.Globalization.CultureInfo.InvariantCulture) +
                  "&current=temperature_2m,weather_code&timezone=auto";
        var wx = Http.GetStringAsync(url).GetAwaiter().GetResult();
        using var w = JsonDocument.Parse(wx);
        var cur = w.RootElement.GetProperty("current");
        double temp = cur.GetProperty("temperature_2m").GetDouble();
        int code = cur.GetProperty("weather_code").GetInt32();

        var (text, icon) = CodeText(code);
        Core.State.Set("weather", new Dictionary<string, object>
        {
            ["city"] = city,
            ["temp"] = Math.Round(temp, 1),
            ["text"] = text,
            ["icon"] = icon,
        });
        Log.Info($"天气：{city} {temp:0.#}° {text}");
    }

    static (string Text, string Icon) CodeText(int code) => code switch
    {
        0 => ("晴", "sun"),
        1 or 2 => ("多云", "cloud"),
        3 => ("阴", "overcast"),
        45 or 48 => ("雾", "fog"),
        51 or 53 or 55 or 56 or 57 => ("毛毛雨", "rain"),
        61 or 63 or 65 or 66 or 67 or 80 or 81 or 82 => ("雨", "rain"),
        71 or 73 or 75 or 77 or 85 or 86 => ("雪", "snow"),
        95 or 96 or 99 => ("雷雨", "storm"),
        _ => ("", "cloud"),
    };
}
