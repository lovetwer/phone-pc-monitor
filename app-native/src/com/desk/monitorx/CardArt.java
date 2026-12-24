package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * 首页左下角卡片的封面 / 海报缩略图缓存。
 *
 * 两张图各自按 key 懒加载：key 不变不重复请求，换歌 / 换游戏才清旧图重拉；
 * 解码时按 inSampleSize 缩到 ~256px，避免把原尺寸海报塞进 U20 的内存。
 * 图片到位后回调 onReady 让界面补一帧，不靠持续排帧空转。
 */
public final class CardArt {
    private static final int THUMB = 256;

    private final Slot music = new Slot();
    private final Slot game = new Slot();
    private final Runnable onReady;

    public CardArt(Runnable onReady) { this.onReady = onReady; }

    /** 每帧调；会按当前音乐 / 游戏状态决定是否发起后台拉取。 */
    public void sync(Data d, long now) {
        boolean mHas = d.mHas && d.mTitle != null && !d.mTitle.isEmpty();
        String mKey = mHas ? d.mTitle + "|" + d.mArtist : "";
        String mPath = "/api/music/art?k=" + Net.enc(mKey);
        music.sync(mKey, mPath, now, onReady);

        boolean gHas = d.gaming && d.gameName != null && !d.gameName.isEmpty();
        String gKey = gHas ? (!d.gameExe.isEmpty() ? d.gameExe : d.gameName) : "";
        String gPath = "/api/game/wall?k=" + Net.enc(gKey);
        game.sync(gKey, gPath, now, onReady);
    }

    /** 音乐封面：优先复用音乐页已拉好的高清 sharedArt，省一次请求。 */
    public Bitmap art(Data d) {
        String key = (d.mTitle == null ? "" : d.mTitle) + "|" + (d.mArtist == null ? "" : d.mArtist);
        if (key.equals(Music.sharedArtKey) && Music.sharedArt != null) return Music.sharedArt;
        return music.bmp;
    }

    public Bitmap wall() { return game.bmp; }

    private static final class Slot {
        volatile Bitmap bmp = null;
        volatile boolean busy = false;
        private String key = "";
        private int tries = 0;
        private long nextAt = 0;

        void sync(String wantKey, String path, long now, Runnable onReady) {
            if (!wantKey.equals(key)) {
                key = wantKey;
                Bitmap old = bmp;
                bmp = null;
                if (old != null) old.recycle();
                tries = 0;
                nextAt = now;
                busy = false;
            }
            if (wantKey.isEmpty() || bmp != null || busy || tries >= 3 || now < nextAt) return;
            busy = true;
            final String k = key;
            new Thread(() -> {
                Bitmap bm = null;
                try {
                    byte[] b = Net.httpBytes(path, 8000);
                    if (b != null && b.length >= 256) {
                        BitmapFactory.Options op = new BitmapFactory.Options();
                        op.inPreferredConfig = Bitmap.Config.ARGB_8888;
                        op.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(b, 0, b.length, op);
                        int side = Math.max(op.outWidth, op.outHeight);
                        op.inSampleSize = side > THUMB ? Math.max(1, side / THUMB) : 1;
                        op.inJustDecodeBounds = false;
                        bm = BitmapFactory.decodeByteArray(b, 0, b.length, op);
                    }
                } catch (Exception ignored) { }
                if (!k.equals(key)) {
                    if (bm != null) bm.recycle();
                    busy = false;
                    return;
                }
                busy = false;
                if (bm != null) {
                    bmp = bm;
                    tries = 0;
                    onReady.run();
                } else if (++tries < 3) {
                    nextAt = System.currentTimeMillis() + (tries == 1 ? 3000 : 7000);
                }
            }, "card-art").start();
        }
    }
}
