namespace MonitorX.Core;

/// <summary>
/// 各路数据源的存活时间戳。/api/selftest 用它把「数字不动」变成「哪一路断了」。
/// 静默降级是这套系统最难查的病（规格 §5.3）。
/// </summary>
public static class Src
{
    public static double Smtc;
    public static double Lx;
    public static double Lhm;
    public static double Pm;
    public static double Spec;
    public static string Ua = "";

    public static void Touch(ref double field) => field = State.Now();

    public static double? Age(double ts) => ts <= 0 ? null : System.Math.Round(State.Now() - ts, 1);
}
