package com.desk.monitorx;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * 局域网自动发现（规格 §3.5）：服务端每 3 秒往 UDP 8125 广播
 * {"app":"monitorx","ip","port","ws_port","pairHint","hostname"}。
 *
 * 公开分发后没有 adb，`--es server` 传不进来 —— 这是唯一的免手输接入方式，
 * 手动输入 IP 只作兜底。
 *
 * 光监听最多要等 3 秒，而且不少 AP 会屏蔽定向广播，所以手机也主动问：
 * 起来先广播一次查询，头 12 秒每 2 秒再问一次。服务端 Program.cs:359 认
 * 「含 monitorx 且不含 "ip"」的包，回一帧同样的信标（单播，不受 AP 屏蔽影响）。
 */
public final class Discovery {
    private static final String TAG = "MonitorX";
    public static final int PORT = 8125;
    /** 查询包：不能带 "ip" 字段，否则服务端当成信标直接忽略（自激保护）。 */
    private static final byte[] QUERY = "{\"app\":\"monitorx\",\"q\":\"find\"}".getBytes();

    public interface Found { void onFound(String ip, int port, int wsPort, String hostname); }

    private volatile boolean running;
    private Thread th;
    private DatagramSocket sock;
    private WifiManager.MulticastLock lock;
    private Found cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public void start(Context ctx, Found f) {
        if (running) return;
        cb = f;
        running = true;
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("monitorx-disc");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (Exception ignored) { }
        th = new Thread(this::loop, "disc");
        th.setDaemon(true);
        th.start();
    }

    public void stop() {
        running = false;
        if (sock != null) try { sock.close(); } catch (Exception ignored) { }
        sock = null;
        if (lock != null && lock.isHeld()) try { lock.release(); } catch (Exception ignored) { }
        lock = null;
        if (th != null) th.interrupt();
        th = null;
    }

    private void loop() {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(PORT));
            s.setSoTimeout(4000);
            sock = s;
            byte[] buf = new byte[1024];
            long begun = System.currentTimeMillis(), lastAsk = 0;
            while (running) {
                // 头 12 秒每 2 秒主动问一次；之后靠服务端 3 秒一次的信标，不再占带宽
                if (lastAsk == 0 || (lastAsk - begun < 12000 && System.currentTimeMillis() - lastAsk >= 2000)) {
                    lastAsk = System.currentTimeMillis();
                    sendQuery(s);
                }
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    String txt = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    if (!txt.contains("monitorx")) continue;
                    JSONObject o = new JSONObject(txt);
                    final String ip = o.optString("ip", "");
                    final int port = o.optInt("port", 8123);
                    final int ws = o.optInt("ws_port", 8124);
                    final String host = o.optString("hostname", "");
                    if (ip.isEmpty()) continue;
                    if (cb != null) ui.post(() -> cb.onFound(ip, port, ws, host));
                } catch (java.net.SocketTimeoutException te) {
                    // 正常：没广播就继续等
                } catch (Exception e) {
                    if (running) Log.w(TAG, "discovery: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "discovery 启动失败: " + e.getMessage());
        }
    }

    /** 广播一次查询。失败不算事：监听还在，信标照样能收到。 */
    private void sendQuery(DatagramSocket s) {
        try {
            s.send(new DatagramPacket(QUERY, QUERY.length, new InetSocketAddress("255.255.255.255", PORT)));
        } catch (Exception e) {
            Log.w(TAG, "发现查询发不出去: " + e.getMessage());
        }
    }

    /** 供配对页做「同一网段直连」的兜底探测（不用广播，直接试常见网关段）。 */
    public static boolean probe(String ip, int port, int timeoutMs) {
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            s.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
