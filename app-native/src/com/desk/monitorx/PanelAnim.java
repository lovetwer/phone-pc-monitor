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


/** 表盘读数：里程表式逐位滚动。每位一个 0-9 循环的滚轮，读数变化时按变化方向
 *  滚过去（9→0 走进位方向而不是倒退九格）。滚轮位置阻尼逼近（0.22/帧），
 *  读数在边界抖动时是轻摆而不是硬跳。 */
public static final class RollNum {
    private static final int MAXD = 4;
    private final float[] cur = new float[MAXD];    // 各位滚轮当前位置（连续值，可越出 0..9 记圈）
    private final float[] tgt = new float[MAXD];    // 目标位置（整数）
    private int shown = 0;
    private boolean inited = false;

    /** 喂目标读数；每帧调。返回滚轮是否还在动（调用方据此保持重绘）。 */
    boolean set(int v) {
        if (!inited) { snap(v); return false; }
        if (v != shown) {
            int dir = v > shown ? 1 : -1;
            for (int i = 0; i < MAXD; i++) {
                int o = mod10(Math.round(tgt[i])), n = mod10(digitAt(v, i));
                if (o == n) continue;
                int steps = dir > 0 ? (n - o + 10) % 10 : (o - n + 10) % 10;
                tgt[i] += dir * steps;
            }
            shown = v;
        }
        boolean busy = false;
        for (int i = 0; i < MAXD; i++) {
            float d = tgt[i] - cur[i];
            if (d > 0.003f || d < -0.003f) { cur[i] += d * 0.22f; busy = true; }
            else cur[i] = tgt[i];
        }
        return busy;
    }

    /** 直接落位（自检冲顶那种快扫不适合逐位滚）。 */
    void snap(int v) {
        for (int i = 0; i < MAXD; i++) { int d = digitAt(v, i); tgt[i] = d; cur[i] = d; }
        shown = v;
        inited = true;
    }

    /** 复位（数据断连回 N/A 时调，回来直接落位不补播）。 */
    void reset() { inited = false; }

    /** 第 col 位滚轮（0=个位）的连续位置；画的时候取 floor / floor+1 两格。 */
    float wheel(int col) { return cur[col]; }

    private static int digitAt(int v, int i) {
        return (v / (i == 0 ? 1 : i == 1 ? 10 : i == 2 ? 100 : 1000)) % 10;
    }

    private static int mod10(int x) { return ((x % 10) + 10) % 10; }
}
}
