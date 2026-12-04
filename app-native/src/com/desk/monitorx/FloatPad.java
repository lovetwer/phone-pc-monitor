package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/**
 * 手柄悬浮小窗（基线 #fgpad：dashboard.html:1188-1206 样式，:2388-2431 行为，:2455-2491 拖动）。
 *
 * 游戏页左滑收起成它，轻点回游戏页；退出游戏模式自动销毁。刻意画在页面层之上：
 * 基线把它放在 #gamep 外面，页面 display:none 时它得留在屏幕上。
 * 触摸监听由宿主注册，这里只给状态、命中区和绘制。
 */
public final class FloatPad {
    public static final float W = 86f, H = 58f;

    private static final float DEF_X = 864f, DEF_Y = 46f;      // fgPos() 兜底 {STG_W-96, 46}
    private static final float DRAG_X = 870f, DRAG_Y = 478f;   // clamp 上限 = STG_W-90 / STG_H-62
    private static final float KEEP_X = 874f, KEEP_Y = 482f;   // 落点校验 = STG_W-86 / STG_H-58
    private static final float ANCHOR_X = 43f, ANCHOR_Y = 29f; // 手指相对左上角
    private static final float DRAG_SLOP = 8f;                 // |dx|+|dy| > 8 才算拖动
    private static final float FPS_CY = 22.4f, TAG_CY = 36.9f; // top:13/33 + 行高一半
    private static final int COL_MISS = 0xFF8A93AD;            // :2418 缺测帧率
    private static final float SH_B = 12f, SH_DY = 5f;         // drop-shadow(0 5px 12px)

    private static final Path BODY = new Path();
    private static final Path DPAD = new Path();

    static {
        BODY.moveTo(25, 6);
        BODY.lineTo(61, 6);
        BODY.cubicTo(72, 6, 80, 13, 82, 24);
        BODY.lineTo(85, 42);
        BODY.cubicTo(85, 52, 77, 56, 70, 51);
        BODY.lineTo(61, 43);
        BODY.lineTo(25, 43);
        BODY.lineTo(16, 51);
        BODY.cubicTo(9, 56, 1, 52, 1, 42);
        BODY.lineTo(4, 24);
        BODY.cubicTo(6, 13, 14, 6, 25, 6);
        BODY.close();
        DPAD.moveTo(12.5f, 12);
        DPAD.lineTo(19.5f, 12);
        DPAD.lineTo(19.5f, 18.5f);
        DPAD.lineTo(26, 18.5f);
        DPAD.lineTo(26, 25.5f);
        DPAD.lineTo(19.5f, 25.5f);
        DPAD.lineTo(19.5f, 32);
        DPAD.lineTo(12.5f, 32);
        DPAD.lineTo(12.5f, 25.5f);
        DPAD.lineTo(6, 25.5f);
        DPAD.lineTo(6, 18.5f);
        DPAD.lineTo(12.5f, 18.5f);
        DPAD.close();
    }

    /** 左上角舞台坐标；宿主收起时写回持久化（localStorage['ppm-fg'] 的对位）。 */
    public float px = DEF_X, py = DEF_Y;

    private boolean shown = false;
    private boolean dragging = false, moved = false;
    private float dsx = 0, dsy = 0;
    private final An in = new An(1f);
    private boolean animating = false;

    private long fpsVer = -1;
    private String fpsTxt = "--";
    private int fpsCol = COL_MISS;

    private Bitmap shadow;
    private static float tagW = 0;
    private static final Paint SP = new Paint(Paint.ANTI_ALIAS_FLAG);

    public boolean shown() { return shown; }
    public boolean animating() { return animating; }
    public float posX() { return px; }
    public float posY() { return py; }

    /** 恢复持久化落点：越界就退回默认位（对齐 fgPos() 的校验）。 */
    public void setPos(float x, float y) {
        if (x >= 4 && y >= 4 && x < KEEP_X && y < KEEP_Y) { px = x; py = y; }
        else { px = DEF_X; py = DEF_Y; }
    }

    /** 游戏页左滑：收起成小窗，数字立刻按最后一包铺上，不等下一帧（:2422-2428）。 */
    public void collapse() {
        shown = true;
        dragging = false;
        moved = false;
        long now = System.currentTimeMillis();
        in.snap(0);
        in.set(1f, 220, now);
    }

