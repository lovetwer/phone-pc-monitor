package com.desk.monitorx;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * 串流专用 WebSocket 客户端：手写 RFC6455（照 Net.java 的握手/帧解析/掩码发送），
 * 路径 /stream，握手带 X-Pair-Token。二进制帧整条交给 Sink.onFrame（在读线程上回调，
 * 解码器就在这条线程上喂帧）。不做自动重连：断开只报状态，重连由 UI 层决定。
 */
public final class StreamClient {
    private static final String TAG = "MonitorX";

    public static final int ST_CONNECTING = 0;
    public static final int ST_CONNECTED = 1;
    public static final int ST_CLOSED = 2;
    public static final int ST_ERROR = 3;

    public interface Sink {
        /** 一条完整的 WS binary 消息（= 一个 H.264 access unit，含 18 字节帧头）。 */
        void onFrame(byte[] msg);
        void onState(int state, String why);
    }

    private final Sink sink;
    private final Object WRITE_LOCK = new Object();
    private volatile boolean running;
    private volatile Socket sock;
    private volatile OutputStream out;
    private Thread th;

    public StreamClient(Sink sink) {
        this.sink = sink;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        th = new Thread(this::pump, "stream-ws");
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

    /** 发文本帧（JSON 控制消息）。未连接时静默丢弃。 */
    public void sendText(String text) {
        OutputStream o = out;
        if (!running || o == null || text == null) return;
        try {
            writeFrame(o, 0x1, text.getBytes("UTF-8"));
        } catch (Exception e) {
            Log.w(TAG, "stream 发送失败: " + e.getMessage());
        }
    }

    private void closeQuietly() {
        Socket s = sock;
        sock = null;
        out = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void pump() {
        boolean connected = false;
        sink.onState(ST_CONNECTING, null);
        try {
            Cfg c = Cfg.get();
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(c.host, c.wsPort), 4000);
            s.setSoTimeout(45000);      // 服务端 20s 一次 ping，45s 没动静就是死了
            sock = s;
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream o = s.getOutputStream();
            out = o;

            byte[] rnd = new byte[16];
            new SecureRandom().nextBytes(rnd);
            String key = Base64.encodeToString(rnd, Base64.NO_WRAP);

            StringBuilder req = new StringBuilder();
            req.append("GET /stream HTTP/1.1\r\n");
            req.append("Host: ").append(c.host).append(':').append(c.wsPort).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            req.append("User-Agent: ").append(Net.UA).append("\r\n");
            if (c.paired()) req.append("X-Pair-Token: ").append(c.token).append("\r\n");
            req.append("\r\n");
            o.write(req.toString().getBytes("UTF-8"));
            o.flush();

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
                throw new IOException("握手被拒: " + head.split("\r\n")[0]);
            }
            connected = true;
            sink.onState(ST_CONNECTED, null);

            byte[] hdr = new byte[8];
            ByteArrayOutputStream msg = new ByteArrayOutputStream(65536);
            boolean fragBin = false;    // 正在拼的片段是不是 binary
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
                if (len > 16 * 1024 * 1024) throw new IOException("帧过大 " + len);
                byte[] payload = new byte[(int) len];
                if (len > 0 && !readFully(in, payload, (int) len)) throw new IOException("EOF");
                if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

                switch (op) {
                    case 0x2:   // binary：一帧视频
                        msg.reset();
                        msg.write(payload);
                        fragBin = true;
                        if (fin) { sink.onFrame(msg.toByteArray()); msg.reset(); fragBin = false; }
                        break;
                    case 0x0:   // continuation
                        msg.write(payload);
                        if (fin) {
                            if (fragBin) sink.onFrame(msg.toByteArray());
                            msg.reset();
                            fragBin = false;
                        }
                        break;
                    case 0x1:   // text：服务端不发控制文本，忽略
                        break;
                    case 0x8:   // close
                        throw new IOException("服务端关闭");
                    case 0x9:   // ping → pong（不回会被 Kestrel 20s 踢掉）
                        writeFrame(o, 0xA, payload);
                        break;
                    default:    // pong 等
                        break;
                }
            }
        } catch (Exception e) {
            if (running) {
                sink.onState(connected ? ST_CLOSED : ST_ERROR,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        } finally {
            closeQuietly();
        }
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

    private void writeFrame(OutputStream o, int op, byte[] payload) throws IOException {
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
            o.write(outb);
            o.flush();
        }
    }
}
