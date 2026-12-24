package com.desk.monitorx;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

/**
 * 唯一的主界面：一个硬件加速 View，像素活由 HWUI 的 RenderThread 交给 GPU。
 *
 * 规格 §6.1 原本选 SurfaceView + lockHardwareCanvas()，但 U20 的 Flyme 6.3 虽然报
 * sdk=23，framework.jar 里的 SurfaceHolder 却没有这个方法 —— 运行时 NoSuchMethodError，
 * 只能退回 CPU 光栅化（实测 render 线程 27–30% 单核、呈现只有 1–10 fps）。
 * 普通 View 所在窗口本身就是硬件加速的：onDraw 只录显示列表，渐变/圆角/文字的实际
 * 栅格化在 GPU 上，1920×1080 全分辨率和满动效都保得住。
 *
 * 保留上一版的优化：面板静止跳帧（data.rxVer + Panel.animBusy）。耗时埋点全部收在
 * {@link Ui#TRACE} 后面，默认关闭 —— 开着实测多耗 1~2ms/帧。
 */
public class MainActivity extends Activity implements Net.Sink {

    private Stage stage;
    private FrameLayout root;
    private Pet3D.View pet3d;
    private boolean pet3dShown = false;
    private final Data data = new Data();
    private Renderer r;
    private Discovery disc;
    private volatile boolean linkUp = false;
    private volatile long linkDownSince = 0;

    private final Handler mh = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private boolean tickerQueued;

    /** 渲染方式必须可见：静默退化会让所有性能指标失去意义。 */
    private static volatile boolean hwCanvas = true;
    private static volatile String canvasWhy = null;
    private static volatile long frames = 0;

    public static boolean hwCanvas() { return hwCanvas; }
    public static String canvasWhy() { return canvasWhy; }
    public static long frameCount() { return frames; }

    private float lx = 0, ly = 0;      // 最近一次按下点的逻辑坐标
    private long downAt = 0;
    private boolean longFired = false;
    private boolean petTouchActive = false;   // 按下点落在右下角宠物剧场内：整段手势归宠物，不触发长按/滑动

    // 静止跳帧：面板页数据没变、没有补间在跑时不重画
    private long drawnVer = -1;
    private int drawnScreen = -1;
    private volatile boolean mustDraw = false;

    // 排帧节奏（只观测，不参与判定）
    private long lastDrawAt = 0, gapSum = 0, gapMax = 0;
    private int gapSamples = 0;
    private long spikeAgo = 0, spikeParse = 0;
    private static volatile long parseAt = 0;
    private static volatile long parseCost = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Cfg.get().load(this);
        // 开发/自测兜底：adb 可以直接灌地址（正式接入仍靠 UDP 发现，见规格 §3.5）
        Intent it = getIntent();
        if (it != null && it.getStringExtra("host") != null) {
            Cfg c = Cfg.get();
            c.host = it.getStringExtra("host");
            if (it.getIntExtra("port", 0) > 0) c.httpPort = it.getIntExtra("port", 8123);
            if (it.getIntExtra("ws", 0) > 0) c.wsPort = it.getIntExtra("ws", 8124);
            c.save();
        }
        if (it != null && it.hasExtra("pet3d")) {
            Cfg.get().pet3d = it.getBooleanExtra("pet3d", true);
            Cfg.get().save();
        }
        Ui.init();
        r = new Renderer(data, this::forceDraw);
        r.init(this);                                    // 震动器（报警要震，见 Renderer.buzz）
        r.panel.pet.init(this);                          // 宠物养成存档（等级/心情/饱食/形态）
        if (it != null && it.hasExtra("petType")) r.panel.pet.selectPet(it.getIntExtra("petType", 0));
        if (it != null && it.hasExtra("dbgAct")) Pet3D.View.DBG_ACT = it.getStringExtra("dbgAct");

        // 副屏常驻三件套：常亮 + 开机自启时点亮屏幕 + 锁屏上直接显示
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        immersive();

