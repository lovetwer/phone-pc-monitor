package com.desk.monitorx;

/**
 * 串流协议的纯解析层（无 android 依赖，可跑纯 JVM 单测）。
 *
 * 帧格式（冻结协议）：一条 WS binary 消息 = 一个 H.264 access unit。
 * 帧头 18 字节小端：[0] u8=0x01；[1] u8 flags（0x01=关键帧，0x02=payload 开头带 SPS/PPS）；
 * [2..3] u16 宽；[4..5] u16 高；[6..9] u32 seq（从 0 单调递增）；
 * [10..17] i64 服务端采集 Unix 毫秒。payload = Annex-B H.264。
 */
public final class StreamProto {
    public static final int HEADER_LEN = 18;
    public static final int FLAG_KEY = 0x01;
    public static final int FLAG_SPS_PPS = 0x02;

    public static final int NAL_SLICE = 1;
    public static final int NAL_IDR = 5;
    public static final int NAL_SPS = 7;
    public static final int NAL_PPS = 8;

    /** 解析出的帧头；payloadOff 恒为 HEADER_LEN（payload 紧跟帧头）。 */
    public static final class Header {
        public int flags;
        public int width;
        public int height;
        public long seq;
        public long tsMs;
        public int payloadOff;
    }

    private StreamProto() { }

    public static boolean isKey(int flags) { return (flags & FLAG_KEY) != 0; }

    public static boolean hasSpsPps(int flags) { return (flags & FLAG_SPS_PPS) != 0; }

    /** 头不合法（太短 / 魔数不对）返回 null，调用方直接丢帧。 */
    public static Header parseHeader(byte[] msg) {
        if (msg == null || msg.length < HEADER_LEN) return null;
        if ((msg[0] & 0xFF) != 0x01) return null;
        Header h = new Header();
        h.flags = msg[1] & 0xFF;
        h.width = (msg[2] & 0xFF) | ((msg[3] & 0xFF) << 8);
        h.height = (msg[4] & 0xFF) | ((msg[5] & 0xFF) << 8);
        h.seq = (msg[6] & 0xFFL) | ((msg[7] & 0xFFL) << 8)
                | ((msg[8] & 0xFFL) << 16) | ((msg[9] & 0xFFL) << 24);
        long ts = 0;
        for (int i = 0; i < 8; i++) ts |= (msg[10 + i] & 0xFFL) << (8 * i);
        h.tsMs = ts;
        h.payloadOff = HEADER_LEN;
        return h;
    }

    /**
     * 扫 Annex-B 起始码（兼容 00 00 01 与 00 00 00 01）。
     * 返回每个 NAL 一条 int[3]：{nalType, startCodeOff, endExclusive}，
     * 其中 startCodeOff 是起始码首字节的偏移，endExclusive 是下一个起始码的
     * 起始位置（或 off+len）——所以 [startCodeOff, endExclusive) 就是含起始码的完整 NAL。
     */
    public static java.util.List<int[]> scanNals(byte[] b, int off, int len) {
        java.util.List<int[]> out = new java.util.ArrayList<>();
        if (b == null || off < 0 || len <= 0 || off + len > b.length) return out;
        int end = off + len;
        int startCodeOff = -1;   // 当前 NAL 起始码的位置
        int headerOff = -1;      // 当前 NAL 头字节（type 在低 5 位）的位置
        int i = off;
        while (i + 2 < end) {
            int scLen = 0;
            if (b[i] == 0 && b[i + 1] == 0) {
                if (b[i + 2] == 1) scLen = 3;
                else if (b[i + 2] == 0 && i + 3 < end && b[i + 3] == 1) scLen = 4;
            }
            if (scLen == 0) { i++; continue; }
            if (startCodeOff >= 0) {
                out.add(new int[]{b[headerOff] & 0x1F, startCodeOff, i});
            }
            startCodeOff = i;
            headerOff = i + scLen;
            if (headerOff >= end) { startCodeOff = -1; break; }
            i = headerOff + 1;
        }
        if (startCodeOff >= 0) {
            out.add(new int[]{b[headerOff] & 0x1F, startCodeOff, end});
        }
        return out;
    }

    /**
     * 从 Annex-B payload 里摘 SPS（类型 7）/ PPS（类型 8）的完整字节（含起始码，
     * MediaFormat 的 csd 就按含起始码给）。返回 {sps, pps}，缺哪个哪个为 null。
     */
    public static byte[][] extractSpsPps(byte[] payload) {
        if (payload == null) return new byte[][]{null, null};
        return extractSpsPps(payload, 0, payload.length);
    }

    public static byte[][] extractSpsPps(byte[] b, int off, int len) {
        byte[] sps = null, pps = null;
        for (int[] nal : scanNals(b, off, len)) {
            if (nal[0] == NAL_SPS && sps == null) sps = slice(b, nal[1], nal[2]);
            else if (nal[0] == NAL_PPS && pps == null) pps = slice(b, nal[1], nal[2]);
            if (sps != null && pps != null) break;
        }
        return new byte[][]{sps, pps};
    }

    private static byte[] slice(byte[] b, int from, int to) {
        byte[] r = new byte[to - from];
        System.arraycopy(b, from, r, 0, r.length);
        return r;
    }
}
