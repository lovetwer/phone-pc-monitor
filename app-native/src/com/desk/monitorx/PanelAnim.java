package com.desk.monitorx;

/**
 * 面板页的缓动函数与读数换字效果（由 Panel.java 机械拆出，只搬代码不改行为）。
 */
public final class PanelAnim {

/** 入场补间：An.val(atMs, now, dur) 等价（power2.out），0 = 未起跑、1 = 落位。 */
public static float anVal(long atMs, long now, int dur) {
    if (atMs == 0) return 1f;
    float p = (now - atMs) / (float) dur;
    if (p <= 0f) return 0f;
    if (p >= 1f) return 1f;
    float q = 1f - p;
    return 1f - q * q;
}

/** An.a(from, to, durMs, now) 等价：起点时刻 atMs 上从 from 补到 to。 */
public static float anA(float from, float to, int durMs, long now, long atMs) {
    return from + (to - from) * anVal(atMs, now, durMs);
}

// ══ 起步自检 ═══════════════════════════════════════
/** 首个有效数据包起跑，整个生命周期只跑一次（CAL :3155 if(!introDone) runIntro()）。 */

/** GSAP 的 power 系列就是多项式：Power2 三次；sine.inOut 半余弦。 */
public static float pw2in(float u) { return u * u * u; }

public static float pw2out(float u) { float v = 1 - u; return 1 - v * v * v; }

public static float pw2inOut(float u) {
    if (u < 0.5f) return 4 * u * u * u;
    float v = 2 - 2 * u;
    return 1 - v * v * v * 0.5f;
}

public static float sineInOut(float u) { return (float) (0.5 - 0.5 * Math.cos(Math.PI * u)); }


public static float pct100(double v) {
    return (float) (Double.isNaN(v) ? 0 : Math.max(0, Math.min(100, v)));
}


/** 表盘读数换字过渡：旧数上滑淡出、新数顶上来。 */
public static final class NumFx {
    String cur = "", prev = "";
    long at = 0;

    void set(String s, long now) {
        if (s.equals(cur)) return;
        prev = cur;
        cur = s;
        at = now;
    }

    float p(long now) {
        if (at == 0) return 1f;
        float v = (now - at) / 220f;
        return v >= 1f ? 1f : Math.max(0f, v);
    }
}
}