        stage = new Stage(this);
        root = new FrameLayout(this);
        root.addView(stage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        pet3d = new Pet3D.View(this);
        pet3d.setVisibility(View.GONE);
        root.addView(pet3d, new FrameLayout.LayoutParams(1, 1));
        setContentView(root);

        // 没配过服务器 → 先去配对页
        if (!Cfg.get().hasServer()) {
            startActivity(new Intent(this, PairActivity.class));
        } else {
            Net.get().setSink(this);
            Net.get().start();
            Svc.start(this);
            startDiscovery();
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 11);
        }
    }

    private void immersive() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) {
            immersive();
            r.requestFullClear();
            forceDraw();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Cfg.get().load(this);
        if (Cfg.get().hasServer()) {
            Net.get().setSink(this);
            Net.get().start();
            startDiscovery();
        }
        running = true;
        if (pet3d != null) {
            pet3d.resumeGL();
            syncStageSize();
        }
        r.requestFullClear();
        forceDraw();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopDiscovery();
        running = false;
        mh.removeCallbacks(ticker);
        tickerQueued = false;
        if (pet3d != null) {
            pet3dShown = false;
            pet3d.setVisibility(View.GONE);
            pet3d.pauseGL();
        }
    }

    @Override
    public void onBackPressed() {
        // 副屏是常驻监控：在子页/浮层上按系统返回先回主面板，不直接杀掉整个 App
        if (Procs.busy()) { Procs.close(); forceDraw(); return; }
        if (Mirror.busy()) { Mirror.close(); forceDraw(); return; }
        if (r.screen == Renderer.MUSIC) { r.exitMusic(); forceDraw(); return; }
        if (r.screen == Renderer.GAME) { r.exitGame(); forceDraw(); return; }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopDiscovery();
        Net.get().clearSink(this);
        if (pet3d != null) pet3d.shutdown();
    }

    // ══ UDP 发现常驻：换网/PC 换 IP 自动重发现 ═══════════
    // 在线只纠端口、不换机器；掉线 5s 后才自动换到信标里的机器
    // （换机器意味着重新配对，拿旧 token 打过去走 401 重配流程兜底）。
    private void startDiscovery() {
        if (disc != null) return;
        disc = new Discovery();
        disc.start(this, (ip, port, ws, hostname) -> {
            Cfg c = Cfg.get();
            boolean sameHost = ip.equals(c.host);
            if (sameHost && c.httpPort == port && c.wsPort == ws) return;
            if (!sameHost && linkUp) return;
            if (!sameHost && linkDownSince > 0
                    && SystemClock.uptimeMillis() - linkDownSince < 5000) return;
            c.host = ip;
            c.httpPort = port;
            c.wsPort = ws;
            c.save();
            String name = hostname == null || hostname.isEmpty() ? ip : hostname + "（" + ip + "）";
            Svc.note(this, "已发现电脑 " + name + "，自动重连");
            Net.get().stop();
            Net.get().setSink(this);
            Net.get().start();
        });
    }

    private void stopDiscovery() {
        if (disc != null) {
            disc.stop();
            disc = null;
        }
    }

    // ══ 排帧 ════════════════════════════════════════════
    private final Runnable ticker = () -> {
        tickerQueued = false;
        Stage s = stage;
        if (running && s != null) s.invalidate();
    };

    /** 有动画就贴着 vsync 连排，静止降到 1 次/秒（待机屏按秒对齐翻页时钟）。 */
    private void afterFrame(boolean anim, long now) {
        if (anim) {
            mh.removeCallbacks(ticker);
            tickerQueued = false;
            // postInvalidateOnAnimation() 走 Choreographer 的 ANIMATION 段，实测在
            // Flyme 6.3 上只排到 ~8Hz（帧间隔 143ms）；直接 post 走 TRAVERSAL 段才吃满 vsync。
            // 老机模式对齐基线 OLD_DROID 的 setTimeout(loop,110)：约 9fps，够动但不烧机。
            if (Cfg.get().oldMode) mh.postDelayed(pacer, 110);
            else mh.post(pacer);
        } else if (!tickerQueued) {
            long delay = r.screen == Renderer.STANDBY ? (1000 - (now % 1000) + 8) : 1000;
            tickerQueued = true;
            mh.postDelayed(ticker, delay);
        }
    }

    private final Runnable pacer = () -> {
        Stage s = stage;
        if (running && s != null) s.invalidate();
    };

    /** 新数据/触摸时立刻画一帧，不等定时器。 */
    public void forceDraw() {
        mustDraw = true;
        mh.removeCallbacks(ticker);
        tickerQueued = false;
        Stage s = stage;
        if (s == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) s.invalidate();
        else mh.post(ticker);
    }

    private int laidW = -1, laidH = -1;

    /**
     * 舞台尺寸自检：Renderer 的 scale / ox / oy 与 Ui.pxScale 只在 onSizeChanged 里更新。
     * 万一某次尺寸变化没走到 onSizeChanged（或被系统小窗/过渡改过尺寸），在真正画之前再对一次，
     * 保证永远不会用旧的 scale（最坏是默认 1.0 = 半个屏幕大的面板）往画布上画。
     */
    private void syncStageSize() {
        Stage s = stage;
        if (s == null) return;
        int w = s.getWidth(), h = s.getHeight();
        if (w <= 0 || h <= 0) return;
        if (w == laidW && h == laidH) return;
        laidW = w; laidH = h;
        r.layout(w, h);
        layoutPet3D(w, h);
    }

    private void layoutPet3D(int w, int h) {
        if (pet3d == null || w <= 0 || h <= 0) return;
        float sc = Math.min(w / Ui.W, h / Ui.H);
        float ox = (w - Ui.W * sc) / 2f, oy = (h - Ui.H * sc) / 2f;
        pet3d.layoutIn(ox, oy, sc);
    }

    /** 把 Pet.draw 算好的动作同步给透明 3D 层；非面板页或 3D 未就绪时隐藏。 */
    private void syncPet3D() {
        if (pet3d == null) return;
        Pet p = r.panel.pet;
        boolean want = running && Cfg.get().pet3d && p.use3DActive
                && r.screen == Renderer.PANEL && !Procs.busy() && !Mirror.busy();
        if (want != pet3dShown) {
            pet3dShown = want;
            pet3d.setVisibility(want ? View.VISIBLE : View.GONE);
            if (want) pet3d.resumeGL(); else pet3d.pauseGL();
        }
        if (want) pet3d.update(p.type, p.act3D, p.tilt3D, p.grow3D);
    }

    private final class Stage extends View {
        Stage(Context c) {
            super(c);
            // 不设 LAYER_TYPE_HARDWARE：窗口本身已硬件加速，再挂硬件图层会把整屏
            // 1920×1080 多渲染一遍到离屏 FBO 再合成，实测每帧 UI 线程 57ms、只有 8fps。
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            laidW = w; laidH = h;
            r.layout(w, h);
            layoutPet3D(w, h);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (!running) return;
            syncStageSize();
            long now = System.currentTimeMillis();
            // 面板静止跳帧：数据版本没变、屏幕没切、没有补间在跑 → 这一秒不重录显示列表。
            // 但断流时必须继续画：待机切换和掉线报警都在 frame() 里判，跳帧会让画面卡
            // 在最后一帧面板、永远进不了待机钟（实测断网后面板不切）。
            boolean panelIdle = !mustDraw
                    && r.screen == Renderer.PANEL
                    && drawnScreen == Renderer.PANEL
                    && data.rxVer == drawnVer
                    && !data.stale(now, 4000)
                    && !r.alertOn
                    && !Procs.busy()
                    && !Mirror.busy()
                    && !r.panel.animBusy();
            if (panelIdle) {
                syncPet3D();
                afterFrame(false, now);
                return;
            }
            long t0 = SystemClock.uptimeMillis();
            long gap = t0 - lastDrawAt;
            lastDrawAt = t0;
            if (Ui.TRACE && gapSamples++ > 0) {
                gapSum += gap;
                if (gap > gapMax) {
                    gapMax = gap;
                    // 尖刺归因：这一帧距上一次整包解析多久、那次解析本身花了多久
                    spikeAgo = parseAt == 0 ? -1 : t0 - parseAt;
                    spikeParse = parseCost;
                }
            }
            boolean anim;
            try {
                anim = r.frame(c, now);
                if (!hwCanvas) {
                    hwCanvas = true;
                    canvasWhy = null;
                    Log.e("canvas", "硬件 View（HWUI/GPU）渲染正常");
                }
            } catch (Throwable t) {
                if (hwCanvas) {
                    hwCanvas = false;
                    canvasWhy = t.getClass().getName() + ": " + t.getMessage();
                    Log.e("canvas", "硬件渲染路径异常，画面可能停在上一帧", t);
                }
                return;
            }
            syncPet3D();
            drawnVer = data.rxVer;
            drawnScreen = r.screen;
            mustDraw = false;
            frames++;
            if (Ui.TRACE && frames % 20 == 0) {
                Log.e("MonitorX", "frame#" + frames + " " + (SystemClock.uptimeMillis() - t0)
                        + "ms screen=" + r.screen + (anim ? " anim" : " idle")
                        + " gap=" + (gapSamples > 1 ? gapSum / (gapSamples - 1) : 0) + "/" + gapMax
                        + "ms=" + (gapSamples > 1 ? Math.round(1000f / (gapSum / (float) (gapSamples - 1))) : 0) + "fps"
                        + " spike@" + spikeAgo + "ms after parse " + spikeParse + "ms");
                gapSum = gapMax = 0;
                gapSamples = 0;
                spikeAgo = 0;
                spikeParse = 0;
            }
            afterFrame(anim, now);
        }
    }

    // ══ 触摸 ═══════════════════════════════════════════
    // 三类手势，优先级从高到低：上滑任务管理器 > 页面左滑退场/镜像 > 轻点。
    private float gsx = 0, gsy = 0;          // 手势起点（舞台坐标）
    private long gsAt = 0;
    private long lastClockTap = 0;

    private final Runnable longPress = () -> {
        if (!longFired && SystemClock.uptimeMillis() - downAt >= 690) {
            longFired = true;
            openSettings();
        }
    };

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int vw = stage.getWidth(), vh = stage.getHeight();
        float sc = Math.min(vw / Ui.W, vh / Ui.H);
        float ox = (vw - Ui.W * sc) / 2f, oy = (vh - Ui.H * sc) / 2f;
        float x = (e.getX() - ox) / sc, y = (e.getY() - oy) / sc;

        // 任务管理器页开着：整条事件流都交给它（滚动/排序/结束进程）
        if (Procs.busy()) {
            Procs.touch(e.getActionMasked(), x, y);
            forceDraw();
            return true;
        }
        // 窗口镜像页同理
        if (Mirror.busy()) {
            startMirrorFetch();                      // 兜底：拉图线程万一段了，一碰就续上
            Mirror.touch(e.getActionMasked(), x, y);
            forceDraw();
            return true;
        }

        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lx = x; ly = y; gsx = x; gsy = y;
                downAt = SystemClock.uptimeMillis(); gsAt = downAt;
                longFired = false;
                if (r.screen == Renderer.PANEL && r.panel.pet.hitArea(x, y)) {
                    petTouchActive = true;
                    return true;               // 宠物区不投递长按（避免摸宠物弹出设置页）
                }
                petTouchActive = false;
                // 长按 700ms → 设置
                mh.postDelayed(longPress, 720);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (petTouchActive) return true;
                // 手指一动就不算长按（不然慢慢下划会误触设置页）
                if (Math.abs(x - gsx) > 24 || Math.abs(y - gsy) > 24) mh.removeCallbacks(longPress);
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mh.removeCallbacks(longPress);
                if (petTouchActive) {
                    petTouchActive = false;
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && !longFired
                            && SystemClock.uptimeMillis() - downAt <= 900
                            && Math.abs(x - gsx) < 24 && Math.abs(y - gsy) < 24) {
                        r.panel.pet.tapBody(data);
                        forceDraw();
                    }
                    return true;
                }
                if (longFired) return true;
                if (swipeProcs(x, y)) return true;
                if (swipeOut(x, y)) return true;
                if (swipeMirror(x, y)) return true;
                if (SystemClock.uptimeMillis() - downAt > 690) return true;
                tap(lx, ly);
                return true;

            default:
                return super.onTouchEvent(e);
        }
    }

    /** 基线退出手势：dx < -60、|dx| >= |dy|*1.5、时长 <= 1200ms，且起点不在控制键上。 */
    private boolean swipeOut(float x, float y) {
        if (r.screen != Renderer.MUSIC && r.screen != Renderer.GAME) return false;
        float dx = x - gsx, dy = y - gsy;
        if (SystemClock.uptimeMillis() - gsAt > 1200) return false;
        if (dx > -60 || Math.abs(dx) < Math.abs(dy) * 1.5f) return false;
        if (r.screen == Renderer.MUSIC) {
            if (r.music.hit(gsx, gsy) != 0) return false;      // 控制键/设置键区域不认滑动
            r.exitMusic();
        } else {
            r.exitGame();
        }
        forceDraw();
        return true;
    }

    /**
     * 上滑 → 任务管理器页（全屏进程列表，可滚动/排序/结束进程）。
     * 任何页面都能进（音乐/游戏页的竖向手势本来空着）；
     * 阈值放宽到 32px、时长 2.5s，慢慢划也一定能触发。
     */
    private boolean swipeProcs(float x, float y) {
        float dx = x - gsx, dy = y - gsy;
        if (SystemClock.uptimeMillis() - gsAt > 2500) return false;
        if (dy < -32 && Math.abs(dy) > Math.abs(dx) * 0.8f) {
            Procs.open();
            startProcFetch();
            forceDraw();
            return true;
        }
        return false;
    }

    /**
     * 监控页左滑 → 窗口镜像（把电脑某个窗口钉到副屏）。
     * 只在面板页认：音乐/游戏页的左滑是退场手势（swipeOut），别抢。
     */
    private boolean swipeMirror(float x, float y) {
        if (r.screen != Renderer.PANEL) return false;
        float dx = x - gsx, dy = y - gsy;
        if (SystemClock.uptimeMillis() - gsAt > 1200) return false;
        if (dx > -60 || Math.abs(dx) < Math.abs(dy) * 1.5f) return false;
        Mirror.open();
        startMirrorFetch();
        forceDraw();
        return true;
    }

    /** 窗口镜像：列表态轮询窗口单（~1s），镜像态走 MJPEG 实时串流（~15fps，一条长连接）。 */
    private void startMirrorFetch() {
        if (fetchMirror) return;
        fetchMirror = true;
        Bg.run("mirror", () -> {
            while (Mirror.busy()) {
                try {
                    if (Mirror.viewMode()) {
                        final long h = Mirror.viewH();
                        Net.httpJpegStream("/api/winstream?h=" + h + "&w=1440", 4000, b -> {
                            // 切了窗口/退回列表就叫停，让外层循环换路
                            if (!Mirror.busy() || !Mirror.viewMode() || Mirror.viewH() != h) return false;
                            Mirror.setFrame(b);
                            forceDraw();
                            return true;
                        });
                        // 流断了（窗口关了/网络抖）：计一次失败，连续 3 次自动退回窗口列表
                        if (Mirror.busy() && Mirror.viewMode() && Mirror.viewH() == h) {
                            Mirror.setFrame(null);
                            Thread.sleep(300);
                        }
                    } else {
                        String j = Net.httpGet("/api/windows", 3000);
                        if (j != null) {
                            Mirror.setWins(j);
                            forceDraw();
                        }
                        Thread.sleep(800);
                    }
                } catch (Exception ignored) {
                    // 一次网络异常不能把整个拉图线程搞死，歇会儿继续
                    try { Mirror.setFrame(null); Thread.sleep(500); } catch (Exception e2) { break; }
                }
            }
            fetchMirror = false;
        });
    }

    /** 任务管理器页开着才轮询 /api/procs，一秒一刷；关了线程自己退。 */
    private volatile boolean fetchProcs = false;
    private volatile boolean fetchMirror = false;

    private void startProcFetch() {
        if (fetchProcs) return;
        fetchProcs = true;
        Bg.run("procs", () -> {
            while (Procs.want) {
                try {
                    String j = Net.httpGet("/api/procs", 3000);
                    if (j != null) {
                        Procs.setProcs(j);
                        forceDraw();
                    }
                } catch (Exception ignored) { }
                try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
            }
            fetchProcs = false;
        });
    }

    private void tap(float x, float y) {
        // 报警红条压在所有页面上（:2913 body.alerton），先吃点击＝静默这条规则
        if (r.alertHit(x, y)) { r.silenceAlert(); forceDraw(); return; }

        switch (r.screen) {
            case Renderer.MUSIC: {
                int a = r.music.hit(x, y);
                if (a == Music.A_DISC) {
                    // 只在「停留」模式下点唱片回面板，自动模式交给左滑
                    if (Cfg.get().stay) { r.exitMusic(); forceDraw(); }
                    return;
                }
                if (a != 0) { musicAction(a); return; }
                break;
            }
            case Renderer.GAME: {
                // 游戏页唯一可点的是「游戏模式」徽标（等效左滑回面板）
                if (r.game.hit(x, y) == Game.A_COLLAPSE) { r.exitGame(); forceDraw(); }
                return;
            }
            case Renderer.PANEL: {
                int b = r.panel.hit(x, y);
                if (b == Panel.A_GEAR) { openSettings(); return; }
                if (b == Panel.A_CLOCK) { tapClock(); return; }
                if (b == Panel.A_MUSIC_CARD) { r.openMusic(); forceDraw(); return; }
                if (b == Panel.A_GAME_CARD) { r.openGame(); forceDraw(); return; }
                if (b == Panel.A_IDLE_PLAY) { r.panel.requestIdlePlay(data); forceDraw(); return; }
                if (b == Panel.A_IDLE_PROCS) { Procs.open(); startProcFetch(); forceDraw(); return; }
                if (b == Panel.A_IDLE_MIRROR) { Mirror.open(); startMirrorFetch(); forceDraw(); return; }
                break;
            }
            case Renderer.STANDBY:
                // 待机是纯时钟；点一下先回面板看一眼真实状态，数据仍断会自动再切回来
                r.wake();
                forceDraw();
                return;
            default:
                break;
        }
    }

    /** 面板时钟：单击切明暗，380ms 内连击回到「自动」（窗口照抄基线 dashboard.html:1565）。 */
    private void tapClock() {
        long now = SystemClock.uptimeMillis();
        Cfg c = Cfg.get();
        if (now - lastClockTap < 380) {
            lastClockTap = 0;
            c.themeForce = 0;
            c.save();
            applyTheme();
            Toast.makeText(this, "主题：自动", Toast.LENGTH_SHORT).show();
            return;
        }
        lastClockTap = now;
        cycleTheme();
    }

    private void cycleTheme() {
        Cfg c = Cfg.get();
        c.themeForce = c.themeForce == 1 ? 2 : 1;   // 自动/深色 → 深色，深色 → 浅色
        c.save();
        applyTheme();
        String[] n = {"自动", "深色", "浅色"};
        Toast.makeText(this, "主题：" + n[c.themeForce], Toast.LENGTH_SHORT).show();
    }

    /**
     * 改完 themeForce 必须当场翻调色板：Renderer 的时段检查是 30 秒一次（那是给
     * 自动模式跨点用的），只 forceDraw 的话画面重画了、色板还是旧的，看上去就是
     * 「Toast 说切到浅色了，屏幕过好久才变」。
     */
    private void applyTheme() {
        boolean want = Ui.autoDark();
        // setTheme 真正翻了才 themeVer++，Panel 的铬层重烘条件就是它，这里不用另外打招呼
        if (want != Ui.dark || Ui.background() == null) Ui.setTheme(want);
        r.requestFullClear();
        forceDraw();
    }

    /**
     * 控制键一律走服务端的动作名（Net/HttpRouter.cs:202 白名单）：
     * 播放键基线发的是 toggle，不是本地猜出来的 play/pause——本地状态慢一个推送周期，
     * 连点两下就会和 PC 反着来。麦克风直通同理，且增益取设置页的值。
     */
    private void musicAction(final int a) {
        forceDraw();                                     // 按压弹跳先走起来，不等回包
        Bg.run("cmd", () -> {
            try {
                switch (a) {
                    case Music.A_PREV: Net.httpPost("/api/music/control", "{\"action\":\"prev\"}", 4000); break;
                    case Music.A_NEXT: Net.httpPost("/api/music/control", "{\"action\":\"next\"}", 4000); break;
                    case Music.A_PLAY:
                        Net.httpPost("/api/music/control", "{\"action\":\"toggle\"}", 4000);
                        break;
                    case Music.A_MIC:
                        Net.httpPost("/api/mic",
                                "{\"action\":\"toggle\",\"gain\":" + Cfg.get().micGain + "}", 4000);
                        break;
                }
            } catch (Exception ignored) { }
        });
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    // ══ Net.Sink ═══════════════════════════════════════
    @Override
    public void onPacket(String json) {
        long t0 = SystemClock.uptimeMillis();
        data.parse(json);
        int wsp = data.wsPort;
        if (wsp > 0 && wsp != Cfg.get().wsPort) {
            // 服务端 ws_port 与本机配置不符：纠偏后 Net 的重连循环下一轮就用新端口
            Cfg.get().wsPort = wsp;
            Cfg.get().save();
        }
        if (Ui.TRACE) {
            parseCost = SystemClock.uptimeMillis() - t0;
            parseAt = t0;
            if (parseCost > 20) Log.e("MonitorX", "parse " + parseCost + "ms len=" + json.length());
        }
        forceDraw();
    }

    @Override
    public void onSpecPacket(String json) {
        data.parseSpec(json);
        if (r.screen == Renderer.MUSIC) forceDraw();
    }

    @Override
    public void onLink(boolean up, String why) {
        linkUp = up;
        if (up) linkDownSince = 0;
        else if (linkDownSince == 0) linkDownSince = SystemClock.uptimeMillis();
        r.panel.setLink(up);
        if (up) {
            Svc.note(this, "副屏监控运行中");
            forceDraw();
            return;
        }
        String w = why == null ? "" : why;
        // 令牌被服务端拒了（电脑重装、重新配对、换机）——继续挂着只是一屏"未连接"，送回配对页才有出路
        if (w.contains("401") || w.contains("403")) {
            runOnUiThread(() -> {
                if (rePairing) return;
                rePairing = true;
                Cfg c = Cfg.get();
                c.token = "";
                c.pairedAt = 0;
                c.save();
                Net.get().setSink(null);
                Net.get().stop();
                Svc.note(this, "配对令牌已失效，请重新配对");
                startActivity(new Intent(this, PairActivity.class));
                finish();
            });
            return;
        }
        Svc.note(this, "连不上电脑：" + (w.length() == 0 ? "网络不通" : w));
        forceDraw();
    }

    private volatile boolean rePairing = false;
}
