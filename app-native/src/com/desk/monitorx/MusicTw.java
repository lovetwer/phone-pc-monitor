package com.desk.monitorx;

/**
 * 音乐页的补间与颜色小工具（由 Music.java 机械拆出，只搬代码不改行为）。
 * 原 Music.Tw 补间类升为顶层类 MusicTw；fmtT/withAlpha/mix 一并搬入。
 */
/**
 * 时长对齐的补间：An 只有 cubic-bezier(.2,.8,.2,1)/800ms 一条曲线，
 * 音乐页还要 .5s cubic-bezier(.22,.61,.36,1)、power3.out、back.out(s)，这里补齐。
 * 一律按 now 与起点时间差算进度，帧率无关。
 */
public final class MusicTw {
    static final int LYR = 0, QUART = 1, BACK = 2;
    long t0;
    int dur = 1;
    int kind = LYR;
    float amt;
    boolean run;

    /** @param at 起点时刻；晚于 now 即为交错延迟。 */
    void play(long at, int durMs, int kind, float amt) {
        t0 = at;
        dur = Math.max(1, durMs);
        this.kind = kind;
        this.amt = amt;
        run = true;
    }

    void snap() { run = false; }
    boolean busy() { return run; }

    /** @return 缓动后的 0~1（back.out 会短暂越过 1）。 */
    float p(long now) {
        if (!run) return 1f;
        float q = (now - t0) / (float) dur;
        if (q <= 0f) return 0f;
        if (q >= 1f) { run = false; return 1f; }
        switch (kind) {
            case QUART: float u = 1 - q; return 1 - u * u * u * u;
            case BACK: {
                float b = q - 1;
                return b * b * ((amt + 1) * b + amt) + 1;
            }
            default: return bez(q);
        }
    }

    /** cubic-bezier(.22,.61,.36,1)：牛顿/二分混合解 x(t)=q 再取 y(t)。 */
    private static float bez(float q) {
        float lo = 0f, hi = 1f, t = q;
        for (int i = 0; i < 12; i++) {
            float x = cb(t, 0f, 0.22f, 0.36f, 1f);
            if (Math.abs(x - q) < 1e-4f) break;
            if (x < q) lo = t; else hi = t;
            t = (lo + hi) * 0.5f;
        }
        return cb(t, 0f, 0.61f, 1f, 1f);
    }

    private static float cb(float t, float p0, float p1, float p2, float p3) {
        float u = 1 - t;
        return u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3;
    }
public static String fmtT(double s) {
    int v = (int) Math.max(0, Math.floor(s));
    return (v / 60) + ":" + ((v % 60) < 10 ? "0" : "") + (v % 60);
}

public static int withAlpha(int color, float a) {
    int al = (int) (((color >>> 24) & 0xFF) * a);
    return (al << 24) | (color & 0xFFFFFF);
}

public static int mix(int from, int to, float q) {
    if (q < 0) q = 0; else if (q > 1) q = 1;
    int a0 = (from >>> 24) & 0xFF, r0 = (from >> 16) & 0xFF, g0 = (from >> 8) & 0xFF, b0 = from & 0xFF;
    int a1 = (to >>> 24) & 0xFF, r1 = (to >> 16) & 0xFF, g1 = (to >> 8) & 0xFF, b1 = to & 0xFF;
    return ((int) (a0 + (a1 - a0) * q) << 24) | ((int) (r0 + (r1 - r0) * q) << 16)
            | ((int) (g0 + (g1 - g0) * q) << 8) | (int) (b0 + (b1 - b0) * q);
}
}
