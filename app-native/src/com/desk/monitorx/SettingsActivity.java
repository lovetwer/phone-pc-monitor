package com.desk.monitorx;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Iterator;
import java.util.List;

/**
 * 设置 / 自诊断 / 保活引导（规格 §7-E #27），逐项对齐基线 #setpanel。
 *
 * <p><b>整页 Canvas 自绘</b>：原来的 LinearLayout + Button + Switch 是系统默认控件
 * （灰按钮只印一个「›」、系统蓝 Switch），和面板不像同一个产品。这里照 dashboard.html
 * 的 .setcard（left16/right16/top14/bottom14、radius14，:705-712）+ 三栏 .setcol +
 * .setrow/.setsec/.setseg/.setswitch/input[range]/.settok/.pwnote/.sgl 逐条复刻。
 * 语义色直接复用 {@link Ui}：ink、cardBorder（= CSS 的 #e7e8e4 / #242b27 发丝线）、
 * acc（= .setseg button.on 的 #12804a / #45b47f，深浅两套正好都对得上）。
 * 坐标同样是 960×540 逻辑单位，与 Panel / Standby 共用换算，字号取 CSS 实测值。
 *
 * <p><b>设置项 ↔ 基线出处</b>（键名 / 默认值 / 量程都取自基线，不自己发明）：
 * <pre>
 * 主题      ppm-set.theme  auto|dark|light 默认 auto   dashboard.html:1909, 1402-1406
 * 老机模式   ppm-old        bool 默认 auto-detect      :1407-1409, 2584 → Cfg.oldMode
 * 报警提示   SET.alarm      true                      :1410-1412, 2591 → Cfg.alarm
 *   └ 阈值是基线常量（CPU≥85 GPU≥88 磁盘剩&lt;10G 帧率&lt;12 掉线&gt;8s，连续 2 次）:3312,3358-3378
 * 电源四键   lock|sleep|restart|shutdown               :1414-1417, powerAct():3403
 *   └ 4s「确认?」二次确认（基线只挡 restart/shutdown，:2601-2615；
 *     这里按工单把 sleep 与「重新配对」一起挡上）
 * 电源口令   ppm-ptok 仅存本机                          :1419-1421, pTokSet():3392 → Cfg.powerToken
 * 逐字歌词   SET.kar true                              :1429-1430, 2549 → Cfg.kar（生效点 Music）
 * 逐字提前   SET.lead 120，range 0..300 step 10 (ms)    :1432-1433, 2555 → Cfg.lead
 * 歌词来源   /api/lyrics 的 lsrc                        :1435, 2515
 * 停留方式   SET.stay auto|stay                        :1437-1441, 2571 → Cfg.stay
 * 音量三键   vol_down|mute|vol_up                      :1442-1446, 2597 → POST /api/music/control
 * 人声增益   10..90 step5 → gain=v/100 默认 .25          :1447-1450, 2563 → POST /api/mic
 * 待机保留   standby_hold 15.0，range 3..60 (s)         monitor_server.py:68,85,2241 → POST /api/settings
 * 最近战绩   GET /api/game/sessions 前 5 局 + 今日合计    :3424-3448
 * 数据源自检 GET /api/selftest 十行 + 本机画布            :3452-3489
 * </pre>
 */
public class SettingsActivity extends Activity {

    // ══ 版式常量（960×540 逻辑单位，数值来自上面的 CSS 行号）════════
    private static final float CARD_L = 16, CARD_T = 14, CARD_R = 944, CARD_B = 526, CARD_RAD = 14;
    private static final float HEAD_BOT = CARD_T + 40;              // 12 + 18 + 9 + 1px 分隔
    private static final float BODY_L = 34, BODY_R = 926;           // .setcols padding 0 18
    private static final float BODY_T = HEAD_BOT + 4, BODY_B = CARD_B - 12;
    private static final float COLW = (BODY_R - BODY_L) / 3f;
    private static final float SEC_FS = 10.5f, SEC_LS = 1.2f;       // .setsec
    private static final float SEC_TOP = 13, SEC_BOT = 1, SEC_FIRST_TOP = 3;
    private static final float ROW_FS = 13, ROW_MIN = 30, ROW_MAX = 72;
    private static final float CLOSE_L = CARD_R - 12 - 34, CLOSE_T = CARD_T + 9, CLOSE_S = 34;
    private static final float SEG_RAD = 10, SEG_H = 30, SEG_PH = 13, SEG_FS = 12.5f, SEG_MINW = 30;
    private static final float SW_W = 46, SW_H = 26, SW_KNOB = 22;   // .setswitch
    private static final float SL_W = 126, SL_TR = 6, SL_TH = 18, SL_VAL_W = 46, SL_GAP = 4;    private static final float TOK_W = 140, TOK_H = 26, TOK_RAD = 8; // .settok 122 + 8*2 + 1*2
    private static final float LIST_PITCH = 18, LIST_FS = 11, LIST_DOT = 6;
    private static final float NOTE_FS = 11, NOTE_LH = 16;
    private static final long ARM_MS = 4000;                        // 基线 4s 确认窗
    private static final int DEBOUNCE_MS = 180;                     // 基线滑杆 180ms 才发一次

    /** 报警阈值是基线常量（dashboard.html:3312 DISK_FREE_MIN、:3358-3378 五条规则、
     *  :3329 连续 2 次、:3316 静默 10min 起逐次翻倍），不是可调项，所以开关下面只说明一行。 */
    private static final String ALARM_RULES =
            "阈值 CPU≥85° GPU≥88° 磁盘剩<10G 风扇读0且CPU≥75° 帧率<12 掉线>8s"
                    + "（连续 2 次才报；点红条静默 10 分钟，越关越久）";

    private static final String KEEPALIVE =
            "· 允许「自启动 / 后台运行」——否则重启后不会自己起来\n"
                    + "· 电池设置里选「不限制 / 允许后台活动」\n"
                    + "· 允许常驻通知（前台服务靠它保活）\n"
                    + "· Flyme：设置 → 权限管理 → 后台管理 → 允许后台运行";

    // 主题相关、Ui 里没有对应字段的几个色值（照 CSS 原样）
    private static final int CARD_BG_L = 0xFFFAFAF9, CARD_BG_D = 0xFF0F1311;
    private static final int SEC_C_L = 0xFF6D746D, SEC_C_D = 0xFF9BA49D;
    private static final int VAL_C_L = 0xFF3C4541, VAL_C_D = 0xFFB8C1BA;
    private static final int TRK_L = 0xFFDFE1DC, TRK_D = 0xFF2B332E;
    private static final int SEG_BG_L = 0xFFFFFFFF, SEG_BG_D = 0xFF161C19;
    private static final int NOTE_C_L = 0xFFB06A5A, NOTE_C_D = 0xFFE08A7A;
    private static final int LIST_C_L = 0xFF6B726B, LIST_C_D = 0xFF97A09A;
    private static final int LIST_LN_L = 0xFFF0F1EE, LIST_LN_D = 0xFF1C221F;
    private static final int DOT_OK = 0xFF4AA877, DOT_WARN = 0xFFEFA856;
    private static final int DOT_OFF_L = 0xFFE8796C, DOT_OFF_D = 0xFFE2564A;
    private static final int DIM = 0x73080C0A;                       // #setpanel background
    private static final int KNOB_SH = 0x40000000;                   // knob 0 1px 2px rgba(0,0,0,.25)
    private static final int PAGE_BG_L = 0xFFF5F5F3, PAGE_BG_D = 0xFF0B0F0D;

    // ══ 行类型与行 id ═════════════════════════════════════════
    private static final int SEC = 0, SEG = 1, SW = 2, SL = 3, FIELD = 4, INFO = 5,
            LIST = 6, TEXT = 7;
    private static final int ID_THEME = 1, ID_OLD = 2, ID_ALARM = 3, ID_POWER = 4,
            ID_PTK = 5, ID_HOLD = 6, ID_DEV = 7, ID_SERVER = 8, ID_PAIRST = 9, ID_REPAIR = 10,
            ID_RULES = 11, ID_NOTE = 12, ID_MA = 13, ID_KAR = 14, ID_LEAD = 15, ID_LSRC = 16,
            ID_STAY = 17, ID_VOL = 18, ID_MIC = 19, ID_GAIN = 20, ID_MICST = 21,
            ID_SESS = 22, ID_SELF = 23, ID_KEEP = 24, ID_TOOLS = 25,
            ID_WCITY = 26, ID_PET3D = 27, ID_PET = 28;
    // 电源动作（HttpRouter.cs:272 的四个 action 名）
    private static final int PW_LOCK = 1, PW_SLEEP = 2, PW_RESTART = 3, PW_SHUTDOWN = 4;
    // 音量（HttpRouter.cs:202 白名单里的三个）
    private static final int V_DOWN = 11, V_MUTE = 12, V_UP = 13;
    private static final int TL_RECHECK = 21, TL_SYSSET = 22, TL_REPAIR = 23;