    public void show() {
        if (shown) return;
        collapse();
    }

    public void hide() {
        shown = false;
        dragging = false;
        moved = false;
    }

    public boolean hitTest(float x, float y) {
        return shown && x >= px && x <= px + W && y >= py && y <= py + H;
    }

    public void dragBegin(float x, float y) {
        dragging = true;
        moved = false;
        dsx = x;
        dsy = y;
    }

    /** @return 这一帧是否已经位移（基线 touchmove 在 slop 内不动窗）。 */
    public boolean dragTo(float x, float y) {
        if (!dragging) return false;
        if (!moved && Math.abs(x - dsx) + Math.abs(y - dsy) > DRAG_SLOP) moved = true;
        if (!moved) return false;
        px = Math.max(4, Math.min(DRAG_X, x - ANCHOR_X));
        py = Math.max(4, Math.min(DRAG_Y, y - ANCHOR_Y));
        return true;
    }

    /** @return true 表示这是一次拖动（宿主据此落盘），false 表示轻点（回游戏页）。 */
    public boolean dragEnd() {
        dragging = false;
        return moved;
    }

    public void draw(Canvas c, Data d, long now) {
        animating = false;
        if (!shown) return;
        if (d == null || !d.gaming || d.gameExe == null || d.gameExe.isEmpty()) { hide(); return; }
        sync(d);
        float a = in.value(now);
        animating = in.busy();
        float dy = (1f - a) * 8f;
        float x = px, y = py + dy;

        Bitmap sh = shadow();
        if (sh != null) c.drawBitmap(sh, x - SH_B, y - SH_B + SH_DY, null);

        SP.setStyle(Paint.Style.FILL);
        SP.setShader(null);
        SP.setColor(0xFF101728);
        c.save();
        c.translate(x, y);
        c.drawPath(BODY, SP);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setColor(0x33FFFFFF);
        Ui.PS.setStrokeWidth(1f);
        c.drawPath(BODY, Ui.PS);
        SP.setStyle(Paint.Style.FILL);
        SP.setColor(0x26FFFFFF);
        c.drawPath(DPAD, SP);
        c.drawCircle(70, 14, 3, SP);
        c.drawCircle(77, 22, 3, SP);
        c.drawCircle(70, 30, 3, SP);
        c.drawCircle(63, 22, 3, SP);
        c.restore();

        Ui.txtC(c, fpsTxt, x + W / 2f, y + FPS_CY, 17, fpsCol, Ui.MONO_B);
        if (tagW == 0) tagW = Ui.width("FPS", 7, Ui.SANS, 1.6f);
        Ui.txtLS(c, "FPS", x + (W - tagW) / 2f, y + TAG_CY, 7, 0x8CBECDF0, Ui.SANS, 1.6f);
    }

    private void sync(Data d) {
        if (d.rxVer == fpsVer) return;
        fpsVer = d.rxVer;
        if (!d.hasFps) {
            fpsTxt = "--";
            fpsCol = COL_MISS;
            return;
        }
        fpsTxt = String.valueOf(Math.round(d.fps));
        fpsCol = d.fps < 35 ? Ui.GAME_FPS_BAD : (d.fps < 60 ? Ui.GAME_FPS_WARN : Ui.GAME_FPS_GOOD);
    }

    /** 轮廓阴影一次性烘成位图：硬件画布不支持 BlurMaskFilter，离屏是软件光栅。 */
    private Bitmap shadow() {
        if (shadow != null) return shadow;
        int bw = (int) (W + SH_B * 2), bh = (int) (H + SH_B * 2 + SH_DY);
        try {
            Bitmap t = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas tc = new Canvas(t);
            tc.setDensity(Bitmap.DENSITY_NONE);
            tc.translate(SH_B, SH_B);
            SP.setStyle(Paint.Style.FILL);
            SP.setShader(null);
            SP.setColor(0x73000000);
            SP.setMaskFilter(new BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL));
            tc.drawPath(BODY, SP);
            SP.setMaskFilter(null);
            shadow = t;
        } catch (Throwable e) {
            shadow = null;
        }
        return shadow;
    }
}
