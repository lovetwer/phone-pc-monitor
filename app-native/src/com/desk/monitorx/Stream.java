package com.desk.monitorx;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.content.Context;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * 整屏串流模式（真·副屏）：覆盖层 + SurfaceView + 手写 WS 客户端 + 硬解。
 *
 * 生命周期由 MainActivity 驱动：open() 进、onPause → suspend()（全停、点按恢复）、
 * onBackPressed → close()。全部 UI 代码构建（与 PairActivity 一致），深色样式。
 * 触摸归一化坐标发给服务端注入，键盘面板发文本/按键 JSON。
 */
public final class Stream {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean open = false;
    private static Activity act;
    private static FrameLayout root;
    private static SurfaceView sv;
    private static TextView statusTv;
    private static LinearLayout kbPanel;
    private static EditText inputEt;
    private static float density = 1f;

    private static StreamClient client;
    private static StreamDecoder decoder;
    private static boolean suspended;
    private static boolean kbShown;

    // ── 触摸状态（只认第一个指针）──
    private static int activeId = -1;
    private static float dnX, dnY, lastX, lastY;
    private static long dnAt, lastMoveAt;
    private static boolean movedFar, consumed, ignoreGesture;

    private Stream() { }

    public static boolean isOpen() { return open; }

    // ══ 打开 / 关闭 ═══════════════════════════════════

    public static void open(Activity a) {
        if (open) return;
        open = true;
        suspended = false;
        kbShown = false;
        act = a;
        density = a.getResources().getDisplayMetrics().density;

        decoder = new StreamDecoder(decSink);
        client = new StreamClient(clientSink);

        buildUi(a);

        ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
        content.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        startLink();
    }

    public static void close() {
        if (!open) return;
        open = false;
        suspended = false;
        hideIme();
        if (client != null) client.stop();
        if (decoder != null) { decoder.stop(); decoder.setSurface(null); }
        client = null;
        decoder = null;
        MAIN.removeCallbacks(lpCheck);
        if (root != null && root.getParent() != null) {
            ((ViewGroup) root.getParent()).removeView(root);
        }
        root = null;
        sv = null;
        statusTv = null;
        kbPanel = null;
        inputEt = null;
        act = null;
        activeId = -1;
    }

    /** MainActivity.onPause 调用：全停，覆盖层留着显示「已暂停」，点按恢复。 */
    public static void suspend() {
        if (!open || suspended) return;
        suspended = true;
        MAIN.removeCallbacks(lpCheck);
        if (client != null) client.stop();
        if (decoder != null) decoder.stop();
        setStatus("已暂停，点按恢复");
    }

    private static void resume() {
        if (!open || !suspended) return;
        suspended = false;
        startLink();
    }

    private static void startLink() {
        if (!Cfg.get().paired()) {
            setStatus("未配对，无法串流");
            return;
        }
        setStatus("连接中…");
        if (client != null) client.start();
    }

    // ══ UI 构建 ═══════════════════════════════════════

