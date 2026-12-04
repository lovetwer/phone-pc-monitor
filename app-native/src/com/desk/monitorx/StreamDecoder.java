package com.desk.monitorx;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * H.264 硬解直通 Surface（MediaCodec "video/avc"）。
 *
 * offer() 在 WS 读线程上调用：解析帧头 → seq 连续性检查 → 必要时先配解码器 →
 * 喂输入缓冲 → drain 到 Surface 渲染。所有 MediaCodec 调用都锁在 lock 上并
 * try/catch：老机型（U20 / API 23）上 codec 抛异常是常态，宁可报错自停也不能崩 UI。
 */
public final class StreamDecoder {
    private static final String TAG = "MonitorX";

    public interface Sink {
        /** 解码器配好（或重配）后报告视频尺寸，UI 据此 letterbox。 */
        void onFormat(int w, int h);
        /** 需要服务端补一个关键帧（节流在解码器内部，1 次/秒）。 */
        void onNeedKeyFrame();
        /** state=3 出错，why 是人能看懂的原因；解码器已自停。 */
        void onState(int state, String why);
    }

    private final Sink sink;
    private final Object lock = new Object();

    private Surface surface;
    private MediaCodec codec;
    private boolean configured;
    private int cfgW, cfgH;          // 已配置的宽高
    private int lastW, lastH;        // 最近一帧的宽高（surface 重建后重配用）
    private byte[] sps, pps;         // 保留：surface 销毁重建后不用等下一组参数集

    private long expectSeq = -1;     // 下一帧期望的 seq；-1 = 还没锚点
    private boolean desync;          // 丢过帧：非关键帧一律丢，等关键帧重新入轨
    private long lastKfReq = 0;

    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    public StreamDecoder(Sink sink) {
        this.sink = sink;
    }

    /** surface 可用/销毁都走这里。销毁时释放 codec，但保留 SPS/PPS 以便快速重配。 */
    public void setSurface(Surface s) {
        synchronized (lock) {
            surface = s;
            if (s == null) {
                releaseCodec();
            } else if (!configured && sps != null && pps != null && lastW > 0 && lastH > 0) {
                try {
                    configure(lastW, lastH);
                } catch (Exception e) {
                    fail(e);
                }
            }
        }
    }

    /** 停解码并复位 seq 状态；保留 SPS/PPS 与 surface 引用，恢复时第一帧就能重配。 */
    public void stop() {
        synchronized (lock) {
            releaseCodec();
            expectSeq = -1;
            desync = false;
        }
    }

    /** 喂一帧（WS binary 消息原文，含 18 字节帧头）。在调用线程上完成解码与渲染。 */
    public void offer(byte[] msg) {
        synchronized (lock) {
            StreamProto.Header h = StreamProto.parseHeader(msg);
            if (h == null) return;
            lastW = h.width;
            lastH = h.height;
            boolean key = StreamProto.isKey(h.flags);

            // ── seq 连续性：跳变且本帧不是关键帧 → 入轨前一律丢 ──
            if (expectSeq >= 0 && h.seq != expectSeq && !key) {
                desync = true;
                requestKf();
                return;
            }
            if (desync && !key) {
                requestKf();
                return;
            }
            if (key) desync = false;
            expectSeq = h.seq + 1;

            int off = h.payloadOff;
            int len = msg.length - off;

            // ── 参数集：带 SPS/PPS 的帧先摘出来，变了就要重配 ──
            if (StreamProto.hasSpsPps(h.flags) || key) {
                byte[][] pair = StreamProto.extractSpsPps(msg, off, len);
                if (pair[0] != null && pair[1] != null
                        && (!Arrays.equals(pair[0], sps) || !Arrays.equals(pair[1], pps))) {
                    sps = pair[0];
                    pps = pair[1];
                    releaseCodec();          // 参数集变了，旧配置作废，等这次的关键帧重配
                }
            }

            // ── 未配置：齐了参数集 + 有 surface 才能配；配不上就只能等带 SPS 的关键帧 ──
            if (!configured) {
                if (sps == null || pps == null || surface == null || h.width <= 0 || h.height <= 0) {
                    if (!key) desync = true;
                    requestKf();
                    return;
                }
                try {
                    configure(h.width, h.height);
                } catch (Exception e) {
                    fail(e);
                    return;
                }
            } else if (h.width != cfgW || h.height != cfgH) {
                // 分辨率变了：必须等带 SPS 的关键帧重配，非关键帧先丢
                releaseCodec();
                if (sps == null || pps == null || surface == null) {
                    if (!key) desync = true;
                    requestKf();
                    return;
                }
                try {
                    configure(h.width, h.height);
                } catch (Exception e) {
                    fail(e);
                    return;
                }
            }

            // ── 喂帧 ──
            try {
                feed(msg, off, len, h.tsMs * 1000L, key);
                drain();
            } catch (Exception e) {
                fail(e);
            }
        }
    }

    private void feed(byte[] msg, int off, int len, long ptsUs, boolean key) {
        int idx = codec.dequeueInputBuffer(5000);
        if (idx < 0 && key) idx = codec.dequeueInputBuffer(20000);   // 关键帧值得再等一次
        if (idx < 0) {
            // 拿不到输入缓冲只能丢：非关键帧丢了后面全是花屏源头，按 desync 处理
            if (!key) desync = true;
            requestKf();
            return;
        }
        ByteBuffer buf = codec.getInputBuffer(idx);
        if (buf == null || len > buf.capacity()) {
            codec.queueInputBuffer(idx, 0, 0, 0, 0);
            if (!key) desync = true;
            requestKf();
            return;
        }
        buf.clear();
        buf.put(msg, off, len);
        codec.queueInputBuffer(idx, 0, len, ptsUs, 0);
    }

    private void drain() {
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, 5000);
            if (idx >= 0) {
                codec.releaseOutputBuffer(idx, true);   // 直通 Surface 渲染
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // 忽略即可：尺寸以帧头为准，onFormat 已在 configure 时报过
            } else {
                break;   // TRY_AGAIN_LATER 等：本轮 drain 到此为止
            }
        }
    }

    private void configure(int w, int h) throws Exception {
        releaseCodec();
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, w * h);
        MediaCodec c = MediaCodec.createDecoderByType("video/avc");
        try {
            c.configure(fmt, surface, null, 0);
            c.start();
        } catch (Exception e) {
            try { c.release(); } catch (Exception ignored) { }
            throw e;
        }
        codec = c;
        configured = true;
        cfgW = w;
        cfgH = h;
        sink.onFormat(w, h);
    }

    private void releaseCodec() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
            codec = null;
        }
        configured = false;
    }

    /** 请求关键帧，节流 1 次/秒（服务端补帧也要时间，连发只会挤占带宽）。 */
    private void requestKf() {
        long now = System.currentTimeMillis();
        if (now - lastKfReq < 1000) return;
        lastKfReq = now;
        sink.onNeedKeyFrame();
    }

    private void fail(Exception e) {
        String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        Log.w(TAG, "stream 解码出错: " + why);
        releaseCodec();
        expectSeq = -1;
        desync = false;
        sink.onState(StreamClient.ST_ERROR, "解码出错：" + why);
    }
}
