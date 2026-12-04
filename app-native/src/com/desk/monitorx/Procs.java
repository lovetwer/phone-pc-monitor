package com.desk.monitorx;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Comparator;

/**
 * 任务管理器页（监控页上滑进入）：全屏进程列表，像电脑任务管理器——
 * 可滚动、点列头排序、每行「结束」按钮杀进程（带二次确认）。
 * 数据 /api/procs 一秒一刷；结束进程走 /api/proc/kill。
 */
public final class Procs {
    public static volatile boolean want = false;

    private static volatile String fresh = null;

    private static final class Row {
        String n;
        int pid;
        float cpu, mem;

        Row(String n, int pid, float cpu, float mem) {
            this.n = n;
            this.pid = pid;
            this.cpu = cpu;
            this.mem = mem;
        }
    }

    private static Row[] rows = new Row[0];
    private static float sumCpu = Float.NaN, memU = Float.NaN, memT = Float.NaN;

    private static float slide = 0, sFrom = 0, sTo = 0;
    private static long sT0 = -1;
    private static final float DUR = 260;

    private static int sortBy = 0;               // 0 CPU  1 内存  2 名称  3 PID
    private static float scroll = 0;

    // 手势
    private static float dnX, dnY, lastY;
    private static boolean dragging = false;

    // 杀进程二次确认
    private static int killPid = -1;
    private static String killName = "";

    private static final int ROW_H = 36, ROW_Y0 = 118, VISIBLE = 11;

    private Procs() { }

    public static void open() {
        if (want) return;
        want = true;
        scroll = 0;
        sFrom = slide;
        sTo = 1;
        sT0 = System.currentTimeMillis();
    }

    public static void close() {
        if (!want) return;
        want = false;
        sFrom = slide;
        sTo = 0;
        sT0 = System.currentTimeMillis();
    }

    public static boolean busy() { return want || slide > 0.002f; }

    public static void setProcs(String json) { fresh = json; }

    // ══ 触摸（整条事件流都进来，见 MainActivity）══

    public static void touch(int act, float x, float y) {
        if (act == MotionEvent.ACTION_DOWN) {
            dnX = x;
            dnY = y;
            lastY = y;
            dragging = false;
            return;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (killPid < 0 && !dragging && Math.abs(y - dnY) > 8) dragging = true;
            if (dragging && killPid < 0) {
                scroll = clampScroll(scroll - (y - lastY));
            }
            lastY = y;
            return;
        }
        if (act == MotionEvent.ACTION_CANCEL) return;

        // UP
        float dx = x - dnX, dy = y - dnY;
        if (killPid >= 0) {
            if (y >= 305 && y <= 350 && x >= 300 && x <= 440) {
                killPid = -1;                       // 取消
            } else if (y >= 305 && y <= 350 && x >= 500 && x <= 640) {
                doKill();                           // 结束
            } else {
                killPid = -1;                       // 点模态外 = 取消
            }
            return;
        }
        if (dragging) return;                       // 拖动滚动过的在 MOVE 里滚完，不算点按/滑动
        // 无 MOVE 的事件流（部分设备/adb）走不到拖动滚动，UP 时按位移补一滚
        if (Math.abs(dy) > 8 && Math.abs(dy) > Math.abs(dx) * 0.8f) {
            scroll = clampScroll(scroll - dy);
            return;
        }
        if (dx < -60 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
            close();                                // 左滑返回（跟音乐/游戏页一致）
            return;
        }
        if ((x - 912) * (x - 912) + (y - 44) * (y - 44) <= 30 * 30) {
            close();                                // × 关闭
            return;
        }
        if (y >= 68 && y <= 106) {                  // 列头排序
            if (x < 320) setSort(2);
            else if (x < 420) setSort(3);
            else if (x < 500) setSort(0);
            else if (x < 660) setSort(1);
            return;
        }
        int row = (int) Math.floor((y - ROW_Y0 + scroll) / ROW_H);
        if (row >= 0 && row < rows.length && x >= 660 && x <= 790) {
            killPid = rows[row].pid;
            killName = rows[row].n;
        }
    }

    private static void setSort(int k) {
        if (sortBy == k) return;
        sortBy = k;
        sortRows();
        scroll = 0;
    }

    private static void sortRows() {
        Comparator<Row> cmp;
        switch (sortBy) {
            case 1: cmp = (a, b) -> Float.compare(b.mem, a.mem); break;
            case 2: cmp = (a, b) -> a.n.compareToIgnoreCase(b.n); break;
            case 3: cmp = (a, b) -> a.pid - b.pid; break;
            default: cmp = (a, b) -> Float.compare(b.cpu, a.cpu); break;
        }
        Arrays.sort(rows, cmp);
    }

