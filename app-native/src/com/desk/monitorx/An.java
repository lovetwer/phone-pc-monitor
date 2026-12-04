package com.desk.monitorx;

/**
 * 单值补间（替代 CSS transition）。
 *
 * 规格 §6.2 #2/#10：进度条原来是 `width .8s cubic-bezier(.2,.8,.2,1)`，
 * 原生用同一条曲线插值，观感才对得上；线性或指数近似都会看出差别。
 */
public final class An {
    private float from, to, cur;
    private long t0;
    private int dur = 800;
    private boolean running;

    private static final float X1 = 0.2f, Y1 = 0.8f, X2 = 0.2f, Y2 = 1f;

    public An(float v) { from = to = cur = v; }

    public void snap(float v) { from = to = cur = v; running = false; }
    public float target() { return to; }
    public boolean busy() { return running; }

    public void set(float v, long now) { set(v, 800, now); }

    public void set(float v, int durMs, long now) {
        if (Math.abs(v - to) < 0.01f) return;
        from = cur;
        to = v;
        t0 = now;
        dur = Math.max(1, durMs);
        running = true;
    }

    public float value(long now) {
        if (!running) return to;
        float p = (now - t0) / (float) dur;
        if (p >= 1f) { cur = to; running = false; return to; }
        if (p < 0f) p = 0f;
        cur = from + (to - from) * ease(p);
        return cur;
    }

    /** cubic-bezier(.2,.8,.2,1)：先用牛顿法解 x(t)=p，再取 y(t)。 */
    private static float ease(float p) {
        float lo = 0f, hi = 1f, t = p;
        for (int i = 0; i < 12; i++) {
            float x = bez(t, 0f, X1, X2, 1f);
            if (Math.abs(x - p) < 1e-4f) break;
            if (x < p) lo = t; else hi = t;
            t = (lo + hi) * 0.5f;
        }
        return bez(t, 0f, Y1, Y2, 1f);
    }

    private static float bez(float t, float p0, float p1, float p2, float p3) {
        float u = 1 - t;
        return u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3;
    }
}
