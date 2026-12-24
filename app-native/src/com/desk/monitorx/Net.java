package com.desk.monitorx;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.security.SecureRandom;

/**
 * 网络层：HTTP + 手写 WebSocket 客户端（不引 okhttp，包体只有 100KB 量级）。
 *
 * 为什么手写 WS：规格 §11 明确不做自定义二进制协议，服务端是标准 RFC6455，
 * 而 Kestrel 的 KeepAliveInterval=20s 会发 ping —— 不回 pong 会在 20 秒被踢。
 * 所以这个客户端必须实现 ping/pong，这是唯一的坑。
 */
public final class Net {
    private static final String TAG = "MonitorX";
    public static final String UA = "MonitorX/1.0 (Android; native)";

    public interface Sink {
        void onPacket(String json);        // 整包
        void onSpecPacket(String json);    // 轻帧
        void onLink(boolean up, String why);
    }

    private static Net I;
    public static synchronized Net get() { if (I == null) I = new Net(); return I; }

    private static final Object WRITE_LOCK = new Object();
    private volatile boolean running;
    private volatile Socket sock;
    private Thread th;
    private Sink sink;

    public synchronized void setSink(Sink s) { sink = s; }

    /** 只允许当前持有者清空回调：旧 Activity 的 onDestroy 晚于新 Activity 的 onResume 时，不能抹掉新实例的 sink。 */
    public synchronized void clearSink(Sink s) { if (sink == s) sink = null; }

    public synchronized void start() {
        if (running) return;
        running = true;
        th = new Thread(this::loop, "ws");
        th.setDaemon(true);
        th.start();
    }

    public synchronized void stop() {
        running = false;
        closeQuietly();
        if (th != null) th.interrupt();
        th = null;
    }

    public boolean up() { return sock != null && sock.isConnected() && !sock.isClosed(); }