    private static float clampScroll(float v) {
        return Math.max(0, Math.min(v, Math.max(0, rows.length - VISIBLE) * ROW_H));
    }

    private static void doKill() {
        final int pid = killPid;
        killPid = -1;
        new Thread(() -> {
            try {
                Net.httpPost("/api/proc/kill", "{\"pid\":" + pid + ",\"confirm\":true}", 4000);
            } catch (Exception ignored) { }
        }, "kill").start();
    }

    // ══ 绘制 ══

    public static void draw(Canvas c, long now) {
        parse();
        if (sT0 >= 0) {
            float t = (now - sT0) / DUR;
            if (t >= 1) {
                slide = sTo;
                sT0 = -1;
            } else {
                t = 1 - (1 - t) * (1 - t) * (1 - t);       // ease-out
                slide = sFrom + (sTo - sFrom) * t;
            }
        }
        if (slide <= 0.002f) return;

        int save = c.save();
        c.translate(0, (1 - slide) * Ui.H);                // 从底部推入
        Ui.drawBackground(c);

        // 表头
        Ui.txtL(c, "任务管理器", 36, 46, 24, Ui.ink, Ui.SANS_B);
        String sum = "";
        if (!Float.isNaN(sumCpu)) sum = "CPU " + nf(sumCpu) + "%";
        if (!Float.isNaN(memU) && !Float.isNaN(memT)) sum += (sum.isEmpty() ? "" : "   ·   ") + "内存 " + nf(memU) + "/" + nf(memT) + "G";
        if (!sum.isEmpty()) {
            float w = Ui.width(sum, 13, Ui.SANS, 0);
            Ui.txtL(c, sum, 866 - w, 46, 13, Ui.dkNameC, Ui.SANS);
        }
        Ui.txtC(c, "×", 912, 44, 26, Ui.dkNameC, Ui.SANS);

        // 列头（可点排序）
        Ui.txtL(c, sortBy == 2 ? "进程 ↓" : "进程", 36, 88, 14, sortBy == 2 ? Ui.ink : Ui.dkNameC, Ui.SANS);
        Ui.txtL(c, sortBy == 3 ? "PID ↓" : "PID", 330, 88, 14, sortBy == 3 ? Ui.ink : Ui.dkNameC, Ui.SANS);
        String cpuL = sortBy == 0 ? "CPU % ↓" : "CPU %";
        float cw = Ui.width(cpuL, 14, Ui.SANS, 0);
        Ui.txtL(c, cpuL, 466 - cw, 88, 14, sortBy == 0 ? Ui.ink : Ui.dkNameC, Ui.SANS);
        String memL = sortBy == 1 ? "内存 ↓" : "内存";
        float mw = Ui.width(memL, 14, Ui.SANS, 0);
        Ui.txtL(c, memL, 636 - mw, 88, 14, sortBy == 1 ? Ui.ink : Ui.dkNameC, Ui.SANS);
        Ui.hline(c, 36, 916, 104, Ui.dark ? 0x1FFFFFFF : 0x14000000, 1);

        // 行（滚动区裁剪）
        int sc = c.save();
        c.clipRect(20, 106, 940, 524);
        int first = (int) (scroll / ROW_H);
        for (int i = first; i < rows.length && i < first + VISIBLE + 2; i++) {
            float yc = ROW_Y0 + i * ROW_H + ROW_H / 2f - scroll;
            if (yc < 80 || yc > 560) continue;
            Row r = rows[i];
            Ui.txtL(c, ellipsize(r.n, 280), 36, yc, 18, Ui.ink, Ui.SANS);
            Ui.txtL(c, String.valueOf(r.pid), 330, yc, 15, Ui.dkNameC, Ui.MONO);
            String cs = nf(r.cpu);
            float cw2 = Ui.width(cs, 15, Ui.MONO, 0);
            Ui.txtL(c, cs, 466 - cw2, yc, 15, Ui.dkNameC, Ui.MONO);
            // CPU 迷你条
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(Ui.dark ? 0x38FFFFFF : 0x2A000000);
            Ui.R.set(478, yc - 9, 566, yc - 3);
            c.drawRoundRect(Ui.R, 3, 3, Ui.P);
            float f = Math.min(1f, r.cpu / 100f);
            if (f > 0.01f) {
                Ui.P.setColor(Ui.dark ? 0xE6FFFFFF : 0xE6202422);
                Ui.R.set(478, yc - 9, 478 + Math.max(4, 88 * f), yc - 3);
                c.drawRoundRect(Ui.R, 3, 3, Ui.P);
            }
            String ms = mem(r.mem);
            float mw2 = Ui.width(ms, 15, Ui.MONO, 0);
            Ui.txtL(c, ms, 636 - mw2, yc, 15, Ui.dkNameC, Ui.MONO);
            // 结束按钮
            Ui.P.setColor(Ui.dark ? 0x33FFFFFF : 0x24000000);
            Ui.R.set(660, yc - 15, 790, yc + 15);
            c.drawRoundRect(Ui.R, 15, 15, Ui.P);
            Ui.rrs(c, 660, yc - 15, 790, yc + 15, 15, Ui.cardBorder, 1.2f);
            String kt = "结束";
            float kw = Ui.width(kt, 14, Ui.SANS, 0);
            Ui.txtL(c, kt, 725 - kw / 2f, yc, 14, Ui.dkNameC, Ui.SANS);
        }
        c.restoreToCount(sc);

        if (rows.length == 0) {
            String e = "等待数据…";
            float w = Ui.width(e, 15, Ui.SANS, 0);
            Ui.txtL(c, e, 480 - w / 2f, 300, 15, Ui.dkNameC, Ui.SANS);
        }

        // 底部提示
        String hint = "左滑或点 × 返回   ·   点「结束」终止进程   ·   点列头排序";
        float hw = Ui.width(hint, 12, Ui.SANS, 1);
        Ui.txtLS(c, hint, 480 - hw / 2f, 533, 12, Ui.lblC, Ui.SANS, 1);

        if (killPid >= 0) modal(c);
        c.restoreToCount(save);
    }

