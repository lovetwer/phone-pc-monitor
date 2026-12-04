package com.desk.monitorx;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 配对页（规格 §3.3 / §3.5）。
 *
 * 公开分发后没有 adb，用户不可能手输 IP —— 所以进来先自动监听 UDP 8125，
 * 扫到 PC 就把地址填好，用户只需要输托盘里显示的 6 位码。
 */
public class PairActivity extends Activity {
    private EditText ipEt, codeEt;
    private TextView status;
    private Button scanBtn;
    private Discovery disc;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Cfg.get().load(this);
        setContentView(build());
        startScan();
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(64), dp(24), dp(64), dp(24));
        root.setBackgroundColor(0xFF101214);

        TextView t = new TextView(this);
        t.setText("连接电脑");
        t.setTextSize(26);
        t.setTextColor(0xFFE9EEEA);
        t.setGravity(Gravity.LEFT);
        root.addView(t);

        TextView hint = new TextView(this);
        hint.setText("1. 电脑上打开 MonitorX（托盘里会显示 6 位配对码）\n2. 手机与电脑连同一个 Wi-Fi\n3. 下面地址应自动填好，输入配对码即可");
        hint.setTextSize(13);
        hint.setTextColor(0xFF8B948C);
        hint.setPadding(0, dp(8), 0, dp(14));
        root.addView(hint);

        ipEt = new EditText(this);
        ipEt.setHint("192.168.1.100");
        ipEt.setText(Cfg.get().host);
        ipEt.setInputType(InputType.TYPE_CLASS_TEXT);
        ipEt.setTextColor(0xFFE9EEEA);
        ipEt.setHintTextColor(0xFF5A625C);
        ipEt.setTextSize(18);
        root.addView(ipEt, lp());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, 0);

        codeEt = new EditText(this);
        codeEt.setHint("6 位配对码");
        codeEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeEt.setTextColor(0xFFE9EEEA);
        codeEt.setHintTextColor(0xFF5A625C);
        codeEt.setTextSize(22);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(codeEt, clp);

        Button pair = new Button(this);
        pair.setText("配对");
        pair.setOnClickListener(v -> doPair());
        row.addView(pair);
        root.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(14), 0, 0);

        scanBtn = new Button(this);
        scanBtn.setText("重新扫描局域网");
        scanBtn.setOnClickListener(v -> startScan());
        row2.addView(scanBtn);

        Button skip = new Button(this);
        skip.setText("跳过，用上面的地址");
        skip.setOnClickListener(v -> {
            Cfg c = Cfg.get();
            String ip = ipEt.getText().toString().trim();
            if (ip.length() < 7) {
                status.setText("先填电脑 IP，或点\"重新扫描局域网\"");
                return;
            }
            c.host = ip;
            c.save();
            // 没令牌就跳过去，MainActivity 每个请求都吃 401，页面永远是空的。
            // 这个按钮只对"以前配对过、现在只想换个地址"有用。
            if (!c.paired()) {
                status.setText("本机还没有配对令牌，跳过会一直 401 —— 请输入电脑托盘里的 6 位配对码");
                return;
            }
            status.setText("正在验证 " + ip + " …");
            verifyHost(ip);
        });
        row2.addView(skip);
        root.addView(row2);

        status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(0xFF8B948C);
        status.setPadding(0, dp(14), 0, 0);
        root.addView(status);
        return root;
    }

    /** 跳过前先用现有令牌打一次 /api/stats，确认这个地址真的能用再进主界面。 */
    private void verifyHost(final String ip) {
        new Thread(() -> {
            String err = null;
            boolean ok = false;
            try {
                ok = Net.httpGet("/api/stats", 4000) != null;
            } catch (Exception e) {
                err = "连不上 " + ip;
            }
            if (!ok && err == null) err = Net.lastHttpErr;
            final boolean good = ok;
            final String why = err == null ? (good ? "" : Net.lastHttpErr) : err;
            runOnUiThread(() -> {
                if (good) { go(); return; }
                if (why != null && why.contains("401")) {
                    Cfg c = Cfg.get();
                    c.token = "";
                    c.pairedAt = 0;
                    c.save();
                    status.setText("令牌已失效，请重新输入电脑托盘里的 6 位配对码");
                } else {
                    status.setText("这个地址用不了：" + why);
                }
            });
        }, "pair-verify").start();
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void startScan() {
        if (status != null) status.setText("正在监听局域网广播（8125）…");
        if (disc != null) disc.stop();
        disc = new Discovery();
        disc.start(this, (ip, port, ws, hostname) -> {
            Cfg c = Cfg.get();
            c.host = ip;
            c.httpPort = port;
            c.wsPort = ws;
            c.save();
            ipEt.setText(ip);
            // 机器名来自信标的 hostname 字段；老服务端没这个字段就只显示 IP
            status.setText("已发现电脑：" + (hostname.isEmpty() ? "" : hostname + "（") + ip + ":" + port
                    + (hostname.isEmpty() ? "" : "）"));
            scanBtn.setText("重新扫描局域网");
        });
    }

    private void doPair() {
        final String ip = ipEt.getText().toString().trim();
        final String code = codeEt.getText().toString().trim();
        if (ip.length() < 7) { status.setText("请先填电脑 IP"); return; }
        if (code.length() != 6) { status.setText("配对码是 6 位数字"); return; }
        Cfg c = Cfg.get();
        c.host = ip;
        c.save();
        status.setText("正在配对…");
        new Thread(() -> {
            String r = null;
            try {
                String body = "{\"code\":\"" + code + "\",\"name\":\"" + esc(c.deviceName) + "\"}";
                r = Net.httpPost("/api/pair", body, 6000);
            } catch (Exception e) {
                r = "0\n" + e.getMessage();
            }
            final String res = r;
            runOnUiThread(() -> {
                if (res != null && res.startsWith("200")) {
                    int i = res.indexOf("\"token\":\"");
                    if (i > 0) {
                        int j = res.indexOf('"', i + 9);
                        if (j > i) {
                            Cfg cc = Cfg.get();
                            cc.token = res.substring(i + 9, j);
                            cc.pairedAt = System.currentTimeMillis() / 1000;
                            cc.save();
                            status.setText("配对成功");
                            go();
                            return;
                        }
                    }
                    status.setText("配对返回异常：" + res);
                } else if (res != null && res.startsWith("403")) {
                    status.setText("配对码不对，请对照电脑托盘里的 6 位数");
                } else {
                    status.setText("连不上 " + ip + "，检查是否同一 Wi-Fi / 防火墙\n" + res);
                }
            });
        }, "pair").start();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "").replace("\"", "");
    }

    private void go() {
        if (disc != null) { disc.stop(); disc = null; }
        Net.get().setSink(null);
        Net.get().start();
        Svc.start(this);
        startActivity(new android.content.Intent(this, MainActivity.class));
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (disc != null) { disc.stop(); disc = null; }
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