    private final List<SettingsItem> items = new ArrayList<SettingsItem>();
    private Stage stage;
    private FrameLayout root;
    private EditText editor;
    private SettingsItem editing;

    private String[][] sessRows, selfRows;
    private String note = null;
    private float scroll, contentH;

    private int armedId, armedOpt;
    private long armedAt;
    private boolean armedNote;              // 当前 note 是不是确认提示（超时要自己收回去）

    private SettingsItem pressSeg, dragSl, tapped;
    private int pressIdx = -1;
    private float downY, lastY;
    private boolean panning, closePress, outPress;

    private final Handler mh = new Handler(Looper.getMainLooper());
    private boolean alive;
    private float sc = 1f, ox, oy;
    private float savedPxScale = 2f;

    private volatile boolean micOn, micKnown, micSupported = true;
    private volatile int micLeft;
    private volatile String micErr;
    private volatile String lyricSrc = "";

    // ══ 生命周期 ═════════════════════════════════════════════
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Cfg.get().load(this);
        Ui.init();
        Ui.setTheme(Ui.autoDark());
        savedPxScale = Ui.pxScale;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = new FrameLayout(this);
        stage = new Stage(this);
        root.addView(stage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        immersive();

        build();
        sessRows = new String[][]{{"进过一局游戏后自动出现", "", null}};
        selfRows = new String[][]{{"打开设置时自动检查", "", null}};
        bind();
        layout();
        refreshAll();
    }

    @Override
    protected void onResume() {
        super.onResume();
        alive = true;
        Cfg.get().load(this);
        Ui.setTheme(Ui.autoDark());
        bind();
        layout();
        invalidate();
        mh.postDelayed(ticker, 200);
        refreshAll();
    }

