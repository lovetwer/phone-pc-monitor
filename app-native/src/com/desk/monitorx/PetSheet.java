package com.desk.monitorx;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.RectF;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 宠物动作精灵图播放器（API 23 兼容，零第三方库、零视频解码器）。
 *
 * 素材来自 assets/pet/sheet/{xiaotuanzi|naituanmao|xiaojiyou}-{act}.png，
 * 每张是 4×6 的 24 帧透明底网格（单帧 128×128，12fps）。按需解码，LRU 只留 3 张，
 * 老机器内存占用约 4~5MB。
 */
final class PetSheet {
    private static final int CELL = 128, COLS = 4, FRAMES = 24, FRAME_MS = 83;
    /** 精灵图在 960×540 逻辑坐标中的绘制边长；角色脚底位于画布约 90% 处。 */
    private static final float DST = 88f, FOOT_FRAC = 0.90f;
    private static final String[] PREFIX = {"xiaotuanzi", "naituanmao", "xiaojiyou"};

    private Context ctx;
    private final Rect src = new Rect();
    private final RectF dst = new RectF();
    private final LinkedHashMap<String, Bitmap> cache = new LinkedHashMap<String, Bitmap>(4, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) { return size() > 3; }
    };

    void init(Context c) { ctx = c.getApplicationContext(); }

    boolean ready() { return ctx != null; }

    boolean has(int type, String act) {
        if (ctx == null || type < 0 || type > 2 || act == null) return false;
        String key = PREFIX[type] + "-" + act;
        if (cache.containsKey(key)) return true;
        Bitmap b = decode(key);
        if (b == null) return false;
        cache.put(key, b);
        return true;
    }

    private Bitmap decode(String key) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            o.inScaled = false;
            return BitmapFactory.decodeStream(ctx.getAssets().open("pet/sheet/" + key + ".png"), null, o);
        } catch (IOException | OutOfMemoryError ignored) {
            return null;
        }
    }

    /** 在舞台脚底中心画当前帧；tilt 为音乐摇摆等附加倾角（度），scale 为等级成长体型（以脚底为锚点放大）。 */
    boolean draw(Canvas c, int type, String act, long now, float footX, float footY, float tilt, float scale) {
        if (ctx == null || type < 0 || type > 2 || act == null) return false;
        String key = PREFIX[type] + "-" + act;
        Bitmap b = cache.get(key);
        if (b == null) {
            b = decode(key);
            if (b == null) return false;
            cache.put(key, b);
        }
        int f = (int) ((now / FRAME_MS) % FRAMES);
        if (f < 0) f = 0;
        int sx = (f % COLS) * CELL, sy = (f / COLS) * CELL;
        src.set(sx, sy, sx + CELL, sy + CELL);
        float left = footX - DST / 2f, top = footY - DST * FOOT_FRAC;
        dst.set(left - footX, top - footY, left - footX + DST, top - footY + DST);
        int save = c.save();
        c.translate(footX, footY);
        if (scale != 1f) c.scale(scale, scale);
        if (tilt != 0) c.rotate(tilt, 0, -20);
        c.drawBitmap(b, src, dst, null);
        c.restoreToCount(save);
        return true;
    }
}