    private static void buildUi(Activity a) {
        root = new FrameLayout(a);
        root.setBackgroundColor(Color.BLACK);
        root.setClickable(true);
        root.setOnTouchListener((v, e) -> {
            if (suspended && e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                resume();
                return true;
            }
            return false;   // 其余交给 clickable 消费，别漏到下层主界面
        });

        sv = new SurfaceView(a);
        sv.setClickable(true);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(1, 1);
        slp.gravity = Gravity.CENTER;
        root.addView(sv, slp);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (decoder != null) decoder.setSurface(holder.getSurface());
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) { }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                if (decoder != null) decoder.setSurface(null);
            }
        });
        sv.setOnTouchListener(Stream::onSurfaceTouch);

        statusTv = new TextView(a);
        statusTv.setTextColor(0xFFE9EEEA);
        statusTv.setTextSize(16);
        statusTv.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER;
        root.addView(statusTv, tlp);

        Button closeBtn = overlayBtn(a, "✕");
        closeBtn.setOnClickListener(v -> close());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(48), dp(48));
        clp.gravity = Gravity.TOP | Gravity.RIGHT;
        clp.setMargins(0, dp(8), dp(8), 0);
        root.addView(closeBtn, clp);

        Button kbBtn = overlayBtn(a, "⌨");
        kbBtn.setOnClickListener(v -> toggleKeyboard());
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(dp(48), dp(48));
        klp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        klp.setMargins(0, 0, dp(8), dp(8));
        root.addView(kbBtn, klp);

        kbPanel = buildKeyboardPanel(a);
        kbPanel.setVisibility(View.GONE);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM;
        root.addView(kbPanel, plp);
    }

    private static Button overlayBtn(Activity a, String text) {
        Button b = new Button(a);
        b.setText(text);
        b.setTextSize(18);
        b.setTextColor(0xFFE9EEEA);
        b.setBackgroundColor(0xAA2A2E2C);
        return b;
    }

    private static LinearLayout buildKeyboardPanel(Activity a) {
        LinearLayout panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xE61A1D1F);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));

        LinearLayout row1 = new LinearLayout(a);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        inputEt = new EditText(a);
        inputEt.setHint("输入文字，发到电脑");
        inputEt.setInputType(InputType.TYPE_CLASS_TEXT);
        inputEt.setSingleLine(true);
        inputEt.setTextColor(0xFFE9EEEA);
        inputEt.setHintTextColor(0xFF5A625C);
        inputEt.setTextSize(15);
        row1.addView(inputEt, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button send = new Button(a);
        send.setText("发送");
        send.setOnClickListener(v -> {
            String s = inputEt.getText().toString();
            if (!s.isEmpty() && client != null) {
                client.sendText("{\"t\":\"text\",\"s\":\"" + esc(s) + "\"}");
            }
            inputEt.setText("");
        });
        row1.addView(send);
        panel.addView(row1);

        LinearLayout row2 = new LinearLayout(a);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(6), 0, 0);
        String[][] keys = {
                {"Esc", "esc"}, {"Tab", "tab"}, {"回车", "enter"}, {"退格", "back"},
                {"←", "left"}, {"→", "right"}, {"↑", "up"}, {"↓", "down"},
                {"Del", "del"}, {"Win", "win"},
        };
        for (String[] k : keys) {
            Button b = new Button(a);
            b.setText(k[0]);
            b.setTextSize(13);
            final String code = k[1];
            b.setOnClickListener(v -> {
                if (client != null) client.sendText("{\"t\":\"key\",\"k\":\"" + code + "\"}");
            });
            row2.addView(b, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        panel.addView(row2);
        return panel;
    }

    private static void toggleKeyboard() {
        kbShown = !kbShown;
        kbPanel.setVisibility(kbShown ? View.VISIBLE : View.GONE);
        InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm == null) return;
        if (kbShown) {
            inputEt.requestFocus();
            imm.showSoftInput(inputEt, InputMethodManager.SHOW_IMPLICIT);
        } else {
            imm.hideSoftInputFromWindow(inputEt.getWindowToken(), 0);
        }
    }

    private static void hideIme() {
        if (act == null || inputEt == null) return;
        InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(inputEt.getWindowToken(), 0);
    }

    private static void setStatus(final String s) {
        MAIN.post(() -> {
            if (statusTv == null) return;
            if (s == null) {
                statusTv.setVisibility(View.GONE);
            } else {
                statusTv.setText(s);
                statusTv.setVisibility(View.VISIBLE);
            }
        });
    }

    private static int dp(float v) { return (int) (v * density); }

    // ══ 触摸 → 服务端注入 ═════════════════════════════

    private static final Runnable lpCheck = () -> {
        // 长按：600ms 内几乎没动 → 先抬起再右键，本次触摸到此消费完
        if (activeId >= 0 && !movedFar && !consumed) {
            consumed = true;
            sendTouch("up", lastX, lastY);
            if (client != null) {
                client.sendText("{\"t\":\"rclick\",\"x\":" + num(lastX) + ",\"y\":" + num(lastY) + "}");
            }
        }
    };

    private static boolean onSurfaceTouch(View v, MotionEvent e) {
        if (suspended) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                resume();
                ignoreGesture = true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_UP
                    || e.getActionMasked() == MotionEvent.ACTION_CANCEL) ignoreGesture = false;
            return true;
        }
        if (ignoreGesture) {
            if (e.getActionMasked() == MotionEvent.ACTION_UP
                    || e.getActionMasked() == MotionEvent.ACTION_CANCEL) ignoreGesture = false;
            return true;
        }
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                activeId = e.getPointerId(0);
                dnX = lastX = clamp01(e.getX() / w);
                dnY = lastY = clamp01(e.getY() / h);
                dnAt = System.currentTimeMillis();
                lastMoveAt = 0;
                movedFar = false;
                consumed = false;
                sendTouch("down", lastX, lastY);
                MAIN.removeCallbacks(lpCheck);
                MAIN.postDelayed(lpCheck, 600);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                int i = e.findPointerIndex(activeId);
                if (i < 0) return true;
                float x = clamp01(e.getX(i) / w), y = clamp01(e.getY(i) / h);
                lastX = x;
                lastY = y;
                if (!movedFar && Math.hypot((x - dnX) * w, (y - dnY) * h) > 12) {
                    movedFar = true;
                    MAIN.removeCallbacks(lpCheck);
                }
                if (consumed) return true;
                long now = System.currentTimeMillis();
                if (now - lastMoveAt >= 33) {           // MOVE 节流 33ms
                    lastMoveAt = now;
                    sendTouch("move", x, y);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (e.getPointerId(e.getActionIndex()) != activeId) return true;
                // 主指针提前离屏：按 UP 收尾
                finishTouch(e.getX(e.getActionIndex()) / w, e.getY(e.getActionIndex()) / h);
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int i = e.findPointerIndex(activeId);
                float x = i >= 0 ? e.getX(i) / w : lastX;
                float y = i >= 0 ? e.getY(i) / h : lastY;
                finishTouch(x, y);
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                MAIN.removeCallbacks(lpCheck);
                if (activeId >= 0 && !consumed) sendTouch("up", lastX, lastY);
                activeId = -1;
                return true;
            }
            default:
                return true;   // POINTER_DOWN 等：只认第一个指针，其余忽略
        }
    }

    private static void finishTouch(float x, float y) {
        MAIN.removeCallbacks(lpCheck);
        if (activeId >= 0 && !consumed) sendTouch("up", clamp01(x), clamp01(y));
        activeId = -1;
    }

    private static void sendTouch(String t, float x, float y) {
        if (client != null) {
            client.sendText("{\"t\":\"" + t + "\",\"x\":" + num(x) + ",\"y\":" + num(y) + "}");
        }
    }

    private static float clamp01(float v) { return v < 0 ? 0 : Math.min(v, 1); }

    private static String num(float v) { return String.format(Locale.US, "%.3f", v); }

    /** JSON 字符串转义：引号 / 反斜杠 / 控制符。 */
    static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.toString();
    }

    // ══ 客户端 / 解码器回调 ═══════════════════════════

    private static final StreamClient.Sink clientSink = new StreamClient.Sink() {
        @Override
        public void onFrame(byte[] msg) {
            if (decoder != null) decoder.offer(msg);
        }

        @Override
        public void onState(int state, String why) {
            switch (state) {
                case StreamClient.ST_CONNECTING:
                    setStatus("连接中…");
                    break;
                case StreamClient.ST_CONNECTED:
                    // 连上先发一次画质档 cap（tier=2 即 720p），随后隐藏状态字
                    if (client != null) client.sendText("{\"t\":\"q\",\"tier\":2}");
                    setStatus(null);
                    break;
                case StreamClient.ST_CLOSED:
                    if (!suspended) setStatus("已断开" + (why == null ? "" : "：" + why));
                    break;
                case StreamClient.ST_ERROR:
                    if (!suspended) setStatus("出错" + (why == null ? "" : "：" + why));
                    break;
                default:
                    break;
            }
        }
    };

    private static final StreamDecoder.Sink decSink = new StreamDecoder.Sink() {
        @Override
        public void onFormat(final int w, final int h) {
            MAIN.post(() -> {
                if (root == null || sv == null || w <= 0 || h <= 0) return;
                int rw = root.getWidth(), rh = root.getHeight();
                if (rw <= 0 || rh <= 0) return;
                float s = Math.min((float) rw / w, (float) rh / h);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                lp.gravity = Gravity.CENTER;
                sv.setLayoutParams(lp);
            });
        }

        @Override
        public void onNeedKeyFrame() {
            if (client != null) client.sendText("{\"t\":\"kf\"}");
        }

        @Override
        public void onState(int state, String why) {
            if (state == StreamClient.ST_ERROR && !suspended) setStatus(why);
        }
    };
}