    private void closeQuietly() {
        Socket s = sock;
        sock = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void loop() {
        int backoff = 800;
        boolean told = false;
        while (running) {
            Cfg c = Cfg.get();
            if (!c.hasServer()) {
                sleep(1500);
                continue;
            }
            try {
                connectAndPump(c);
                backoff = 800;
            } catch (Exception e) {
                if (told) Log.w(TAG, "ws 断开: " + e.getMessage());
                if (sink != null) sink.onLink(false, e.getMessage());
                told = true;
            } finally {
                closeQuietly();
            }
            if (!running) break;
            // WS 不通时每秒轮询一次兜底。兜底必须独立于重连退避：退避涨到 8 秒后
            // 再拿它当轮询节奏，面板的 6 秒无数据判据就会被切去待机钟，
            // 而防火墙拦掉的正是 WS 端口（8124）——公开分发后这是最常见的路径，不是异常路径。
            long until = System.currentTimeMillis() + backoff;
            while (running && System.currentTimeMillis() < until) {
                if (up()) break;
                pollOnce();
                sleep(1000);
            }
            backoff = Math.min(backoff * 2, 8000);
        }
    }

    /** 轮询兜底：WS 连不上（端口被防火墙拦）时面板不至于全空。 */
    private void pollOnce() {
        try {
            String s = httpGet("/api/stats", 4000);
            if (s != null && sink != null) {
                if (s.startsWith("{\"spec\"")) sink.onSpecPacket(s);
                else sink.onPacket(s);
                sink.onLink(true, "poll");
            } else if (s == null) {
                // 静默失败过一次就别再让人猜：WS 已经断了，轮询再不通就是彻底没数
                Log.w(TAG, "轮询兜底也失败：" + lastHttpErr);
            }
        } catch (Exception e) {
            Log.w(TAG, "轮询兜底异常：" + e.getMessage());
        }
    }

    // ── WebSocket ───────────────────────────────────────

    private void connectAndPump(Cfg c) throws Exception {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(c.host, c.wsPort), 4000);
        s.setSoTimeout(15000);      // 健康链路整包 1Hz、轻帧 12fps；15s 连 TCP 字节都没有就是链路死了
        sock = s;
        InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
        OutputStream out = s.getOutputStream();

        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        String key = Base64.encodeToString(rnd, Base64.NO_WRAP);

        StringBuilder req = new StringBuilder();
        req.append("GET / HTTP/1.1\r\n");
        req.append("Host: ").append(c.host).append(':').append(c.wsPort).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("User-Agent: ").append(UA).append("\r\n");
        if (c.paired()) req.append("X-Pair-Token: ").append(c.token).append("\r\n");
        req.append("\r\n");
        out.write(req.toString().getBytes("UTF-8"));
        out.flush();

        // 读响应头
        ByteArrayOutputStream hb = new ByteArrayOutputStream(512);
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) throw new IOException("握手 EOF");
            hb.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1
                    : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (hb.size() > 8192) throw new IOException("握手头过长");
        }
        String head = hb.toString("UTF-8");
        if (!head.startsWith("HTTP/1.1 101")) {
            String first = head.split("\r\n")[0];
            throw new IOException("握手被拒: " + first);
        }
        if (sink != null) sink.onLink(true, null);

        // 帧循环
        byte[] hdr = new byte[8];
        ByteArrayOutputStream msg = new ByteArrayOutputStream(4096);
        boolean frag = false;
        long lastFullAt = System.currentTimeMillis();
        while (running) {
            if (!readFully(in, hdr, 2)) throw new IOException("EOF");
            boolean fin = (hdr[0] & 0x80) != 0;
            int op = hdr[0] & 0x0F;
            boolean masked = (hdr[1] & 0x80) != 0;
            long len = hdr[1] & 0x7F;
            if (len == 126) {
                if (!readFully(in, hdr, 2)) throw new IOException("EOF");
                len = ((hdr[0] & 0xFF) << 8) | (hdr[1] & 0xFF);
            } else if (len == 127) {
                if (!readFully(in, hdr, 8)) throw new IOException("EOF");
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | (hdr[i] & 0xFF);
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                if (!readFully(in, mask, 4)) throw new IOException("EOF");
            }
            if (len > 4 * 1024 * 1024) throw new IOException("帧过大 " + len);
            byte[] payload = new byte[(int) len];
            if (len > 0 && !readFully(in, payload, (int) len)) throw new IOException("EOF");
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

            switch (op) {
                case 0x1:   // text
                    if (frag && msg.size() > 0) msg.write(payload);
                    else { msg.reset(); msg.write(payload); }
                    frag = !fin;
                    if (fin && dispatch(msg.toString("UTF-8"))) lastFullAt = System.currentTimeMillis();
                    break;
                case 0x0:   // continuation
                    msg.write(payload);
                    frag = !fin;
                    if (fin && dispatch(msg.toString("UTF-8"))) lastFullAt = System.currentTimeMillis();
                    break;
                case 0x8:   // close
                    throw new IOException("服务端关闭");
                case 0x9:   // ping → pong（不回会被 Kestrel 20s 踢掉）
                    writeFrame(out, 0xA, payload);
                    break;
                case 0xA:
                default:
                    break;
            }
            // 应用层活性判据：Kestrel 的 20s keepalive ping 会刷新 TCP 的 SoTimeout，光收到 ping/pong
            // 不代表整包还在推。整包 12s 没到就主动断开重连，交给重连循环 + HTTP 轮询兜底恢复。
            if (System.currentTimeMillis() - lastFullAt > 12000) {
                throw new IOException("整包 12s 未到，主动重连");
            }
        }
    }

    /** @return true 表示这是一包整包（已回调 onPacket），false 为轻帧或无效包。 */
    private boolean dispatch(String text) {
        if (sink == null || text.isEmpty()) return false;
        // 轻帧就是 {"spec":[...]}（WsHub.cs:121），整包里的 spec 是第 174 行的追加项，
        // 只有轻帧会以它开头。原来按 length<400 判：歌名短时整包会被当成轻帧丢掉。
        if (text.startsWith("{\"spec\"")) {
            sink.onSpecPacket(text);
            return false;
        }
        sink.onPacket(text);
        return true;
    }

    private static boolean readFully(InputStream in, byte[] buf, int n) throws IOException {
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    private static void writeFrame(OutputStream out, int op, byte[] payload) throws IOException {
        int n = payload == null ? 0 : payload.length;
        byte[] head;
        if (n < 126) {
            head = new byte[]{(byte) (0x80 | op), (byte) (0x80 | n)};
        } else if (n < 65536) {
            head = new byte[]{(byte) (0x80 | op), (byte) (0x80 | 126), (byte) (n >> 8), (byte) n};
        } else {
            head = new byte[10];
            head[0] = (byte) (0x80 | op);
            head[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) head[2 + i] = (byte) (n >> (56 - 8 * i));
        }
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        byte[] outb = new byte[head.length + 4 + n];
        System.arraycopy(head, 0, outb, 0, head.length);
        System.arraycopy(mask, 0, outb, head.length, 4);
        for (int i = 0; i < n; i++) outb[head.length + 4 + i] = (byte) (payload[i] ^ mask[i & 3]);
        synchronized (WRITE_LOCK) {
            out.write(outb);
            out.flush();
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    // ── HTTP ────────────────────────────────────────────

    /**
     * 最近一次 GET 失败的原因：非 200 时是 "404 xx"，抛异常时是异常名。成功置 null。
     * 以前 httpGet/httpBytes 遇到非 200 直接 return null，屏幕上就只剩一片空白，
     * 谁都分不清是没网、没配对，还是服务端 500。
     */
    public static volatile String lastHttpErr;

    public static String httpGet(String path, int timeoutMs) throws IOException {
        HttpURLConnection c = open(path, "GET", timeoutMs);
        try {
            int code = c.getResponseCode();
            if (code != 200) { fail(code, c); return null; }
            lastHttpErr = null;
            return readAll(c.getInputStream());
        } catch (IOException e) {
            fail(0, c);
            throw e;
        } finally {
            c.disconnect();
        }
    }

    public static byte[] httpBytes(String path, int timeoutMs) throws IOException {
        HttpURLConnection c = open(path, "GET", timeoutMs);
        try {
            int code = c.getResponseCode();
            if (code != 200) { fail(code, c); return null; }
            lastHttpErr = null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(65536);
            byte[] b = new byte[16384];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            return bo.toByteArray();
        } catch (IOException e) {
            fail(0, c);
            throw e;
        } finally {
            c.disconnect();
        }
    }

    /** 一帧 JPEG。返回 false 中止读流。 */
    public interface JpegSink {
        boolean onFrame(byte[] jpeg);
    }

    /**
     * MJPEG 串流（/api/winstream）：一条长连接持续收帧，按 JPEG 标记（FFD8..FFD9）
     * 切帧回调。比轮询少了每帧一次 HTTP 往返，窗口镜像的实时串流走这里。
     * 流断/出错抛 IOException，正常结束（sink 让停）返回。
     */
    private static final java.util.Timer STREAM_WD =
            new java.util.Timer("jpeg-wd", true);   // daemon：不阻止进程退出

    public static void httpJpegStream(String path, int idleTimeoutMs, JpegSink sink) throws IOException {
        HttpURLConnection c = open(path, "GET", idleTimeoutMs);
        final long[] lastFrame = { System.currentTimeMillis() };
        final boolean[] stopped = { false };
        final long stallMs = 7000;
        // 看门狗：TCP 上零星有字节也会重置 readTimeout，若拆帧器一直等不到完整帧会永远卡住。
        // 超过 7s 没出完整帧就主动 disconnect 掐断连接，让外层循环重连。
        java.util.TimerTask wd = new java.util.TimerTask() {
            @Override public void run() {
                synchronized (stopped) {
                    if (stopped[0]) return;
                    if (System.currentTimeMillis() - lastFrame[0] > stallMs) {
                        try { c.disconnect(); } catch (Exception ignored) { }
                    }
                }
            }
        };
        STREAM_WD.schedule(wd, 1500, 1500);
        try {
            int code = c.getResponseCode();
            if (code != 200) { fail(code, c); return; }
            lastHttpErr = null;
            lastFrame[0] = System.currentTimeMillis();
            InputStream in = new BufferedInputStream(c.getInputStream(), 65536);
            ByteArrayOutputStream frame = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[16384];
            boolean inFrame = false;
            int prev = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                for (int i = 0; i < r; i++) {
                    int b = buf[i] & 0xFF;
                    if (inFrame) {
                        frame.write(b);
                        if (prev == 0xFF && b == 0xD9) {          // EOI：一帧完
                            inFrame = false;
                            byte[] jpg = frame.toByteArray();
                            frame.reset();
                            lastFrame[0] = System.currentTimeMillis();
                            if (!sink.onFrame(jpg)) return;
                        } else if (frame.size() > 3 * 1024 * 1024) {
                            // 拆帧错位丢了 EOI 的兜底：单帧不可能超 3MB，丢弃重新找 SOI
                            inFrame = false;
                            frame.reset();
                        }
                    } else if (prev == 0xFF && b == 0xD8) {       // SOI：新帧起
                        frame.reset();
                        frame.write(0xFF);
                        frame.write(0xD8);
                        inFrame = true;
                    }
                    prev = b;
                }
            }
        } finally {
            synchronized (stopped) { stopped[0] = true; }
            wd.cancel();
            c.disconnect();
        }
    }

    /** 记一条人能看懂的失败原因（截断，别把整页 HTML 塞进状态栏）。 */
    private static void fail(int code, HttpURLConnection c) {
        String s;
        if (code == 0) {
            s = "连不上 " + Cfg.get().base();
        } else if (code == 401 || code == 403) {
            s = "401 配对令牌无效，需要重新配对";
        } else if (code == 404) {
            s = "404 服务端没有这个接口";
        } else {
            String m;
            try { m = c.getResponseMessage(); } catch (IOException e) { m = ""; }
            s = code + " " + m;
        }
        lastHttpErr = s.length() > 120 ? s.substring(0, 120) : s;
    }

    public static String httpPost(String path, String body, int timeoutMs) throws IOException {
        HttpURLConnection c = open(path, "POST", timeoutMs);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] b = body.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream o = c.getOutputStream();
            o.write(b);
            o.flush();
            o.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = in == null ? "" : readAll(in);
            return code + "\n" + s;
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String path, String method, int timeoutMs) throws IOException {
        Cfg cf = Cfg.get();
        URL u = new URL(cf.base() + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("User-Agent", UA);
        if (cf.paired()) c.setRequestProperty("X-Pair-Token", cf.token);
        c.setUseCaches(false);
        return c;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(8192);
        byte[] b = new byte[8192];
        int r;
        while ((r = in.read(b)) > 0) bo.write(b, 0, r);
        return bo.toString("UTF-8");
    }

    public static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }
}
