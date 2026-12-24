using System;
using System.Collections.Generic;
using System.Net.Http;
using System.Text.Json;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 天气实况（手机待机钟左侧）：open-meteo 取当前温度/天气码，无密钥。
/// 定位：settings.json 的 weather_city（手机设置页可填）优先，走 open-meteo 地理编码；
/// 空着才用 ip-api 按 IP 猜——IP 定位经常偏到别的城市，是「天气不准」的大头。
/// 10 分钟刷一次；失败保留上一次的值。
/// </summary>
public static class WeatherLoop
{
    // 直连：计划任务进程会沿用系统代理，代理软件关掉后天气也会一起失败
    static readonly HttpClient Http = new(new HttpClientHandler { UseProxy = false })
    {
        Timeout = TimeSpan.FromSeconds(12)
    };

    public static void Run()
    {
        Log.Info("WeatherLoop 启动");
        while (true)
        {
            try { Fetch(); }
            catch (Exception e) { Log.Info("天气刷新失败：" + e.Message); }
            Thread.Sleep(10 * 60 * 1000);
        }
    }

    static void Fetch()
    {
        double lat, lon;
        string city = "";

        if (!string.IsNullOrWhiteSpace(AppSettings.WeatherCity))
        {
            // 手动城市：地理编码拿坐标。失败就整体跳过，别偷偷换成 IP 定位的错城市
            if (!Geocode(AppSettings.WeatherCity, out lat, out lon, out city))
            {
                Log.Info("天气城市地理编码失败：" + AppSettings.WeatherCity);
                return;
            }
        }
        else
        {
            var geo = Http.GetStringAsync("http://ip-api.com/json/?fields=status,lat,lon,city&lang=zh-CN")
                .GetAwaiter().GetResult();
            using var g = JsonDocument.Parse(geo);
            if (g.RootElement.GetProperty("status").GetString() != "success") return;
            lat = g.RootElement.GetProperty("lat").GetDouble();
            lon = g.RootElement.GetProperty("lon").GetDouble();
            city = g.RootElement.GetProperty("city").GetString() ?? "";
        }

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

    /// <summary>城市名 → 坐标。中文优先走 Photon（OSM 数据，区县覆盖好且国内可直连），
    /// 短名优先匹配同名县城（"石门" → "石门县"），避免落到重名的镇/街道；
    /// 匹配不到再退回 open-meteo（大城市的覆盖更稳）。</summary>
    static bool Geocode(string name, out double lat, out double lon, out string city)
    {
        var q = name.Trim();
        // 已经是县级/市级全名就不再补"县"
        string? county = q.EndsWith('县') || q.EndsWith('市') || q.EndsWith('区') ? null : q + "县";
        if (GeocodePhoton(q, county, out lat, out lon, out city)) return true;
        if (GeocodeOpenMeteo(q, out lat, out lon, out city)) return true;
        return GeocodePhoton(q, null, out lat, out lon, out city);
    }

    /// <summary>Photon 搜索（OSM）。preferName 非空时只接受 name 完全相等的结果。</summary>
    static bool GeocodePhoton(string q, string? preferName, out double lat, out double lon, out string city)
    {
        lat = lon = 0;
        city = q;
        try
        {
            var url = "https://photon.komoot.io/api/?q=" + Uri.EscapeDataString(q) + "&limit=8";
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", "MonitorX/1.0");
            using var resp = Http.Send(req);
            var s = resp.Content.ReadAsStringAsync().GetAwaiter().GetResult();
            using var g = JsonDocument.Parse(s);
            if (!g.RootElement.TryGetProperty("features", out var feats) ||
                feats.ValueKind != JsonValueKind.Array) return false;
            JsonElement? pick = null;
            foreach (var f in feats.EnumerateArray())
            {
                if (!f.TryGetProperty("properties", out var pr)) continue;
                string cc = pr.TryGetProperty("countrycode", out var c) ? (c.GetString() ?? "") : "";
                if (cc != "CN") continue;
                string nm = pr.TryGetProperty("name", out var n) ? (n.GetString() ?? "") : "";
                if (preferName is not null && nm != preferName) continue;
                pick = f;
                break;
            }
            if (pick is null) return false;
            var coords = pick.Value.GetProperty("geometry").GetProperty("coordinates");
            lon = coords[0].GetDouble();
            lat = coords[1].GetDouble();
            var props = pick.Value.GetProperty("properties");
            city = props.TryGetProperty("name", out var nn) ? (nn.GetString() ?? q) : q;
            return true;
        }
        catch (Exception e)
        {
            Log.Info("Photon 地理编码失败：" + e.Message);
            return false;
        }
    }

    /// <summary>open-meteo 地理编码（中文名即可，但对区县支持差）。</summary>
    static bool GeocodeOpenMeteo(string name, out double lat, out double lon, out string city)
    {
        lat = lon = 0;
        city = name;
        try
        {
            var url = "https://geocoding-api.open-meteo.com/v1/search?name=" +
                      Uri.EscapeDataString(name) + "&count=1&language=zh&format=json";
            var s = Http.GetStringAsync(url).GetAwaiter().GetResult();
            using var g = JsonDocument.Parse(s);
            if (!g.RootElement.TryGetProperty("results", out var results) ||
                results.ValueKind != JsonValueKind.Array || results.GetArrayLength() == 0)
                return false;
            var r = results[0];
            lat = r.GetProperty("latitude").GetDouble();
            lon = r.GetProperty("longitude").GetDouble();
            string? n = r.TryGetProperty("name", out var nm) ? nm.GetString() : null;
            if (!string.IsNullOrWhiteSpace(n)) city = n!;
            return true;
        }
        catch (Exception e)
        {
            Log.Info("地理编码失败：" + e.Message);
            return false;
        }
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