    @Override
    protected void onPause() {
        alive = false;
        mh.removeCallbacks(ticker);
        mh.removeCallbacks(gainTask);
        mh.removeCallbacks(holdTask);
        hideEditor();
        Cfg.get().save();                 // 口令、设备名、滑杆值全部落盘
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        Ui.pxScale = savedPxScale;        // 不把主面板的烘焙分辨率带走
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) immersive();
    }

    @Override
    public void onBackPressed() {
        if (editor != null && editor.getVisibility() == View.VISIBLE) {
            hideEditor();
            invalidate();
            return;
        }
        super.onBackPressed();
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

    /** 静止就不重画；有补间/确认倒计时/拖动时才吃满 16ms。 */
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!alive) return;
            invalidate();
            mh.postDelayed(this, busy() ? 16 : 250);
        }
    };

    private boolean busy() {
        if (armedId != 0 && System.currentTimeMillis() - armedAt > ARM_MS) {
            armedId = 0;
            armedOpt = 0;
            if (armedNote) {
                armedNote = false;
                note = null;
                bind();
                layout();
            }
        }
        if (armedId != 0 || dragSl != null) return true;
        for (int i = 0; i < items.size(); i++) {
            An a = items.get(i).tw;
            if (a != null && a.busy()) return true;
        }
        return false;
    }

    private void invalidate() {
        if (stage != null) stage.invalidate();
    }

    // ══ 建行 ═════════════════════════════════════════════════
    private SettingsItem add(int kind, int col, int id, String label) {
        SettingsItem it = new SettingsItem();
        it.kind = kind;
        it.col = col;
        it.id = id;
        it.label = label == null ? "" : label;
        items.add(it);
        return it;
    }

    private SettingsItem seg(int col, int id, String label, String[] opts, int[] ids, boolean act) {
        SettingsItem it = add(SEG, col, id, label);
        it.opts = opts;
        it.optIds = ids;
        it.action = act;
        return it;
    }

    private SettingsItem slider(int col, int id, String label, float lo, float hi, float step) {
        SettingsItem it = add(SL, col, id, label);
        it.lo = lo;
        it.hi = hi;
        it.step = step;
        it.v = lo;
        return it;
    }

    private void build() {
        // ── 第一栏：外观 + 控制 PC + 设备 ──
        add(SEC, 0, 0, "外观");
        seg(0, ID_THEME, "主题", new String[]{"自动", "深色", "浅色"}, new int[]{0, 1, 2}, false);
        add(SW, 0, ID_OLD, "老机模式");
        add(SW, 0, ID_PET3D, "3D 宠物");
        seg(0, ID_PET, "宠物伙伴", new String[]{"小团子", "奶团猫", "小机友"}, new int[]{0, 1, 2}, false);
        add(SW, 0, ID_ALARM, "报警提示");
        add(TEXT, 0, ID_RULES, ALARM_RULES);

        add(SEC, 0, 0, "控制 PC");
        seg(0, ID_POWER, "电源", new String[]{"锁屏", "睡眠", "重启", "关机"},
                new int[]{PW_LOCK, PW_SLEEP, PW_RESTART, PW_SHUTDOWN}, true);
        SettingsItem tk = add(FIELD, 0, ID_PTK, "电源口令");
        tk.pwd = true;
        slider(0, ID_HOLD, "待机保留", 3, 60, 1);
        add(TEXT, 0, ID_NOTE, "");

        add(SEC, 0, 0, "设备");
        add(FIELD, 0, ID_DEV, "设备名");
        add(FIELD, 0, ID_WCITY, "天气城市");
        add(INFO, 0, ID_SERVER, "服务器");
        add(INFO, 0, ID_PAIRST, "配对状态");
        seg(0, ID_REPAIR, "", new String[]{"重新配对（清除 token）"}, new int[]{TL_REPAIR}, true);

        // ── 第二栏：音乐 + 音乐停止后 + 麦克风直通 ──
        add(SEC, 1, 0, "音乐");
        add(SW, 1, ID_MA, "自动进入音乐界面");
        add(SW, 1, ID_KAR, "逐字歌词");
        slider(1, ID_LEAD, "逐字提前", 0, 300, 10);
        add(INFO, 1, ID_LSRC, "歌词来源");

        add(SEC, 1, 0, "音乐停止后");
        seg(1, ID_STAY, "停留方式", new String[]{"自动返回", "停留音乐"}, new int[]{0, 1}, false);
        seg(1, ID_VOL, "音量", new String[]{"－", "静音", "＋"},
                new int[]{V_DOWN, V_MUTE, V_UP}, true);

        add(SEC, 1, 0, "麦克风直通");
        add(SW, 1, ID_MIC, "直通开关");
        slider(1, ID_GAIN, "人声增益", 10, 90, 5);
        add(INFO, 1, ID_MICST, "状态");

        // ── 第三栏：战绩 + 自检 + 保活 ──
        add(SEC, 2, 0, "最近战绩");
        add(LIST, 2, ID_SESS, "");
        add(SEC, 2, 0, "数据源自检");
        add(LIST, 2, ID_SELF, "");
        add(SEC, 2, 0, "保活引导");
        add(TEXT, 2, ID_KEEP, KEEPALIVE);
        seg(2, ID_TOOLS, "", new String[]{"重新检查", "打开系统设置"},
                new int[]{TL_RECHECK, TL_SYSSET}, true);
    }

    /** 把 Cfg / 服务端回读值灌进行里；改设置、收回包之后都要调。 */
    private void bind() {
        Cfg g = Cfg.get();
        segSel(ID_THEME, g.themeForce);
        segSel(ID_STAY, g.stay ? 1 : 0);
        segSel(ID_POWER, -1);
        segSel(ID_VOL, -1);
        segSel(ID_REPAIR, -1);
        segSel(ID_TOOLS, -1);
        swTarget(ID_OLD, g.oldMode);
        swTarget(ID_PET3D, g.pet3d);
        segSel(ID_PET, getSharedPreferences("monitorx_pet", MODE_PRIVATE).getInt("type", 0));
        swTarget(ID_ALARM, g.alarm);
        swTarget(ID_MA, g.musicAuto);
        swTarget(ID_KAR, g.kar);
        swTarget(ID_MIC, micOn);
        slVal(ID_HOLD, (float) g.standbyHold);
        slVal(ID_LEAD, g.lead);
        slVal(ID_GAIN, (float) (g.micGain * 100));
        str(ID_SERVER, g.host + ":" + g.httpPort + "  ws " + g.wsPort);
        str(ID_PAIRST, g.paired() ? "已配对 " + SettingsText.shortTok(g.token) : "未配对");
        str(ID_DEV, SettingsText.empty(g.deviceName) ? "未命名" : g.deviceName);
        str(ID_WCITY, SettingsText.empty(g.weatherCity) ? "自动（IP 定位）" : g.weatherCity);
        str(ID_PTK, SettingsText.empty(g.powerToken) ? "" : SettingsText.dots(g.powerToken.trim().length()));
        str(ID_LSRC, SettingsText.empty(lyricSrc) ? "—" : lyricSrc);
        str(ID_MICST, micKnown ? micText() : "读取中…");
        str(ID_NOTE, note == null ? "" : note);
    }







    private SettingsItem find(int id) {
        for (int i = 0; i < items.size(); i++) if (items.get(i).id == id) return items.get(i);
        return null;
    }

    private void segSel(int id, int which) {
        SettingsItem it = find(id);
        if (it == null || it.sel == which) return;
        if (it.tw == null) {
            it.tw = new An(Math.max(0, which));
        } else if (which >= 0) {
            it.tw.set(which, 140, System.currentTimeMillis());
        }
        it.sel = which;
    }

    private void swTarget(int id, boolean on) {
        SettingsItem it = find(id);
        if (it == null) return;
        if (it.tw == null) it.tw = new An(on ? 1 : 0);
        else it.tw.set(on ? 1 : 0, 180, System.currentTimeMillis());
    }

    private void slVal(int id, float v) {
        SettingsItem it = find(id);
        if (it != null) it.v = v;
    }

    private void str(int id, String s) {
        SettingsItem it = find(id);
        if (it != null) it.value = s;
    }

    // ══ 布局：三栏各把自己的行高摊平（.setrow 是 flex:1 1 auto）════
    private void layout() {
        contentH = BODY_T;
        for (int col = 0; col < 3; col++) {
            float cl = colL(col), cr = colR(col);
            int nFlex = 0;
            float secs = 0, fixed = 0;
            boolean first = true;
            for (int i = 0; i < items.size(); i++) {
                SettingsItem it = items.get(i);
                if (it.col != col) continue;
                it.l = cl;
                it.r = cr;                     // 先给宽度，wrap() 才量得准
                if (it.kind == SEC) {
                    secs += (first ? SEC_FIRST_TOP : SEC_TOP) + SEC_FS + SEC_BOT;
                    first = false;
                } else if (it.kind == LIST) {
                    fixed += nRows(it) * LIST_PITCH + 5;
                } else if (it.kind == TEXT) {
                    fixed += textLines(it) * NOTE_LH + 9;
                } else {
                    nFlex++;
                }
            }
            float avail = BODY_B - BODY_T - secs - fixed;
            float rh = nFlex == 0 ? 0 : Math.max(ROW_MIN, Math.min(ROW_MAX, avail / nFlex));
            float y = BODY_T;
            boolean border = false;             // .setsec + .setrow{border-top:0}
            for (int i = 0; i < items.size(); i++) {
                SettingsItem it = items.get(i);
                if (it.col != col) continue;
                if (it.kind == SEC) {
                    it.t = y + (border ? SEC_TOP : SEC_FIRST_TOP);
                    it.b = it.t + SEC_FS;
                    y = it.b + SEC_BOT;
                    border = false;
                } else if (it.kind == LIST) {
                    it.t = y + 2;
                    it.b = it.t + nRows(it) * LIST_PITCH + 3;
                    y = it.b + 3;
                    border = true;
                } else if (it.kind == TEXT) {
                    int ln = textLines(it);
                    it.t = y + 3;
                    it.b = it.t + ln * NOTE_LH;
                    y = it.b + (ln == 0 ? 0 : 6);
                    border = true;
                } else {
                    it.t = y;
                    it.b = y + rh;
                    y = it.b;
                    measure(it);
                    border = true;
                }
            }
            if (y > contentH) contentH = y;
        }
        float max = over();
        if (scroll > max) scroll = max;
        if (scroll < 0) scroll = 0;
    }

    private float over() {
        return Math.max(0, contentH - (BODY_B - BODY_T));
    }

    /** 控件盒子靠右摆；段控按钮宽度按 measureText + padding 13 量（等价 CSS 的 auto 宽度）。 */
    private void measure(SettingsItem it) {
        float cy = (it.t + it.b) / 2;
        if (it.kind == SEG) {
            float w = 2;
            for (int i = 0; i < it.opts.length; i++)
                w += Math.max(SEG_MINW, Ui.width(it.opts[i], SEG_FS, Ui.SANS, 0) + SEG_PH * 2);
            it.boxW = w;
            it.boxL = it.r - w;
            it.boxT = cy - SEG_H / 2;
            it.boxH = SEG_H;
            if (it.edges == null || it.edges.length != it.opts.length * 2)
                it.edges = new float[it.opts.length * 2];
            float x = it.boxL + 1;
            for (int i = 0; i < it.opts.length; i++) {
                float bw = Math.max(SEG_MINW, Ui.width(it.opts[i], SEG_FS, Ui.SANS, 0) + SEG_PH * 2);
                it.edges[i * 2] = x;
                it.edges[i * 2 + 1] = x + bw;
                x += bw;
            }
        } else if (it.kind == SW) {
            it.boxL = it.r - SW_W;
            it.boxT = cy - SW_H / 2;
            it.boxW = SW_W;
            it.boxH = SW_H;
        } else if (it.kind == SL) {
            it.boxW = SL_W + SL_GAP + SL_VAL_W;
            it.boxL = it.r - it.boxW;
            it.boxT = cy - SL_TR / 2;
            it.boxH = SL_TR;
        } else if (it.kind == FIELD) {
            it.boxL = it.r - TOK_W;
            it.boxT = cy - TOK_H / 2;
            it.boxW = TOK_W;
            it.boxH = TOK_H;
        }
    }

    private int nRows(SettingsItem it) {
        String[][] rows = it.id == ID_SESS ? sessRows : selfRows;
        return rows == null ? 1 : Math.max(1, rows.length);
    }

    /**
     * 一个 TEXT 行的正文：#pwnote 是运行时状态（存在 note 里，可点掉），其余都是建行时给定的常量。
     */


    private int textLines(SettingsItem it) {
        String s = SettingsText.textOf(it, ID_NOTE);
        if (SettingsText.empty(s)) return 0;
        return wrap(s, it.r - it.l).size();
    }

    private static float colL(int i) { return BODY_L + i * COLW + (i == 0 ? 0 : 15); }

    private static float colR(int i) { return BODY_L + (i + 1) * COLW - (i == 2 ? 0 : 15); }

    // ══ 绘制 ═════════════════════════════════════════════════
    private final class Stage extends View {
        Stage(Context c) { super(c); }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            sc = Math.max(0.01f, Math.min(w / Ui.W, h / Ui.H));
            ox = Math.round((w - Ui.W * sc) / 2f);
            oy = Math.round((h - Ui.H * sc) / 2f);
            Ui.pxScale = Math.max(1f, sc);  // 文字位图按这个物理倍率烘（同 Renderer.java:73）
            if (editor != null && editor.getVisibility() == View.VISIBLE) placeEditor(editing);
        }

        @Override
        protected void onDraw(Canvas c) {
            drawPage(c);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            return touch(e);
        }
    }

    private void drawPage(Canvas cv) {
        boolean dk = Ui.dark;
        int ink = Ui.ink;
        int hair = Ui.cardBorder;
        int secC = dk ? SEC_C_D : SEC_C_L;
        int trk = dk ? TRK_D : TRK_L;
        int onC = Ui.acc;

        cv.drawColor(dk ? PAGE_BG_D : PAGE_BG_L);
        int save = cv.save();
        cv.translate(ox, oy);
        cv.scale(sc, sc);
        cv.clipRect(0, 0, Ui.W, Ui.H);
        Ui.drawBackground(cv);
        Ui.rect(cv, 0, 0, Ui.W, Ui.H, DIM);

        // .setcard：radius14 + 双层 box-shadow + inset 顶高光（:705-713）
        if (!Cfg.get().oldMode) {
            Ui.shadow(cv, CARD_L, CARD_T, CARD_R, CARD_B, CARD_RAD,
                    dk ? 0x8C000000 : 0x091C2420, dk ? 2 : 1, 1, 0);
            Ui.shadow(cv, CARD_L, CARD_T, CARD_R, CARD_B, CARD_RAD,
                    dk ? 0xFF000000 : 0x8C1C2420, dk ? 48 : 44, dk ? 28 : 24, dk ? -32 : -30);
        }
        Ui.rr(cv, CARD_L, CARD_T, CARD_R, CARD_B, CARD_RAD, dk ? CARD_BG_D : CARD_BG_L);
        Ui.rrs(cv, CARD_L + .5f, CARD_T + .5f, CARD_R - .5f, CARD_B - .5f, CARD_RAD, hair, 1);
        Ui.P.setShader(null);
        Ui.P.setColor(dk ? 0x0DFFFFFF : 0xFFFFFFFF);
        Ui.R.set(CARD_L + 18, CARD_T + 1, CARD_R - 18, CARD_T + 2);
        cv.drawRect(Ui.R, Ui.P);

        // ── .sethead ──
        Ui.txtLS(cv, "设置", BODY_L, CARD_T + 21, 15, ink, Ui.SANS_B, .4f);
        Ui.txtR(cv, "点面板外或 × 关闭", CLOSE_L - 10, CARD_T + 21, SEC_FS, secC, Ui.SANS);
        if (closePress) Ui.rr(cv, CLOSE_L, CLOSE_T, CLOSE_L + CLOSE_S, CLOSE_T + CLOSE_S, 10, trk);
        Ui.txtC(cv, "×", CLOSE_L + CLOSE_S / 2, CLOSE_T + CLOSE_S / 2, 24,
                closePress ? ink : Ui.mut, Ui.SANS);
        Ui.hline(cv, CARD_L + 1, CARD_R - 1, HEAD_BOT - .5f, hair, 1);
        for (int i = 1; i <= 2; i++)                 // .setcol + .setcol{border-left}
            Ui.vline(cv, BODY_L + COLW * i - .5f, HEAD_BOT + 4, CARD_B - 12, hair, 1);

        int sv = cv.save();
        cv.clipRect(BODY_L - 16, HEAD_BOT + 1, BODY_R + 16, CARD_B - 1);
        cv.translate(0, -scroll);
        long now = System.currentTimeMillis();
        for (int i = 0; i < items.size(); i++) drawItem(cv, items.get(i), now, dk, ink, hair, secC, trk, onC);
        cv.restoreToCount(sv);

        float mx = over();
        if (mx > 0) {                                  // 细滚动条（基线隐藏了系统那条）
            float vp = BODY_B - BODY_T;
            float th = Math.max(40, vp * vp / (vp + mx));
            float ty = BODY_T + (vp - th) * (scroll / mx);
            Ui.rr(cv, CARD_R - 9, ty, CARD_R - 5, ty + th, 2, dk ? 0x33FFFFFF : 0x22101312);
        }
        cv.restoreToCount(save);
    }

    private void drawItem(Canvas c, SettingsItem it, long now, boolean dk, int ink, int hair,
                          int secC, int trk, int onC) {
        float cy = (it.t + it.b) / 2;
        if (it.kind == SEC) {
            if (!it.label.isEmpty())
                Ui.txtLS(c, it.label, it.l, it.t + SEC_FS / 2, SEC_FS, secC, Ui.SANS, SEC_LS);
            return;
        }
        if (!noBorder(it)) Ui.hline(c, it.l, it.r, it.t + .5f, hair, 1);

        switch (it.kind) {
            case SEG: {
                if (!it.label.isEmpty()) Ui.txtL(c, it.label, it.l, cy, ROW_FS, ink, Ui.SANS);
                Ui.rr(c, it.boxL, it.boxT, it.boxL + it.boxW, it.boxT + it.boxH, SEG_RAD,
                        dk ? SEG_BG_D : SEG_BG_L);
                if (!it.action && it.sel >= 0 && it.edges != null)
                    segPill(c, it, now, onC);
                int n = it.opts.length;
                for (int i = 0; i < n; i++) {
                    float bl = it.edges[i * 2], br = it.edges[i * 2 + 1];
                    boolean on = !it.action && i == it.sel;
                    boolean down = it.action && pressSeg == it && pressIdx == i;
                    boolean armed = it.action && armedId == it.id && armedOpt == it.optIds[i];
                    if (armed) Ui.rr(c, bl + .5f, it.boxT + 1.5f, br - .5f,
                            it.boxT + it.boxH - 1.5f, SEG_RAD - 1.5f, Ui.crit);
                    else if (down && !on) Ui.rr(c, bl + .5f, it.boxT + 1.5f, br - .5f,
                            it.boxT + it.boxH - 1.5f, SEG_RAD - 1.5f, trk);
                    int col = (on || down || armed) ? 0xFFFFFFFF : (dk ? VAL_C_D : VAL_C_L);
                    Ui.txtC(c, armed ? "确认?" : it.opts[i], (bl + br) / 2, cy,
                            armed ? SEG_FS - 1.5f : SEG_FS, col, Ui.SANS);
                }
                Ui.rrs(c, it.boxL + .5f, it.boxT + .5f, it.boxL + it.boxW - .5f,
                        it.boxT + it.boxH - .5f, SEG_RAD, hair, 1);
                break;
            }
            case SW: {
                Ui.txtL(c, it.label, it.l, cy, ROW_FS, ink, Ui.SANS);
                float p = it.tw == null ? 0 : it.tw.value(now);
                Ui.rr(c, it.boxL, it.boxT, it.boxL + SW_W, it.boxT + SW_H, SW_H / 2,
                        Ui.mix(trk, onC, p));
                float cx = it.boxL + 2 + SW_KNOB / 2 + (SW_W - SW_KNOB - 4) * p;
                float cyy = it.boxT + SW_H / 2;
                c.drawCircle(cx, cyy + 1, SW_KNOB / 2, solid(KNOB_SH));
                c.drawCircle(cx, cyy, SW_KNOB / 2, solid(0xFFFFFFFF));
                break;
            }
            case SL: {
                Ui.txtL(c, it.label, it.l, cy, ROW_FS, ink, Ui.SANS);
                float tx = it.boxL;
                Ui.rr(c, tx, it.boxT, tx + SL_W, it.boxT + SL_TR, SL_TR / 2, trk);
                float f = it.hi > it.lo ? (it.v - it.lo) / (it.hi - it.lo) : 0;
                if (f < 0) f = 0;
                if (f > 1) f = 1;
                // 钮心在轨道内缩半个钮（Chrome 就是这么摆 126px 轨 + 18px 钮的）
                float kx = tx + SL_TH / 2 + f * (SL_W - SL_TH);
                float kcy = it.boxT + SL_TR / 2;
                Ui.rr(c, tx, it.boxT, kx, it.boxT + SL_TR, SL_TR / 2, onC);
                c.drawCircle(kx, kcy + 1, SL_TH / 2 + 1, solid(KNOB_SH));   // 0 1px 2px rgba(0,0,0,.25)
                c.drawCircle(kx, kcy, SL_TH / 2, solid(onC));
                Ui.txtR(c, slText(it), it.r, cy, 12, dk ? VAL_C_D : VAL_C_L, Ui.SANS);
                break;
            }
            case FIELD: {
                Ui.txtL(c, it.label, it.l, cy, ROW_FS, ink, Ui.SANS);
                Ui.rr(c, it.boxL, it.boxT, it.boxL + TOK_W, it.boxT + TOK_H, TOK_RAD,
                        dk ? SEG_BG_D : SEG_BG_L);
                Ui.rrs(c, it.boxL + .5f, it.boxT + .5f, it.boxL + TOK_W - .5f,
                        it.boxT + TOK_H - .5f, TOK_RAD,
                        editing == it ? onC : hair, editing == it ? 1.5f : 1);
                boolean blank = SettingsText.empty(it.value);
                String show = blank ? (it.id == ID_PTK ? "仅存本机" : "点这里改")
                        : Ui.ellipsize(it.value, TOK_W - 16, 12, Ui.SANS);
                Ui.txtL(c, show, it.boxL + 8, cy, 12, blank ? secC : ink, Ui.SANS);
                if (editing != it) Ui.txtR(c, "✎", it.boxL + TOK_W - 6, cy, 11, secC, Ui.SANS);
                break;
            }
            case INFO: {
                Ui.txtL(c, it.label, it.l, cy, ROW_FS, ink, Ui.SANS);
                Ui.txtR(c, Ui.ellipsize(SettingsText.empty(it.value) ? "—" : it.value, 150, 12, Ui.SANS),
                        it.r, cy, 12, secC, Ui.SANS);
                break;
            }
            case LIST: {
                String[][] rows = it.id == ID_SESS ? sessRows : selfRows;
                if (rows == null) break;
                for (int i = 0; i < rows.length; i++) {
                    float ry = it.t + i * LIST_PITCH + LIST_PITCH / 2;
                    String[] row = rows[i];
                    float lx = it.l;
                    if (row.length > 2 && row[2] != null) {
                        c.drawCircle(lx + LIST_DOT / 2, ry, LIST_DOT / 2, solid(dotCol(row[2], dk)));
                        lx += LIST_DOT + 5;
                    }
                    Ui.txtL(c, Ui.ellipsize(row[0] == null ? "" : row[0], it.r - lx - 60, LIST_FS, Ui.SANS),
                            lx, ry, LIST_FS, dk ? LIST_C_D : LIST_C_L, Ui.SANS);
                    if (row.length > 1 && !SettingsText.empty(row[1]))
                        Ui.txtR(c, row[1], it.r, ry, LIST_FS, ink,
                                hasDigit(row[1]) ? Ui.MONO_B : Ui.SANS_B);
                    Ui.hline(c, it.l, it.r, it.t + (i + 1) * LIST_PITCH + .5f,
                            dk ? LIST_LN_D : LIST_LN_L, 1);
                }
                break;
            }
            case TEXT: {
                String s = SettingsText.textOf(it, ID_NOTE);
                if (SettingsText.empty(s)) break;
                boolean note = it.id == ID_NOTE;
                int col = note ? (dk ? NOTE_C_D : NOTE_C_L) : secC;
                float fs = note || it.id == ID_KEEP ? NOTE_FS : SEC_FS;
                List<String> ls = wrap(s, it.r - it.l);   // wrap() 自己按 \n 断行
                for (int i = 0; i < ls.size(); i++)
                    Ui.txtL(c, ls.get(i), it.l, it.t + fs / 2 + i * NOTE_LH + 2, fs, col, Ui.SANS);
                break;
            }
            default:
                break;
        }
    }

    /** .setseg button.on 的药丸：CSS 没给它过渡，但 140ms 滑动能把「点到了哪一档」说清楚。 */
    private void segPill(Canvas c, SettingsItem it, long now, int onC) {
        int n = it.opts.length;
        float p = it.tw == null ? it.sel : it.tw.value(now);
        int i = (int) Math.floor(p);
        if (i < 0) i = 0;
        if (i > n - 1) i = n - 1;
        int j = Math.min(i + 1, n - 1);
        float fr = p - i;
        if (fr < 0) fr = 0;
        if (fr > 1) fr = 1;
        float pl = it.edges[i * 2] + (it.edges[j * 2] - it.edges[i * 2]) * fr;
        float pr = it.edges[i * 2 + 1] + (it.edges[j * 2 + 1] - it.edges[i * 2 + 1]) * fr;
        Ui.rr(c, pl + .5f, it.boxT + 1.5f, pr - .5f, it.boxT + it.boxH - 1.5f, SEG_RAD - 1.5f, onC);
    }

    /** 紧跟小标题的第一行不画 border-top（CSS .setsec + .setrow{border-top:0}）。 */
    private boolean noBorder(SettingsItem it) {
        int i = items.indexOf(it);
        return i > 0 && items.get(i - 1).kind == SEC;
    }

    private static int dotCol(String k, boolean dk) {
        if ("warn".equals(k)) return DOT_WARN;
        if ("off".equals(k)) return dk ? DOT_OFF_D : DOT_OFF_L;
        return DOT_OK;
    }

    private static final Paint SOLID = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static Paint solid(int color) {
        SOLID.setShader(null);
        SOLID.setStyle(Paint.Style.FILL);
        SOLID.setColor(color);
        return SOLID;
    }

    private String slText(SettingsItem it) {
        if (it.id == ID_LEAD) return fmtLead((int) it.v);
        if (it.id == ID_GAIN) return Math.round(it.v) + "%";
        return Math.round(it.v) + "s";
    }

    /** 基线 fmtLead()（:2496）：0.12s / 0.2s / 0s。 */
    private static String fmtLead(int ms) {
        String s = String.format(java.util.Locale.US, "%.2f", ms / 1000.0);
        if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return s + "s";
    }

    /** 逐字折行（中文没有空格，按字符量）；同时尊重手写的 \n。 */
    private static List<String> wrap(String s, float maxW) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty() || maxW <= 10) {
            if (s != null && !s.isEmpty()) out.add(s);
            return out;
        }
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\n') {
                out.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
            if (Ui.width(cur.toString(), NOTE_FS, Ui.SANS, 0) > maxW) {
                cur.deleteCharAt(cur.length() - 1);
                out.add(cur.toString());
                cur.setLength(0);
                cur.append(ch);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isDigit(s.charAt(i))) return true;
        return false;
    }

    // ══ 触摸 ═════════════════════════════════════════════════
    private boolean touch(MotionEvent e) {
        float x = (e.getX() - ox) / sc, y = (e.getY() - oy) / sc;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downY = lastY = y;
                panning = false;
                closePress = inClose(x, y);
                outPress = !closePress && (x < CARD_L || x > CARD_R || y < CARD_T || y > CARD_B);
                SettingsItem it = hit(x, y + scroll);
                tapped = it;
                pressSeg = null;
                pressIdx = -1;
                dragSl = null;
                if (it != null && it.kind == SL) {
                    dragSl = it;
                    applySlider(it, x);
                } else if (it != null && it.kind == SEG) {
                    int k = segIdx(it, x);
                    if (k >= 0) {
                        pressSeg = it;
                        pressIdx = k;
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (dragSl != null) {
                    applySlider(dragSl, x);
                    invalidate();
                    return true;
                }
                if (!panning && Math.abs(y - downY) > 8) panning = true;
                if (panning) {
                    scroll = Math.max(0, Math.min(over(), scroll - (y - lastY)));
                    lastY = y;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                if (dragSl != null) {
                    SettingsItem it = dragSl;
                    dragSl = null;
                    flushSlider(it);
                    clearPress();
                    return true;
                }
                int idx = pressIdx;
                SettingsItem seg = pressSeg;
                boolean wasClose = closePress, wasOut = outPress;
                clearPress();
                if (!up || panning) return true;
                // × 和卡外都不是列表项，hit() 一定给 null，所以这段必须排在 tapped==null 之前，
                // 否则「点 × 关不掉设置页」。
                if (wasClose) {
                    if (inClose(x, y)) finish();
                    return true;
                }
                if (wasOut) {
                    finish();
                    return true;
                }
                if (tapped == null || hit(x, y + scroll) != tapped) return true;
                SettingsItem it = tapped;
                if (it.kind == SEG) {
                    int k = segIdx(it, x);
                    if (k >= 0) onSeg(it, k);
                    else if (idx >= 0 && it == seg) onSeg(it, idx);   // 手指滑出按钮外再抬：按按下的那个算
                    return true;
                }
                if (it.kind == SL) return true;
                if (it.kind == FIELD) {
                    openEditor(it);
                    return true;
                }
                if (it.kind == SW) {
                    onSwitch(it);
                    return true;
                }
                if (it.kind == LIST) {
                    refreshExtras();
                    return true;
                }
                if (it.kind == TEXT && it.id == ID_NOTE) {
                    note = null;
                    bind();
                    layout();
                    invalidate();
                }
                return true;
            }
            default:
                return super.onTouchEvent(e);
        }
    }

    private void clearPress() {
        closePress = false;
        outPress = false;
        pressSeg = null;
        pressIdx = -1;
        invalidate();
    }

    private static boolean inClose(float x, float y) {
        return x >= CLOSE_L && x <= CLOSE_L + CLOSE_S && y >= CLOSE_T && y <= CLOSE_T + CLOSE_S;
    }

    private SettingsItem hit(float x, float y) {
        if (y < BODY_T - 6) return null;
        for (int i = 0; i < items.size(); i++) {
            SettingsItem it = items.get(i);
            if (it.kind == SEC) continue;
            if (x >= it.l && x <= it.r && y >= it.t - 1 && y <= it.b + 1) return it;
        }
        return null;
    }

    private int segIdx(SettingsItem it, float x) {
        if (it == null || it.edges == null) return -1;
        if (x < it.boxL - 4 || x > it.boxL + it.boxW + 4) return -1;
        for (int i = 0; i < it.opts.length; i++)
            if (x >= it.edges[i * 2] - 1 && x <= it.edges[i * 2 + 1] + 1) return i;
        return -1;
    }

    // ══ 滑杆 ═════════════════════════════════════════════════
    private void applySlider(SettingsItem it, float x) {
        float f = (x - it.boxL - SL_TH / 2) / (SL_W - SL_TH);   // 与 drawItem 的钮心公式互逆
        if (f < 0) f = 0;
        if (f > 1) f = 1;
        float v = Math.round((it.lo + f * (it.hi - it.lo)) / it.step) * it.step;
        if (v < it.lo) v = it.lo;
        if (v > it.hi) v = it.hi;
        if (v == it.v) return;
        it.v = v;
        if (it.id == ID_LEAD) Cfg.get().leadSet((int) v);
        if (it.id == ID_GAIN) Cfg.get().gainSet(v / 100);
        if (it.id == ID_HOLD) Cfg.get().standbyHold = v;
        if (it.id == ID_GAIN) {
            mh.removeCallbacks(gainTask);
            mh.postDelayed(gainTask, DEBOUNCE_MS);
        } else if (it.id == ID_HOLD) {
            mh.removeCallbacks(holdTask);
            mh.postDelayed(holdTask, DEBOUNCE_MS);
        }
        invalidate();
    }

    private void flushSlider(SettingsItem it) {
        if (it.id == ID_GAIN) {
            mh.removeCallbacks(gainTask);
            pushGain();
        } else if (it.id == ID_HOLD) {
            mh.removeCallbacks(holdTask);
            pushHold();
        }
    }

    private final Runnable gainTask = new Runnable() {
        @Override
        public void run() {
            pushGain();
        }
    };

    private final Runnable holdTask = new Runnable() {
        @Override
        public void run() {
            pushHold();
        }
    };

    // ══ 动作 ═════════════════════════════════════════════════
    private void onSeg(SettingsItem it, int idx) {
        Cfg g = Cfg.get();
        int v = it.optIds[idx];
        switch (it.id) {
            case ID_THEME:
                g.themeForce = v;
                g.save();
                Ui.setTheme(Ui.autoDark());          // 本页和背后的面板一起换
                bind();
                layout();
                invalidate();
                return;
            case ID_PET:                           // 更换宠物伙伴：写 monitorx_pet.type，MainActivity.onResume 读回并走 selectPet
                getSharedPreferences("monitorx_pet", MODE_PRIVATE).edit().putInt("type", v).apply();
                bind();
                layout();
                invalidate();
                return;
            case ID_STAY:                          // 基线 SET.stay：auto=自动返回 / stay=停留音乐
                g.stay = v == 1;
                g.save();
                invalidate();
                return;
            case ID_POWER:
                power(v);
                return;
            case ID_VOL:
                musicCmd(v == V_UP ? "vol_up" : (v == V_DOWN ? "vol_down" : "mute"));
                return;
            case ID_TOOLS:
                if (v == TL_RECHECK) refreshAll();
                else sysSettings();
                return;
            case ID_REPAIR:
                guard(ID_REPAIR, TL_REPAIR, new Runnable() {
                    @Override
                    public void run() {
                        Cfg.get().clearPair();
                        startActivity(new Intent(SettingsActivity.this, PairActivity.class));
                        finish();
                    }
                });
                return;
            default:
                break;
        }
    }

    private void onSwitch(SettingsItem it) {
        Cfg g = Cfg.get();
        if (it.id == ID_OLD) {
            g.oldMode = !g.oldMode;               // 帧率上限/发光/阴影都是即时读 Cfg，不用重载
            g.save();
        } else if (it.id == ID_PET3D) {
            g.pet3d = !g.pet3d;
            g.save();
            if (g.pet3d) Pet3D.prewarmAsync(this);   // 现场打开 3D：后台把 GLB 解析起来，返回面板即生效
        } else if (it.id == ID_ALARM) {
            g.alarm = !g.alarm;                   // Renderer.alertCheck 首行就挡这条
            g.save();
        } else if (it.id == ID_MA) {
            g.musicAuto = !g.musicAuto;
            g.save();
        } else if (it.id == ID_KAR) {
            g.kar = !g.kar;                       // 生效点：Music 的行级高亮 vs 逐字擦亮
            g.save();
        } else if (it.id == ID_MIC) {
            // 与 MainActivity.musicAction() 同一条命令：toggle + 本机增益
            post2("/api/mic", "{\"action\":\"toggle\",\"gain\":" + g.micGain + "}", micCb);
            return;
        }
        bind();
        layout();
        invalidate();
    }

    /**
     * 破坏性动作的 4 秒「确认?」闸（基线 pwArm，dashboard.html:2601-2615）：
     * 第一下只把按钮换成「确认?」，4 秒内再点同一条才真执行，超时自动收回。
     * 基线只挡 restart/shutdown；按工单把 sleep 与「重新配对」（清 token 掉线）一起挡上。
     */
    private boolean guard(int id, int opt, Runnable go) {
        long now = System.currentTimeMillis();
        if (armedId != id || armedOpt != opt || now - armedAt > ARM_MS) {
            armedId = id;
            armedOpt = opt;
            armedAt = now;
            note = "再点一次「" + armLabel(id, opt) + "」才会执行；4 秒不点自动收回";
            armedNote = true;
            bind();
            layout();
            invalidate();
            return false;
        }
        armedId = 0;
        armedOpt = 0;
        armedAt = 0;
        armedNote = false;              // 接下来写的是执行结果，别再自动清掉
        if (go != null) go.run();
        return true;
    }

    private static String armLabel(int id, int opt) {
        if (id == ID_REPAIR) return "重新配对";
        return opt == PW_SLEEP ? "睡眠" : (opt == PW_RESTART ? "重启" : "关机");
    }

    /**
     * 电源控制。口令取 {@link Cfg#powerToken}（旧版只读输入框、从不写回 Cfg，
     * 每次重开都要重输 —— 这是本次修的 bug）。
     */
    private void power(final int opt) {
        final String act = opt == PW_LOCK ? "lock" : (opt == PW_SLEEP ? "sleep"
                : (opt == PW_RESTART ? "restart" : "shutdown"));
        final String tok = Cfg.get().powerToken == null ? "" : Cfg.get().powerToken.trim();
        if (tok.isEmpty()) {
            note = "还没填口令：PC 端 settings.json 设好 power_token，再点「电源口令」那一行填进来";
            bind();
            layout();
            invalidate();
            return;
        }
        if (opt != PW_LOCK && !guard(ID_POWER, opt, null)) return;
        post2("/api/power", PowerActions.body(act, tok),
                new CB() {
                    @Override
                    public void on(String code, String body) {
                        note = powerMsg(code, body, act);
                        bind();
                        layout();
                        invalidate();
                    }
                });
    }

    private static String powerMsg(String code, String body, String act) {
        if (code == null) return "未执行：连不上服务器";
        JSONObject o = null;
        try {
            o = new JSONObject(body == null ? "" : body);
        } catch (Exception ignored) { }
        if ("200".equals(code) && o != null && o.optBoolean("ok", false))
            return "已执行：" + o.optString("msg", act);
        String err = o == null ? null : o.optString("err", null);
        if ("power disabled".equals(err)) err = "PC 端没设 power_token，电源控制是关的";
        else if ("bad token".equals(err)) err = "口令不对（PC settings.json 的 power_token）";
        else if (SettingsText.empty(err)) err = "HTTP " + code;
        return "未执行：" + err;
    }

    private void musicCmd(String action) {
        post2("/api/music/control", "{\"action\":\"" + action + "\"}", null);
    }

    private void pushGain() {
        double g = Cfg.get().micGain;
        // 服务端 /api/mic 只认 on/off/toggle（HttpRouter.cs:225），没有「只改增益」这个 action。
        // 所以直通中用 on（状态不变、增益立刻生效）；关着就只存本机，等下一次 toggle 带上去。
        if (micOn) post2("/api/mic", "{\"action\":\"on\",\"gain\":" + g + "}", micCb);
        else note = "增益已存本机（" + Math.round(g * 100) + "%），下次打开直通时生效";
        bind();
        layout();
        invalidate();
    }

    private void pushHold() {
        final double h = Math.round(Cfg.get().standbyHold);
        Cfg.get().holdSet(h);
        post2("/api/settings", "{\"standby_hold\":" + h + "}", new CB() {
            @Override
            public void on(String code, String body) {
                if (code != null && code.startsWith("200")) {
                    parseSettings(body);
                    note = "待机保留已设为 " + Math.round(Cfg.get().standbyHold) + "s（服务端热生效）";
                } else note = "待机保留没写进服务端，只存了本机";
                bind();
                layout();
                invalidate();
            }
        });
    }

    private final CB micCb = new CB() {
        @Override
        public void on(String code, String body) {
            if (code != null && code.startsWith("200")) {
                parseMic(body);
            } else if (code == null) {
                note = "直通没响应：连不上 " + Cfg.get().base();
            } else if ("401".equals(code) || "403".equals(code)) {
                note = "直通被挡：配对 token 已失效（HTTP " + code + "），请重新配对";
            } else {
                micSupported = false;
                note = "直通没响应：HTTP " + code + "（这台 PC 的服务端没有 /api/mic？）";
            }
            bind();
            layout();
            invalidate();
        }
    };

    private void sysSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            note = "打不开系统设置页：" + e.getMessage();
            bind();
            invalidate();
        }
    }

    // ══ 网络 ═════════════════════════════════════════════════
    private interface CB {
        void on(String code, String body);       // code==null 表示连不上/非 200
    }

    private void get2(String path, CB cb) {
        net(path, null, cb);
    }

    private void post2(String path, String body, CB cb) {
        net(path, body, cb);
    }

    private void net(final String path, final String body, final CB cb) {
        if (!Cfg.get().paired() && !"/api/pair".equals(path)) {
            if (cb != null) cb.on(null, null);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String code = null, txt = null;
                try {
                    if (body == null) {
                        String s = Net.httpGet(path, 7000);   // 非 200 一律 null（Net.java:250）
                        if (s != null) {
                            code = "200";
                            txt = s;
                        }
                    } else {
                        String r = Net.httpPost(path, body, 7000);
                        if (r != null) {
                            int n = r.indexOf('\n');
                            code = n < 0 ? r : r.substring(0, n);
                            txt = n < 0 ? "" : r.substring(n + 1);
                        }
                    }
                } catch (Exception ignored) { }
                final String fc = code, ft = txt;
                if (cb == null) return;
                mh.post(new Runnable() {
                    @Override
                    public void run() {
                        if (alive) cb.on(fc, ft);
                    }
                });
            }
        }, "set-net").start();
    }

    /** 打开设置 / 手动「重新检查」时的一次性拉取：hold、mic 状态、战绩、自检。 */
    private void refreshAll() {
        note = null;
        get2("/api/settings", new CB() {
            @Override
            public void on(String code, String body) {
                parseSettings(body);
                bind();
                invalidate();
            }
        });
        get2("/api/stats", new CB() {
            @Override
            public void on(String code, String body) {
                if (body == null) return;
                try {
                    parseMic(new JSONObject(body).optJSONObject("mic"));
                } catch (Exception ignored) { }
                bind();
                invalidate();
            }
        });
        refreshExtras();
    }

    private void refreshExtras() {
        note = null;
        get2("/api/game/sessions", new CB() {
            @Override
            public void on(String code, String body) {
                sessRows = parseSessions(body);
                layout();
                invalidate();
            }
        });
        get2("/api/selftest", new CB() {
            @Override
            public void on(String code, String body) {
                selfRows = parseSelftest(body);   // 顺带回填 lyric_source
                bind();
                layout();
                invalidate();
            }
        });
    }

    private void parseSettings(String body) {
        if (body == null) return;
        try {
            JSONObject o = new JSONObject(body);
            double h = o.optDouble("standby_hold", Double.NaN);
            if (!Double.isNaN(h)) Cfg.get().holdSet(h);
            String wc = o.optString("weather_city", null);
            if (wc != null) Cfg.get().weatherCity = wc;
        } catch (Exception ignored) { }
    }

    private void parseMic(String body) {
        try {
            parseMic(new JSONObject(body == null ? "" : body));
        } catch (Exception ignored) { }
    }

    /** 服务端回的就是 MicThrough.PublicJson()：{on,gain,level,err,left}。 */
    private void parseMic(JSONObject mi) {
        if (mi == null) {
            micSupported = false;
            micKnown = true;
            return;
        }
        micKnown = true;
        micSupported = true;
        micOn = mi.optBoolean("on", false);
        micLeft = mi.optInt("left", 0);
        String e = mi.optString("err", null);
        micErr = SettingsText.empty(e) || "null".equals(e) ? null : e;
        double g = mi.optDouble("gain", Double.NaN);
        if (!Double.isNaN(g)) Cfg.get().gainSet(g);   // 基线 refresh() 也是拿 LASTMIC.gain 回灌滑杆
    }

    /** 基线 micStatusText()（:2269）。 */
    private String micText() {
        if (!micSupported) return "服务端未支持";
        if (micOn) return "直通中" + (micLeft > 0 ? "，" + (int) Math.ceil(micLeft / 60.0) + " 分钟后自动关" : "");
        return micErr != null ? "不可用：" + micErr : "关闭";
    }

    /** 基线 loadSess()（:3424）：前几局 + 今日合计。字段名冻结，只读不写。 */
    private static String[][] parseSessions(String body) {
        List<String[]> out = new ArrayList<String[]>();
        if (body == null) {
            out.add(new String[]{"读不到（检查配对与地址）", "", "warn"});
            return arr(out);
        }
        try {
            JSONObject o = new JSONObject(body);
            JSONArray lst = o.optJSONArray("list");
            if (lst == null || lst.length() == 0) {
                out.add(new String[]{"还没有完整一局的记录", "", null});
                return arr(out);
            }
            int n = Math.min(lst.length(), 5);                 // 基线 i < lst.length && i < 5
            for (int i = 0; i < n; i++) {
                JSONObject s = lst.optJSONObject(i);
                if (s == null) continue;
                Calendar cal = Calendar.getInstance();
                cal.setTimeInMillis(s.optLong("start", 0) * 1000L);
                String name = s.optString("name", "");
                if (SettingsText.empty(name)) name = s.optString("exe", "—");
                out.add(new String[]{
                        trimTo(name, 10) + "  " + p2(cal.get(Calendar.HOUR_OF_DAY)) + ":"
                                + p2(cal.get(Calendar.MINUTE)),
                        fmtDur(s.optInt("dur_s", 0)) + " 均" + rnd(s, "avg") + " 低" + rnd(s, "low1"),
                        null});
            }
            out.add(new String[]{"今日合计",
                    fmtDur(o.optLong("today_s", 0)) + "  " + o.optInt("rounds", 0) + " 局", null});
        } catch (Exception e) {
            out.add(new String[]{"战绩解析失败", "", "warn"});
        }
        return arr(out);
    }

    /**
     * 基线 loadSelf()（:3452）逐行照搬；末尾两行换成本机渲染状态（旧页的「本机渲染状态」），
     * 顺手把 lyric_source 抓给「歌词来源」那一行（基线那一行来自 /api/lyrics 的 mLsrc）。
     */
    private String[][] parseSelftest(String body) {
        List<String[]> out = new ArrayList<String[]>();
        if (body == null) {
            out.add(new String[]{"读不到 /api/selftest", "", "warn"});
            out.add(new String[]{"本机画布", MainActivity.hwCanvas() ? "硬件 View(GPU)" : "软件画布",
                    MainActivity.hwCanvas() ? "" : "off"});
            return arr(out);
        }
        try {
            JSONObject o = new JSONObject(body);
            lyricSrc = o.optString("lyric_source", "");
            JSONObject src = o.optJSONObject("src");
            JSONObject th = o.optJSONObject("threads");
            JSONObject rs = o.optJSONObject("restarts");
            StringBuilder dead = new StringBuilder();
            int nTh = 0;
            if (th != null) {
                Iterator<String> it = th.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    nTh++;
                    if (!th.optBoolean(k, true)) {
                        if (dead.length() > 0) dead.append('/');
                        dead.append(k);
                    }
                }
            }
            int rn = 0;
            if (rs != null) {
                Iterator<String> it = rs.keys();
                while (it.hasNext()) rn += rs.optInt(it.next(), 0);
            }
            out.add(row("采样线程",
                    dead.length() > 0 ? "断了 " + dead : nTh + " 条在跑" + (rn != 0 ? " · 重起 " + rn : ""),
                    dead.length() > 0 ? "off" : ""));
            out.add(row("音乐 SMTC", (o.optBoolean("music", false) ? "有会话 · " : "无会话 · ")
                    + age(src, "smtc", 6, false), ageCol(src, "smtc", 6, false)));
            boolean lxOk = o.optBoolean("lx_ok", false);
            out.add(row("洛雪 API", (lxOk ? "在线 :" + o.optInt("lx_port", 0) : "连不上")
                    + " · " + age(src, "lx", 6, false), lxOk ? ageCol(src, "lx", 6, false) : "off"));
            out.add(row("硬件监控", age(src, "lhm", 6, false) + "（LibreHardwareMonitor）",
                    ageCol(src, "lhm", 6, false)));
            int wc = o.optInt("ws_clients", 0);
            // 基线：点色永远跟随 src.pm（idle=true → 空值算 warn），文字才看有没有连接
            out.add(row("帧率 PresentMon", wc > 0 ? age(src, "pm", 5, true) : "未在游戏中/无帧",
                    ageCol(src, "pm", 5, true)));
            out.add(row("音频频谱", o.optInt("spec_bands", 0) + " 段 · " + age(src, "spec", 3, true),
                    ageCol(src, "spec", 3, true)));
            out.add(row("推送", wc > 0 ? wc + " 个客户端在线" : "无连接（走轮询）", wc > 0 ? "" : "warn"));
            int ll = o.optInt("lyric_lines", 0);
            out.add(row("歌词", ll > 0 ? ll + " 行" : "无", ll > 0 ? "" : "warn"));
            boolean pwOn = o.optBoolean("power_on", false);
            out.add(row("电源控制", pwOn ? "已开启" : "PC 未设口令", pwOn ? "" : "warn"));
        } catch (Exception e) {
            out.add(new String[]{"自检解析失败", "", "warn"});
        }
        out.add(row("本机画布", MainActivity.hwCanvas() ? "硬件 View(GPU)"
                : "软件画布(已退化)", MainActivity.hwCanvas() ? "" : "off"));
        out.add(row("累计帧 / 本页", String.valueOf(MainActivity.frameCount()), null));
        return arr(out);
    }

    private static String[] row(String a, String b, String dot) {
        return new String[]{a, b, dot};
    }

    /**
     * 基线 loadSelf() 里的 age()（dashboard.html:3459-3466）：
     * 空值 → idle ? 「未采集」/warn : 「无数据」/off；&lt;=live 绿；&lt;=60 橙；更久红。
     */
    private static String age(JSONObject src, String k, int live, boolean idle) {
        double v = val(src, k);
        if (Double.isNaN(v)) return idle ? "未采集" : "无数据";
        int s = (int) Math.round(v);
        if (s <= 60) return s + "s 前";
        return (s / 60) + "min 前";
    }

    private static String ageCol(JSONObject src, String k, int live, boolean idle) {
        double v = val(src, k);
        if (Double.isNaN(v)) return idle ? "warn" : "off";
        return v <= live ? "" : (v <= 60 ? "warn" : "off");
    }

    private static double val(JSONObject src, String k) {
        return src == null ? Double.NaN : src.optDouble(k, Double.NaN);
    }

    private static String rnd(JSONObject s, String k) {
        double v = s.optDouble(k, Double.NaN);
        return Double.isNaN(v) ? "--" : String.valueOf(Math.round(v));
    }

    private static String p2(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    /** 基线 fmtDur()（:3417）：1h02m / 2m05s。 */
    private static String fmtDur(long sec) {
        if (sec < 0) sec = 0;
        long h = sec / 3600, m = sec % 3600 / 60;
        if (h > 0) return h + "h" + (m < 10 ? "0" : "") + m + "m";
        return m + "m" + (sec % 60 < 10 ? "0" : "") + (sec % 60) + "s";
    }

    private static String trimTo(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static String[][] arr(List<String[]> l) {
        return l.toArray(new String[l.size()][]);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "").replace("\"", "");
    }

    // ══ 文本输入（电源口令 / 设备名）════════════════════════
    /**
     * Canvas 页里没法直接打字，所以只在这一行上面盖一个真 EditText：圆角、底色、描边
     * 全按 .settok 烘（radius 8、#fff / #161c19、发丝描边），边打边写回 Cfg —— 等价基线
     * #set-ptok 的 change 事件（pTokSet()），不需要「保存」按钮；键盘挡住也能从底下的行看到实时值。
     */
    private void openEditor(SettingsItem it) {
        if (it == null || it.kind != FIELD) return;
        editing = it;
        if (editor == null) editor = makeEditor();
        editor.setInputType(it.pwd
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(TOK_RAD * sc);
        bg.setColor(Ui.dark ? SEG_BG_D : SEG_BG_L);
        bg.setStroke(Math.max(1, (int) sc), Ui.dark ? TRK_D : Ui.cardBorder);
        editor.setBackground(bg);
        editor.setTextColor(Ui.ink);
        editor.setHintTextColor(Ui.mut);
        editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12 * sc);
        String cur = it.id == ID_PTK ? Cfg.get().powerToken
                : it.id == ID_DEV ? Cfg.get().deviceName : Cfg.get().weatherCity;
        editor.setText(cur == null ? "" : cur);
        editor.setSelection(editor.getText().length());
        placeEditor(it);
        editor.setVisibility(View.VISIBLE);
        editor.requestFocus();
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(editor, InputMethodManager.SHOW_FORCED);
        } catch (Exception ignored) { }
        invalidate();
    }

    private EditText makeEditor() {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setBackgroundColor(0x00000000);
        e.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) { }

            @Override
            public void afterTextChanged(Editable s) {
                commitEdit(s == null ? "" : s.toString());
            }
        });
        e.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent ev) {
                hideEditor();
                invalidate();
                return true;
            }
        });
        root.addView(e, new FrameLayout.LayoutParams(10, 10));
        return e;
    }

    private void placeEditor(SettingsItem it) {
        if (editor == null || it == null || sc <= 0) return;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.round(it.boxW * sc), Math.round(it.boxH * sc));
        lp.leftMargin = Math.round(ox + it.boxL * sc);
        lp.topMargin = Math.round(oy + (it.boxT - scroll) * sc);
        editor.setPadding(Math.round(8 * sc), 0, Math.round(8 * sc), 0);
        editor.setLayoutParams(lp);
        editor.requestLayout();
    }

    private void commitEdit(String raw) {
        String s = raw == null ? "" : raw.trim();
        Cfg g = Cfg.get();
        boolean dev = editing != null && editing.id == ID_DEV;
        boolean wx = editing != null && editing.id == ID_WCITY;
        String old = dev ? g.deviceName : wx ? g.weatherCity : g.powerToken;
        if (old == null) old = "";
        if (dev) {
            g.deviceName = s;                    // 下次 /api/pair 带上去（服务端没有改名接口）
        } else if (wx) {
            g.weatherCity = s;                   // 收键盘时统一推给服务端（hideEditor → pushCity）
        } else {
            g.powerToken = s;                    // 修 bug：旧版 ptok 只读不写，重开页面就得重输
        }
        g.save();
        if (!old.equals(s)) {
            // 基线 #set-ptok 的 change 事件（dashboard.html:2616-2619）会落一句 pwNote
            note = dev
                    ? (s.isEmpty() ? "设备名清空了，下次配对会用机型名" : "设备名已存本机，下次配对带上去")
                    : wx
                    ? (s.isEmpty() ? "已清空，天气改回 IP 自动定位" : "收起键盘后生效")
                    : (s.isEmpty() ? "口令已清除，电源键会被服务端挡下"
                    : "口令已存本机（不回传 PC），PC 端 settings.json 里要有一致的 power_token");
            bind();
            layout();
        }
        str(editing == null ? ID_PTK : editing.id,
                editing != null && (editing.id == ID_DEV || editing.id == ID_WCITY)
                        ? (s.isEmpty() ? (editing.id == ID_DEV ? "未命名" : "自动（IP 定位）") : s)
                        : (s.isEmpty() ? "" : SettingsText.dots(s.length())));
        invalidate();
    }

    /** 天气城市推给服务端（/api/settings），服务端热生效、下轮刷新用新城市。 */
    private void pushCity() {
        final String city = Cfg.get().weatherCity == null ? "" : Cfg.get().weatherCity.trim();
        post2("/api/settings", "{\"weather_city\":\"" + esc(city) + "\"}", new CB() {
            @Override
            public void on(String code, String body) {
                if (code != null && code.startsWith("200")) {
                    parseSettings(body);
                    note = city.isEmpty()
                            ? "天气已改回 IP 自动定位"
                            : "天气城市已设为 " + city + "（几分钟内刷新）";
                } else {
                    note = "天气城市没写进服务端，只存了本机";
                }
                bind();
                layout();
                invalidate();
            }
        });
    }

    private void hideEditor() {
        if (editor == null) return;
        if (editing != null) {
            commitEdit(editor.getText() == null ? "" : editor.getText().toString());
            if (editing.id == ID_WCITY) pushCity();
        }
        editor.setVisibility(View.GONE);
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(editor.getWindowToken(), 0);
        } catch (Exception ignored) { }
        editing = null;
    }
}