    /** 杀进程二次确认模态。 */
    private static void modal(Canvas c) {
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setShader(null);
        Ui.P.setColor(0x66000000);
        c.drawRect(0, 0, Ui.W, Ui.H, Ui.P);

        Ui.P.setColor(Ui.dark ? 0xFF1D2420 : 0xFFFFFFFF);
        Ui.R.set(270, 185, 690, 355);
        c.drawRoundRect(Ui.R, 18, 18, Ui.P);
        Ui.rrs(c, 270, 185, 690, 355, 18, Ui.cardBorder, 1.2f);

        Ui.txtL(c, "结束进程？", 300, 222, 18, Ui.ink, Ui.SANS_B);
        Ui.txtL(c, "「" + ellipsize(killName, 280) + "」  PID " + killPid, 300, 256, 14, Ui.dkNameC, Ui.SANS);
        Ui.txtL(c, "进程将立即终止，未保存的数据会丢失。", 300, 284, 12, Ui.lblC, Ui.SANS);

        Ui.P.setColor(Ui.dark ? 0x33FFFFFF : 0x24000000);
        Ui.R.set(300, 305, 440, 347);
        c.drawRoundRect(Ui.R, 12, 12, Ui.P);
        Ui.rrs(c, 300, 305, 440, 347, 12, Ui.cardBorder, 1.2f);
        String c1 = "取消";
        Ui.txtL(c, c1, 370 - Ui.width(c1, 14, Ui.SANS, 0) / 2f, 326, 14, Ui.dkNameC, Ui.SANS);

        Ui.P.setColor(0xFFCE4B3C);
        Ui.R.set(500, 305, 640, 347);
        c.drawRoundRect(Ui.R, 12, 12, Ui.P);
        String c2 = "结束";
        Ui.txtL(c, c2, 570 - Ui.width(c2, 14, Ui.SANS, 0) / 2f, 326, 14, 0xFFFFFFFF, Ui.SANS_B);
    }

    private static void parse() {
        String j = fresh;
        if (j == null) return;
        fresh = null;
        try {
            JSONObject d = new JSONObject(j);
            JSONArray a = d.optJSONArray("procs");
            int n = a == null ? 0 : a.length();
            Row[] nr = new Row[n];
            for (int i = 0; i < n; i++) {
                JSONObject o = a.getJSONObject(i);
                nr[i] = new Row(o.optString("n", "?"), o.optInt("pid", 0),
                        (float) o.optDouble("cpu", 0), (float) o.optDouble("mem", 0));
            }
            rows = nr;
            sortRows();
            sumCpu = (float) d.optDouble("cpu", Double.NaN);
            memU = (float) d.optDouble("memU", Double.NaN);
            memT = (float) d.optDouble("memT", Double.NaN);
            scroll = clampScroll(scroll);
        } catch (Exception ignored) { }
    }

    private static String ellipsize(String s, float maxW) {
        if (Ui.width(s, 15, Ui.SANS, 0) <= maxW) return s;
        while (s.length() > 1 && Ui.width(s + "…", 15, Ui.SANS, 0) > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    private static String nf(float v) {
        return v >= 10 ? String.valueOf(Math.round(v)) : String.valueOf(Math.round(v * 10) / 10.0);
    }

    private static String mem(float mb) {
        return mb >= 1024 ? nf(mb / 1024f) + "G" : Math.round(mb) + "M";
    }
}
