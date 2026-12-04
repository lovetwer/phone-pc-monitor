package com.desk.monitorx;

import java.util.List;

/** 纯 JVM 测试（无 Android 依赖）：javac 后直接 java 运行，失败抛 AssertionError。 */
public final class StreamProtoTest {
    public static void main(String[] args) {
        // 假码流：SPS（4 字节起始码）+ PPS（3 字节起始码）+ IDR（4 字节起始码）
        byte[] sps = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f, (byte) 0x95, (byte) 0xa8};
        byte[] pps = {0, 0, 1, 0x68, (byte) 0xce, 0x38, (byte) 0x80};
        byte[] idr = {0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x21, 0x00};
        byte[] payload = cat(sps, pps, idr);

        // 帧头：18 字节小端，flags=关键帧|SPS/PPS，1280×720，seq=42
        long ts = 1730000000123L;
        byte[] msg = new byte[StreamProto.HEADER_LEN + payload.length];
        msg[0] = 0x01;
        msg[1] = 0x03;
        put16(msg, 2, 1280);
        put16(msg, 4, 720);
        put32(msg, 6, 42);
        for (int i = 0; i < 8; i++) msg[10 + i] = (byte) (ts >> (8 * i));
        System.arraycopy(payload, 0, msg, StreamProto.HEADER_LEN, payload.length);

        StreamProto.Header h = StreamProto.parseHeader(msg);
        if (h == null) throw new AssertionError("parseHeader 返回 null");
        eq(0x03, h.flags);
        eq(1280, h.width);
        eq(720, h.height);
        eq(42, h.seq);
        eq(ts, h.tsMs);
        eq(StreamProto.HEADER_LEN, h.payloadOff);
        if (!StreamProto.isKey(h.flags)) throw new AssertionError("isKey 应为 true");
        if (StreamProto.isKey(0x02)) throw new AssertionError("isKey(0x02) 应为 false");
        if (!StreamProto.hasSpsPps(h.flags)) throw new AssertionError("hasSpsPps 应为 true");

        // 头不合法必须拒绝
        if (StreamProto.parseHeader(new byte[10]) != null) throw new AssertionError("短帧应返回 null");
        byte[] bad = msg.clone();
        bad[0] = 0x02;
        if (StreamProto.parseHeader(bad) != null) throw new AssertionError("魔数不对应返回 null");

        // NAL 扫描：3 个 NAL，类型 7/8/5，3/4 字节起始码都认
        List<int[]> nals = StreamProto.scanNals(payload, 0, payload.length);
        eq(3, nals.size());
        eq(7, nals.get(0)[0]);
        eq(8, nals.get(1)[0]);
        eq(5, nals.get(2)[0]);
        eq(0, nals.get(0)[1]);
        eq(sps.length, nals.get(1)[1]);                       // PPS 紧跟 SPS 之后
        eq(payload.length, nals.get(2)[2]);                   // 最后一个 NAL 到 payload 末尾

        // 从整条消息（含帧头偏移）摘 SPS/PPS，应与原文逐字节一致（含起始码）
        byte[][] pair = StreamProto.extractSpsPps(msg, h.payloadOff, payload.length);
        eqBytes(sps, pair[0]);
        eqBytes(pps, pair[1]);

        // 只有 IDR 的 payload 摘不出参数集
        byte[][] none = StreamProto.extractSpsPps(idr);
        if (none[0] != null || none[1] != null) throw new AssertionError("无 SPS/PPS 时应为 null");

        // 全 3 字节起始码也要认
        byte[] sps3 = {0, 0, 1, 0x67, 0x42};
        byte[] pps3 = {0, 0, 1, 0x68, (byte) 0xce};
        byte[][] p3 = StreamProto.extractSpsPps(cat(sps3, pps3));
        eqBytes(sps3, p3[0]);
        eqBytes(pps3, p3[1]);

        System.out.println("StreamProtoTest: all passed");
    }

    private static byte[] cat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] r = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, r, o, p.length);
            o += p.length;
        }
        return r;
    }

    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
    }

    private static void put32(byte[] b, int off, long v) {
        for (int i = 0; i < 4; i++) b[off + i] = (byte) (v >> (8 * i));
    }

    private static void eq(long want, long got) {
        if (want != got) throw new AssertionError("want " + want + " got " + got);
    }

    private static void eqBytes(byte[] want, byte[] got) {
        if (got == null || want.length != got.length) {
            throw new AssertionError("len want " + want.length + " got " + (got == null ? "null" : got.length));
        }
        for (int i = 0; i < want.length; i++) {
            if (want[i] != got[i]) throw new AssertionError("byte[" + i + "] want " + want[i] + " got " + got[i]);
        }
    }
}
