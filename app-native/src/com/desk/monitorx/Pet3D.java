package com.desk.monitorx;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.EGL14;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * 宠物真 3D 运行时渲染器（OpenGL ES 2.0 + glTF 2.0 / GLB 核心子集 + GPU 线性混合蒙皮）。
 *
 * 资产：assets/pet/glb/{xiaotuanzi,naituanmao,xiaojiyou}.glb
 * 坐标：glTF Y-up、脚底原点、高度 1.0；与 Pet.java 的 960×540 逻辑舞台对齐。
 * 零第三方库、零原生 so，API 23 直接可用；GL 初始化失败时上层自动回退 2D 精灵图。
 */
public final class Pet3D {
    private static final String[] PREFIX = {"xiaotuanzi", "naituanmao", "xiaojiyou"};
    public static final String[] ANIMS = {"idle", "feed", "jump", "open", "pat", "mail", "hot", "sleep", "wave",
            "play", "danceA", "danceB", "notify", "alarm"};

    // 宠物舞台在 960×540 逻辑坐标中的 3D 视图窗口（避开顶栏 y=419 与气泡小尾巴 x=697）
    public static final float VIEW_L = 494f, VIEW_T = 418f, VIEW_R = 690f, VIEW_B = 521f;
    public static final float FOOT_X = 598f, FOOT_Y = 505f, BODY_H = 72f;

    private static final int MAX_JOINTS = 20;

    // ── GLB 解析结果 ──
    private static final class Mesh {
        FloatBuffer pos, nor, uv, weights;
        IntBuffer idx;
        java.nio.ShortBuffer idxShort;
        ByteBuffer joints;               // UNSIGNED_BYTE VEC4，直接用 glVertexAttribPointer
        int posComp, norComp, uvComp, idxType, idxCount, vertCount;
        int tex = -1;
        float[] baseColor = {1f, 1f, 1f, 1f};
        boolean doubleSided;
        ByteBuffer interleaved;          // 52B/顶点交错缓冲（上传 VBO 用）
        int gpuVbo, gpuIbo;              // 0 = 未上传 / context 已重建
    }

    private static final class Channel {
        int node, path;                  // 0=translation 1=rotation 2=scale
        float[] times;                   // 秒
        float[] values;                  // 3 或 4 分量连续数组
        int comp;
    }

    private static final class Anim {
        String name;
        float duration;
        Channel[] channels;
    }

    private static final class Model {
        Mesh[] meshes;
        int[] jointNodes;
        float[][] ibm;                   // 行主序 4×4
        int[] nodeParent;
        float[] nodeT, nodeR, nodeS;     // 默认 TRS（节点局部）
        Anim[] anims;
        int texCount = 0;
        byte[][] imgBytes = new byte[0][];
        boolean ok;
    }

    private static Models sModels;
    private static final class Models {
        Model[] byType = new Model[3];
        boolean[] failed = new boolean[3];
    }

    private static Model model(Context ctx, int type) {
        if (type < 0 || type > 2) return null;
        if (sModels == null) sModels = new Models();
        if (sModels.byType[type] != null) return sModels.byType[type];
        if (sModels.failed[type]) return null;
        try {
            InputStream in = ctx.getApplicationContext().getAssets().open("pet/glb/" + PREFIX[type] + ".glb");
            byte[] raw = readAll(in);
            in.close();
            Model m = parseGlb(raw, ctx.getApplicationContext());
            m.ok = true;
            sModels.byType[type] = m;
            return m;
        } catch (Throwable t) {
            Log.e("Pet3D", "load " + PREFIX[type] + " failed", t);
            sModels.failed[type] = true;
            return null;
        }
    }

    /** 非阻塞：只返回已解析成功的模型是否可用（供主线程绘制路径判断回退）。 */
    public static boolean isLoaded(int type) {
        return sModels != null && type >= 0 && type < 3
                && sModels.byType[type] != null && sModels.byType[type].ok;
    }

    /** 后台预解析三只 GLB（每只约 6MB，主线程不阻塞），失败自动保留 2D。 */
    public static void prewarmAsync(Context ctx) {
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            for (int i = 0; i < 3; i++) model(app, i);
        }, "Pet3D-Prewarm");
        t.setDaemon(true);
        t.start();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ══ GLB 解析（仅核心子集，无扩展）══
    private static Model parseGlb(byte[] raw, Context ctx) throws Exception {
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt() != 0x46546C67) throw new Exception("not GLB");
        bb.getInt(); bb.getInt();        // version, length
        JSONObject j = null;
        byte[] bin = null;
        while (bb.remaining() >= 8) {
            int len = bb.getInt();
            int type = bb.getInt();
            if (type == 0x4E4F534A) {    // JSON
                j = new JSONObject(new String(raw, bb.position(), len, "UTF-8"));
                bb.position(bb.position() + len);
            } else if (type == 0x004E4942) { // BIN
                bin = new byte[len];
                bb.get(bin);
            } else bb.position(bb.position() + len);
        }
        if (j == null || bin == null) throw new Exception("missing chunk");
        Model m = new Model();
        JSONArray jv = j.getJSONArray("bufferViews");
        JSONArray ja = j.getJSONArray("accessors");

        // 贴图（内嵌 PNG，直接把字节切出来缓存，避免 GL 线程重复读 6MB GLB）
        JSONArray jimg = j.optJSONArray("images");
        if (jimg != null) {
            m.texCount = jimg.length();
            m.imgBytes = new byte[m.texCount][];
            for (int i = 0; i < m.texCount; i++) {
                JSONObject im = jimg.getJSONObject(i);
                if (!im.has("bufferView")) continue;
                JSONObject bv = jv.getJSONObject(im.getInt("bufferView"));
                int off = bv.optInt("byteOffset", 0), len = bv.getInt("byteLength");
                byte[] b = new byte[len];
                System.arraycopy(bin, off, b, 0, len);
                m.imgBytes[i] = b;
            }
        }
        // 材质
        JSONArray jmat = j.optJSONArray("materials");
        JSONArray jtex = j.optJSONArray("textures");

        // 网格
        JSONArray jmesh = j.getJSONArray("meshes");
        List<Mesh> meshes = new ArrayList<>();
        for (int i = 0; i < jmesh.length(); i++) {
            JSONArray prims = jmesh.getJSONObject(i).getJSONArray("primitives");
            for (int k = 0; k < prims.length(); k++) {
                JSONObject pr = prims.getJSONObject(k);
                JSONObject attrs = pr.getJSONObject("attributes");
                Mesh me = new Mesh();
                me.posComp = accComp(ja, attrs.getInt("POSITION"));
                me.norComp = attrs.has("NORMAL") ? accComp(ja, attrs.getInt("NORMAL")) : 0;
                me.uvComp = attrs.has("TEXCOORD_0") ? accComp(ja, attrs.getInt("TEXCOORD_0")) : 0;
                me.pos = accFloats(ja, jv, bin, attrs.getInt("POSITION"));
                me.nor = me.norComp > 0 ? accFloats(ja, jv, bin, attrs.getInt("NORMAL")) : null;
                me.uv = me.uvComp > 0 ? accFloats(ja, jv, bin, attrs.getInt("TEXCOORD_0")) : null;
                me.vertCount = ja.getJSONObject(attrs.getInt("POSITION")).getInt("count");
                me.joints = attrs.has("JOINTS_0") ? accBytes(ja, jv, bin, attrs.getInt("JOINTS_0")) : null;
                me.weights = attrs.has("WEIGHTS_0") ? accFloats(ja, jv, bin, attrs.getInt("WEIGHTS_0")) : null;
                if (pr.has("indices")) {
                    int ai = pr.getInt("indices");
                    me.idxType = ja.getJSONObject(ai).getInt("componentType") == 5123
                            ? GLES20.GL_UNSIGNED_SHORT : GLES20.GL_UNSIGNED_INT;
                    me.idxCount = ja.getJSONObject(ai).getInt("count");
                    me.idx = accIdx(ja, jv, bin, ai);
                } else {
                    me.idxType = GLES20.GL_UNSIGNED_INT;
                    me.idxCount = me.vertCount;
                    int[] ids = new int[me.vertCount];
                    for (int x = 0; x < ids.length; x++) ids[x] = x;
                    me.idx = IntBuffer.wrap(ids);
                }
                if (pr.has("material")) {
                    JSONObject mat = jmat.getJSONObject(pr.getInt("material"));
                    me.doubleSided = mat.optBoolean("doubleSided", false);
                    JSONObject pbr = mat.optJSONObject("pbrMetallicRoughness");
                    if (pbr != null) {
                        JSONArray bc = pbr.optJSONArray("baseColorFactor");
                        if (bc != null) {
                            me.baseColor = new float[4];
                            for (int c = 0; c < 4 && c < bc.length(); c++) me.baseColor[c] = (float) bc.optDouble(c, 1);
                        }
                        JSONObject bct = pbr.optJSONObject("baseColorTexture");
                        if (bct != null) me.tex = jtex.getJSONObject(bct.getInt("index")).getInt("source");
                    }
                }
                packInterleaved(me);
                meshes.add(me);
            }
        }
        m.meshes = meshes.toArray(new Mesh[0]);

        // 节点层级与默认 TRS
        JSONArray jnodes = j.optJSONArray("nodes");
        int nn = jnodes.length();
        m.nodeParent = new int[nn];
        java.util.Arrays.fill(m.nodeParent, -1);   // 必须先统一初始化再填 children，否则 i=1 会覆盖 root 在 i=0 写入的父指针
        m.nodeT = new float[nn * 3]; m.nodeR = new float[nn * 4]; m.nodeS = new float[nn * 3];
        for (int i = 0; i < nn; i++) {
            m.nodeT[i * 3] = 0; m.nodeT[i * 3 + 1] = 0; m.nodeT[i * 3 + 2] = 0;
            m.nodeR[i * 4 + 3] = 1;
            m.nodeS[i * 3] = 1; m.nodeS[i * 3 + 1] = 1; m.nodeS[i * 3 + 2] = 1;
            JSONObject n = jnodes.getJSONObject(i);
            readVec(n.optJSONArray("translation"), m.nodeT, i * 3, 3);
            readVec(n.optJSONArray("rotation"), m.nodeR, i * 4, 4);
            readVec(n.optJSONArray("scale"), m.nodeS, i * 3, 3);
            JSONArray ch = n.optJSONArray("children");
            if (ch != null) for (int c = 0; c < ch.length(); c++) m.nodeParent[ch.getInt(c)] = i;
        }

        // Skin + inverseBindMatrices
        JSONObject skin = j.getJSONArray("skins").getJSONObject(0);
        JSONArray jjoints = skin.getJSONArray("joints");
        m.jointNodes = new int[jjoints.length()];
        for (int i = 0; i < m.jointNodes.length; i++) m.jointNodes[i] = jjoints.getInt(i);
        if (skin.has("inverseBindMatrices")) {
            FloatBuffer ib = accFloats(ja, jv, bin, skin.getInt("inverseBindMatrices"));
            m.ibm = new float[m.jointNodes.length][16];
            for (int k = 0; k < m.ibm.length; k++) {
                float[] g = new float[16];
                ib.get(g);
                m.ibm[k] = gltfToRow(g);      // 列主序 → 行主序
            }
        } else {
            m.ibm = new float[m.jointNodes.length][16];
            for (int k = 0; k < m.ibm.length; k++) m.ibm[k] = ident();
        }

        // 动画
        JSONArray janim = j.optJSONArray("animations");
        List<Anim> anims = new ArrayList<>();
        if (janim != null) for (int i = 0; i < janim.length(); i++) {
            JSONObject ao = janim.getJSONObject(i);
            JSONArray chans = ao.getJSONArray("channels");
            JSONArray samps = ao.getJSONArray("samplers");
            Channel[] cs = new Channel[chans.length()];
            float dur = 0f;
            for (int k = 0; k < cs.length; k++) {
                JSONObject ch = chans.getJSONObject(k);
                JSONObject sa = samps.getJSONObject(ch.getInt("sampler"));
                Channel c = new Channel();
                c.node = ch.getJSONObject("target").getInt("node");
                String p = ch.getJSONObject("target").getString("path");
                c.path = p.equals("translation") ? 0 : (p.equals("rotation") ? 1 : 2);
                c.comp = p.equals("rotation") ? 4 : 3;
                FloatBuffer tin = accFloats(ja, jv, bin, sa.getInt("input"));
                FloatBuffer vout = accFloats(ja, jv, bin, sa.getInt("output"));
                c.times = new float[tin.remaining()]; tin.get(c.times);
                c.values = new float[vout.remaining()]; vout.get(c.values);
                if (c.times.length > 0) dur = Math.max(dur, c.times[c.times.length - 1]);
                cs[k] = c;
            }
            Anim a = new Anim(); a.name = ao.getString("name"); a.duration = dur; a.channels = cs;
            anims.add(a);
        }
        m.anims = anims.toArray(new Anim[0]);
        return m;
    }

    /** 打包为 64B/顶点交错缓冲：pos(0) + nor(12) + uv(24) + weights(32) + jointsFloat(48)。 */
    private static void packInterleaved(Mesh me) {
        int vc = me.vertCount, stride = 64;
        ByteBuffer out = ByteBuffer.allocateDirect(vc * stride).order(ByteOrder.nativeOrder());
        float[] p = new float[vc * 3], n = me.nor != null ? new float[vc * 3] : null,
                uv = me.uv != null ? new float[vc * 2] : null, w = me.weights != null ? new float[vc * 4] : null;
        if (me.pos != null) { me.pos.position(0); me.pos.get(p); }
        if (n != null) { me.nor.position(0); me.nor.get(n); }
        if (uv != null) { me.uv.position(0); me.uv.get(uv); }
        if (w != null) { me.weights.position(0); me.weights.get(w); }
        byte[] jbuf = new byte[vc * 4];
        if (me.joints != null) { me.joints.position(0); me.joints.get(jbuf); }
        for (int i = 0; i < vc; i++) {
            out.putFloat(p[i * 3]).putFloat(p[i * 3 + 1]).putFloat(p[i * 3 + 2]);
            if (n != null) out.putFloat(n[i * 3]).putFloat(n[i * 3 + 1]).putFloat(n[i * 3 + 2]);
            else out.putFloat(0f).putFloat(1f).putFloat(0f);
            if (uv != null) out.putFloat(uv[i * 2]).putFloat(uv[i * 2 + 1]);
            else out.putFloat(0f).putFloat(0f);
            if (w != null) out.putFloat(w[i * 4]).putFloat(w[i * 4 + 1]).putFloat(w[i * 4 + 2]).putFloat(w[i * 4 + 3]);
            else out.putFloat(1f).putFloat(0f).putFloat(0f).putFloat(0f);
            for (int k = 0; k < 4; k++) out.putFloat(me.joints != null ? (jbuf[i * 4 + k] & 0xFF) : (k == 0 ? 1f : 0f));
        }
        out.position(0);
        me.interleaved = out;
    }

    private static int accComp(JSONArray ja, int i) throws Exception {
        return ja.getJSONObject(i).getString("type").equals("VEC3") ? 3 : 2;
    }

    private static int compBytes(int ct) {
        return (ct == 5120 || ct == 5121) ? 1 : ((ct == 5122 || ct == 5123) ? 2 : 4);
    }

    private static ByteBuffer slice(JSONArray jv, JSONArray ja, byte[] bin, int ai) throws Exception {
        JSONObject a = ja.getJSONObject(ai);
        JSONObject bv = jv.getJSONObject(a.getInt("bufferView"));
        int off = bv.optInt("byteOffset", 0) + a.optInt("byteOffset", 0);
        int ct = a.getInt("componentType");
        int cb = compBytes(ct);
        int comp = a.getString("type").equals("SCALAR") ? 1 : (a.getString("type").equals("VEC2") ? 2
                : (a.getString("type").equals("VEC3") ? 3 : (a.getString("type").equals("VEC4") ? 4 : 16)));
        int elemBytes = cb * comp;
        int stride = bv.optInt("byteStride", elemBytes);
        int count = a.getInt("count");
        int need = count > 0 ? (count - 1) * stride + elemBytes : 0;
        ByteBuffer out = ByteBuffer.allocateDirect(need > 0 ? need : 4).order(ByteOrder.nativeOrder());
        if (stride == elemBytes) {
            if (need > 0) out.put(bin, off, need);
        } else {
            for (int i = 0; i < count; i++) out.put(bin, off + i * stride, elemBytes);
        }
        out.position(0);
        return out;
    }

    private static FloatBuffer accFloats(JSONArray ja0, JSONArray jv0, byte[] bin, int ai) throws Exception {
        ByteBuffer b = slice(jv0, ja0, bin, ai);
        return b.asFloatBuffer();
    }

    private static ByteBuffer accBytes(JSONArray ja0, JSONArray jv0, byte[] bin, int ai) throws Exception {
        return slice(jv0, ja0, bin, ai);   // slice 已返回 nativeOrder 的 direct ByteBuffer
    }

    private static IntBuffer accIdx(JSONArray ja0, JSONArray jv0, byte[] bin, int ai) throws Exception {
        JSONObject a = ja0.getJSONObject(ai);
        int ct = a.getInt("componentType");
        ByteBuffer b = slice(jv0, ja0, bin, ai);
        int n = a.getInt("count");
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = ct == 5121 ? (b.get(i) & 0xFF) : (ct == 5123 ? (b.getShort(i * 2) & 0xFFFF) : b.getInt(i * 4));
        }
        IntBuffer ib = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        ib.put(out, 0, n).position(0);
        return ib;
    }

    private static void readVec(JSONArray src, float[] dst, int off, int n) {
        if (src == null) return;
        for (int i = 0; i < n && i < src.length(); i++) dst[off + i] = (float) src.optDouble(i, 0);
    }

    // ══ 矩阵（内部行主序 float[16]，列向量 v' = M*v）══
    private static float[] ident() {
        float[] m = new float[16]; m[0] = m[5] = m[10] = m[15] = 1f; return m;
    }
    private static float[] mul(float[] a, float[] b) {
        float[] o = new float[16];
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) {
            float s = 0;
            for (int k = 0; k < 4; k++) s += a[r * 4 + k] * b[k * 4 + c];
            o[r * 4 + c] = s;
        }
        return o;
    }
    private static float[] trs(float[] t, float[] q, float[] s) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float[] m = new float[16];
        m[0] = (1 - 2 * (y * y + z * z)) * s[0];
        m[1] = (2 * (x * y + z * w)) * s[0];
        m[2] = (2 * (x * z - y * w)) * s[0];
        m[4] = (2 * (x * y - z * w)) * s[1];
        m[5] = (1 - 2 * (x * x + z * z)) * s[1];
        m[6] = (2 * (y * z + x * w)) * s[1];
        m[8] = (2 * (x * z + y * w)) * s[2];
        m[9] = (2 * (y * z - x * w)) * s[2];
        m[10] = (1 - 2 * (x * x + y * y)) * s[2];
        m[3] = t[0]; m[7] = t[1]; m[11] = t[2]; m[15] = 1f;
        return m;
    }
    private static float[] gltfToRow(float[] g) {
        float[] m = new float[16];
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) m[r * 4 + c] = g[c * 4 + r];
        return m;
    }
    private static float[] toGL(float[] row) {
        float[] g = new float[16];
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) g[c * 4 + r] = row[r * 4 + c];
        return g;
    }

    // ══ 动画采样 → 13 个骨骼蒙皮矩阵（列主序，供 GPU uniform）══
    private static float[] skinMatrices(Model m, String act, long nowMs) {
        Anim anim = null;
        for (Anim a : m.anims) if (a.name.equals(act)) { anim = a; break; }
        if (anim == null && m.anims.length > 0) anim = m.anims[0];
        float t = anim == null || anim.duration <= 0 ? 0f : ((nowMs / 1000f) % anim.duration);
        float[] tt = new float[m.nodeT.length];
        float[] rr = new float[m.nodeR.length];
        float[] ss = new float[m.nodeS.length];
        System.arraycopy(m.nodeT, 0, tt, 0, tt.length);
        System.arraycopy(m.nodeR, 0, rr, 0, rr.length);
        System.arraycopy(m.nodeS, 0, ss, 0, ss.length);
        if (anim != null) for (Channel c : anim.channels) {
            if (c.times.length == 0 || c.node >= tt.length) continue;
            int i = 0;
            while (i + 1 < c.times.length && c.times[i + 1] <= t) i++;
            float u = 0f;
            if (i + 1 < c.times.length) {
                float span = c.times[i + 1] - c.times[i];
                if (span > 1e-6f) u = (t - c.times[i]) / span;
            }
            int off = c.node * c.comp;
            int o0 = i * c.comp, o1 = Math.min(i + 1, c.times.length - 1) * c.comp;
            float flip = 1f;
            if (c.path == 1) {
                // 四元数取最短弧：相邻关键帧可能落在相反半球（q 与 -q），直接线性插值会穿过零向量
                float d = c.values[o0] * c.values[o1] + c.values[o0 + 1] * c.values[o1 + 1]
                        + c.values[o0 + 2] * c.values[o1 + 2] + c.values[o0 + 3] * c.values[o1 + 3];
                if (d < 0f) flip = -1f;
            }
            for (int k = 0; k < c.comp; k++) {
                float v0 = c.values[o0 + k];
                float v1 = flip * c.values[o1 + k];
                float v = v0 + (v1 - v0) * u;
                if (c.path == 0) tt[off + k] = v;
                else if (c.path == 2) ss[off + k] = v;
                else rr[off + k] = v;
            }
            if (c.path == 1) {   // 四元数归一化
                int q = c.node * 4;
                float len = (float) Math.sqrt(rr[q] * rr[q] + rr[q + 1] * rr[q + 1]
                        + rr[q + 2] * rr[q + 2] + rr[q + 3] * rr[q + 3]);
                if (len > 1e-6f) for (int k = 0; k < 4; k++) rr[q + k] /= len;
            }
        }
        int n = m.nodeT.length / 3;
        float[][] global = new float[n][];
        boolean[] visiting = new boolean[n];
        for (int i = 0; i < n; i++) {
            nodeGlobal(m, i, tt, rr, ss, global, visiting);
        }
        float[] out = new float[MAX_JOINTS * 16];
        for (int k = 0; k < MAX_JOINTS; k++) {
            if (k < m.jointNodes.length && m.jointNodes[k] < global.length) {
                System.arraycopy(toGL(mul(global[m.jointNodes[k]], m.ibm[k])), 0, out, k * 16, 16);
            } else {
                System.arraycopy(toGL(ident()), 0, out, k * 16, 16);
            }
        }
        return out;
    }

    private static float[] nodeGlobal(Model m, int i, float[] tt, float[] rr, float[] ss,
                                      float[][] global, boolean[] visiting) {
        if (global[i] != null) return global[i];
        float[] local = trs(new float[]{tt[i * 3], tt[i * 3 + 1], tt[i * 3 + 2]},
                new float[]{rr[i * 4], rr[i * 4 + 1], rr[i * 4 + 2], rr[i * 4 + 3]},
                new float[]{ss[i * 3], ss[i * 3 + 1], ss[i * 3 + 2]});
        int p = m.nodeParent[i];
        if (p >= 0 && p != i && !visiting[i]) {
            visiting[i] = true;
            float[] pg = nodeGlobal(m, p, tt, rr, ss, global, visiting);
            visiting[i] = false;
            global[i] = mul(pg, local);
        } else {
            global[i] = local;
        }
        return global[i];
    }

    // ══ Shader ══
    // 兼容写法：uJoints 只用循环常量下标访问，兼容严格遵循 GLSL ES 1.00 附录 A 的 Mali 驱动
    private static final String VS =
            "uniform mat4 uMVP;" +
            "uniform mat4 uJoints[" + MAX_JOINTS + "];" +
            "attribute vec3 aPos;" +
            "attribute vec3 aNor;" +
            "attribute vec2 aUV;" +
            "attribute vec4 aJoint;" +
            "attribute vec4 aWeight;" +
            "varying vec2 vUV;" +
            "varying vec3 vNor;" +
            "void main(){" +
            "  vec4 p = vec4(0.0); vec3 n = vec3(0.0);" +
            "  float wsum = max(aWeight.x+aWeight.y+aWeight.z+aWeight.w, 0.0001);" +
            "  for(int j=0;j<" + MAX_JOINTS + ";j++){" +
            "    float jf = float(j);" +
            "    if(aWeight.x>0.0 && abs(aJoint.x-jf)<0.5){ p+=uJoints[j]*vec4(aPos,1.0)*aWeight.x; n+=(uJoints[j]*vec4(aNor,0.0)).xyz*aWeight.x; }" +
            "    if(aWeight.y>0.0 && abs(aJoint.y-jf)<0.5){ p+=uJoints[j]*vec4(aPos,1.0)*aWeight.y; n+=(uJoints[j]*vec4(aNor,0.0)).xyz*aWeight.y; }" +
            "    if(aWeight.z>0.0 && abs(aJoint.z-jf)<0.5){ p+=uJoints[j]*vec4(aPos,1.0)*aWeight.z; n+=(uJoints[j]*vec4(aNor,0.0)).xyz*aWeight.z; }" +
            "    if(aWeight.w>0.0 && abs(aJoint.w-jf)<0.5){ p+=uJoints[j]*vec4(aPos,1.0)*aWeight.w; n+=(uJoints[j]*vec4(aNor,0.0)).xyz*aWeight.w; }" +
            "  }" +
            "  p/=wsum; n/=wsum;" +
            "  vNor = normalize(n); vUV = aUV;" +
            "  gl_Position = uMVP * p;" +
            "}";

    private static final String FS =
            "precision mediump float;" +
            "uniform sampler2D uTex;" +
            "uniform vec4 uBase;" +
            "uniform int uHasTex;" +
            "varying vec2 vUV;" +
            "varying vec3 vNor;" +
            "void main(){" +
            "  vec4 c = uBase * (uHasTex==1 ? texture2D(uTex, vUV) : vec4(1.0));" +
            "  vec3 L = normalize(vec3(-0.35, 0.65, 0.75));" +
            "  float d = max(dot(normalize(vNor), L), 0.0);" +
            "  float shade = 0.48 + 0.52 * d;" +
            "  gl_FragColor = vec4(c.rgb * shade, 1.0);" +
            "}";

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1], len = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        GLES20.glGetShaderiv(s, GLES20.GL_INFO_LOG_LENGTH, len, 0);
        String log = GLES20.glGetShaderInfoLog(s);
        if (ok[0] == 0) {
            Log.e("Pet3D", "shader compile FAIL type=" + type + " len=" + len[0] + " log=" + log
                    + " err=0x" + Integer.toHexString(GLES20.glGetError()));
        }
        return s;
    }

    private static int link(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) { Log.e("Pet3D", "program link FAIL: " + GLES20.glGetProgramInfoLog(p)); return 0; }
        return p;
    }

    /** TextureView（普通硬件纹理，不建独立窗口，规避 Flyme 顶层透明 SurfaceView 导致的 HWUI/过渡层异常）。 */
    public static final class View extends android.view.TextureView implements android.view.TextureView.SurfaceTextureListener {
        private final Context ctx;
        private final Render rend = new Render();
        private volatile float pxScale = 1f;
        private volatile int curType = -1;
        private volatile String curAct = "idle";
        private volatile long actSince = 0;
        private volatile float tilt = 0f;
        private volatile float grow = 1f;

        private android.os.HandlerThread glThread;
        private android.os.Handler glHandler;
        private android.opengl.EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        private android.opengl.EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        private android.opengl.EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        private android.view.Surface eglSurfaceView;
        private volatile boolean eglReady = false;
        private volatile boolean paused = false;
        private volatile boolean stopped = false;
        private boolean dbgPixLogged = false;

        public View(Context c) {
            super(c);
            ctx = c.getApplicationContext();
            setOpaque(false);               // 透明背景，透出下方 Stage 的地毯与 UI
            setSurfaceTextureListener(this);
        }

        public void layoutIn(float ox, float oy, float sc) {
            pxScale = sc;
            android.view.ViewGroup.LayoutParams raw = getLayoutParams();
            android.widget.FrameLayout.LayoutParams lp = raw instanceof android.widget.FrameLayout.LayoutParams
                    ? (android.widget.FrameLayout.LayoutParams) raw : new android.widget.FrameLayout.LayoutParams(1, 1);
            lp.width = Math.round((VIEW_R - VIEW_L) * sc);
            lp.height = Math.round((VIEW_B - VIEW_T) * sc);
            lp.leftMargin = Math.round(ox + VIEW_L * sc);
            lp.topMargin = Math.round(oy + VIEW_T * sc);
            setLayoutParams(lp);
        }

        public void update(int type, String act, float tiltDeg, float growScale) {
            if (act == null) act = "idle";
            if (type != curType || !act.equals(curAct)) { curAct = act; actSince = SystemClock.uptimeMillis(); curType = type; }
            tilt = tiltDeg;
            grow = growScale > 0.2f ? growScale : 1f;
        }

        public void resumeGL() { paused = false; kick(); }
        public void pauseGL() { paused = true; }

        public void shutdown() {
            stopped = true;
            android.os.Handler h = glHandler;
            final android.os.HandlerThread t = glThread;
            if (h != null) h.post(() -> { destroyEgl(); if (t != null) t.quitSafely(); });
        }

        @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture surface, int width, int height) {
            if (glThread == null) {
                glThread = new android.os.HandlerThread("Pet3D-GL");
                glThread.start();
                glHandler = new android.os.Handler(glThread.getLooper());
            }
            // EGL 窗口 Surface 的帧缓冲尺寸取自 SurfaceTexture 的默认缓冲尺寸，
            // 必须在建 EGLSurface 之前按控件大小设好，否则会一直按初始 1×1 出图（全透明）。
            if (width > 0 && height > 0) surface.setDefaultBufferSize(width, height);
            glHandler.post(() -> initEgl(surface, width, height));
        }

        @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture surface, int width, int height) {
            if (glHandler != null) glHandler.post(() -> {
                // 尺寸变化后 EGLSurface 的缓冲不会自动跟随，需按新尺寸重建并重设视口
                if (width > 0 && height > 0) surface.setDefaultBufferSize(width, height);
                dbgPixLogged = false;
                initEgl(surface, width, height);
            });
        }

        @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture surface) {
            android.os.Handler h = glHandler;
            if (h != null) h.post(this::destroyEgl);
            return true;
        }

        @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture surface) {}

        private void initEgl(android.graphics.SurfaceTexture st, int w, int h) {
            if (stopped) return;
            destroyEgl();
            try {
                eglSurfaceView = new android.view.Surface(st);
                android.opengl.EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return;
                int[] spec = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_DEPTH_SIZE, 16, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
                android.opengl.EGLConfig[] cfgs = new android.opengl.EGLConfig[1];
                int[] num = new int[1];
                if (!EGL14.eglChooseConfig(dpy, spec, 0, cfgs, 0, 1, num, 0) || num[0] == 0) {
                    Log.e("Pet3D", "eglChooseConfig failed"); return;
                }
                android.opengl.EGLContext ctxGl = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                if (ctxGl == EGL14.EGL_NO_CONTEXT) { Log.e("Pet3D", "eglCreateContext failed"); return; }
                int[] sattr = {EGL14.EGL_RENDER_BUFFER, EGL14.EGL_BACK_BUFFER, EGL14.EGL_NONE};
                android.opengl.EGLSurface surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], eglSurfaceView, sattr, 0);
                if (surf == EGL14.EGL_NO_SURFACE) { Log.e("Pet3D", "eglCreateWindowSurface failed"); return; }
                EGL14.eglMakeCurrent(dpy, surf, surf, ctxGl);
                eglDisplay = dpy; eglContext = ctxGl; eglSurface = surf;
                eglReady = true;
                rend.viewW = w; rend.viewH = h;
                rend.onSurfaceCreated(null, null);
                rend.onSurfaceChanged(null, w, h);
                kick();
            } catch (Throwable t) {
                Log.e("Pet3D", "initEgl failed", t);
                destroyEgl();
            }
        }

        private void destroyEgl() {
            eglReady = false;
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE;
            if (eglSurfaceView != null) { eglSurfaceView.release(); eglSurfaceView = null; }
        }

        private final Runnable drawTask = new Runnable() {
            @Override public void run() {
                if (stopped || paused || !eglReady || glHandler == null || getVisibility() != VISIBLE) return;
                try {
                    rend.viewW = getWidth(); rend.viewH = getHeight();
                    if (rend.viewW > 0 && rend.viewH > 0) {
                        rend.onDrawFrame(null);
                        if (!dbgPixLogged) {
                            dbgPixLogged = true;
                            java.nio.ByteBuffer px = java.nio.ByteBuffer.allocateDirect(4 * 64);
                            px.order(java.nio.ByteOrder.nativeOrder());
                            int cx = Math.max(0, rend.viewW / 2 - 4), cy = Math.max(0, rend.viewH / 2 - 4);
                            GLES20.glReadPixels(cx, cy, 8, 8, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
                            int nonZero = 0;
                            for (int i = 3; i < 4 * 64; i += 4) if (px.get(i) != 0) nonZero++;
                            Log.i("Pet3D", "diag view=" + getWidth() + "x" + getHeight() + " rend=" + rend.viewW + "x" + rend.viewH
                                    + " curType=" + curType + " prog=" + rend.prog + " nonZeroAlphaPx=" + nonZero
                                    + "/64 glErr=0x" + Integer.toHexString(GLES20.glGetError()));
                        }
                        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
                    }
                } catch (Throwable t) { Log.e("Pet3D", "drawTask", t); }
                if (!stopped && !paused) glHandler.postDelayed(this, 33);
            }
        };

        private void kick() {
            android.os.Handler h = glHandler;
            if (h == null || stopped || paused) return;
            h.removeCallbacks(drawTask);
            h.post(drawTask);
        }

        private final class Render implements GLSurfaceView.Renderer {
            int prog, aPos, aNor, aUV, aJoint, aWeight, uMVP, uJoints, uTex, uBase, uHasTex;
            final int[] textures = new int[8];
            final boolean[] texUp = new boolean[8];
            Model loaded;
            int viewW = 0, viewH = 0;
            boolean dbgLogged = false;
            final float[] mvp = new float[16];

            @Override public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
                GLES20.glClearColor(0f, 0f, 0f, 0f);
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                GLES20.glEnable(GLES20.GL_BLEND);
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                GLES20.glDisable(GLES20.GL_CULL_FACE);
                prog = link(VS, FS);
                aPos = GLES20.glGetAttribLocation(prog, "aPos");
                aNor = GLES20.glGetAttribLocation(prog, "aNor");
                aUV = GLES20.glGetAttribLocation(prog, "aUV");
                aJoint = GLES20.glGetAttribLocation(prog, "aJoint");
                aWeight = GLES20.glGetAttribLocation(prog, "aWeight");
                uMVP = GLES20.glGetUniformLocation(prog, "uMVP");
                uJoints = GLES20.glGetUniformLocation(prog, "uJoints[0]");
                uTex = GLES20.glGetUniformLocation(prog, "uTex");
                uBase = GLES20.glGetUniformLocation(prog, "uBase");
                uHasTex = GLES20.glGetUniformLocation(prog, "uHasTex");
                GLES20.glDisable(GLES20.GL_BLEND);
                // Context 重建后旧 VBO/IBO 句柄失效，全部清零重传
                if (sModels != null) for (Model m : sModels.byType) {
                    if (m != null) for (Mesh me : m.meshes) { me.gpuVbo = 0; me.gpuIbo = 0; }
                }
                GLES20.glGenTextures(8, textures, 0);
                for (int i = 0; i < 8; i++) {
                    texUp[i] = false;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i]);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                }
                loaded = null;
            }

            @Override public void onSurfaceChanged(GL10 gl, int w, int h) {
                GLES20.glViewport(0, 0, w, h);
            }

            @Override public void onDrawFrame(GL10 gl) {
                GLES20.glDisable(GLES20.GL_BLEND);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                int type = curType;
                if (type < 0 || type > 2) return;
                Model m = model(ctx, type);
                if (m == null || !m.ok) { if (!dbgLogged) { dbgLogged = true; Log.e("Pet3D", "drawFrame: model null type=" + type); } return; }
                dbgLogged = true;
                if (loaded != m) {
                    // 换宠物后贴图槽位是共享的 GL 纹理 id，模型换了必须重传，否则沿用上一只的贴图
                    loaded = m;
                    java.util.Arrays.fill(texUp, false);
                }
                int w = viewW, h = viewH;
                if (w <= 0 || h <= 0) return;

                float s = BODY_H * pxScale * grow;   // grow：宠物等级长大后的体型（含升级弹一下）
                float footLocalX = (FOOT_X - VIEW_L) * pxScale;
                float footLocalY = h - (FOOT_Y - VIEW_T) * pxScale;   // OpenGL 原点在左下
                // 轻俯视：绕 X 轴正转 12°（头顶略向 +Z 镜头倾），再缩放到像素并平移到脚底
                float rad = (float) Math.PI / 15f;
                float c = (float) Math.cos(rad), sn = (float) Math.sin(rad);
                float[] rot = ident();
                rot[5] = c; rot[6] = -sn; rot[9] = sn; rot[10] = c;
                float[] modelM = mul(new float[]{
                        s, 0, 0, footLocalX,
                        0, s, 0, footLocalY,
                        0, 0, s, 0,
                        0, 0, 0, 1}, rot);
                float[] proj = new float[16];
                // 行主序：平移在 m[3]/m[7]，第 4 行是 w 分量行（保持 0,0,0,1）
                proj[0] = 2f / w; proj[5] = 2f / h; proj[10] = -2f / 2000f;
                proj[3] = -1f; proj[7] = -1f; proj[15] = 1f;
                float[] rowMvp = mul(proj, modelM);
                System.arraycopy(toGL(rowMvp), 0, mvp, 0, 16);   // glUniformMatrix4fv 需列主序

                // 模型整体 tilt（音乐摇摆/摸头倾斜），在关节矩阵外层再左乘一个绕脚底旋转
                float[] skin = skinMatrices(m, curAct, SystemClock.uptimeMillis() - actSince);
                if (tilt != 0f) {
                    float tr = (float) Math.toRadians(tilt);
                    float tc = (float) Math.cos(tr), ts = (float) Math.sin(tr);
                    float[] rm = new float[]{tc, ts, 0, 0, -ts, tc, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
                    float[] tmp = new float[16];
                    for (int k = 0; k < skin.length; k += 16) {
                        float[] colMajor = new float[16];
                        System.arraycopy(skin, k, colMajor, 0, 16);
                        // 行主序 rm 转成列主序
                        float[] rmG = toGL(rm);
                        android.opengl.Matrix.multiplyMM(tmp, 0, rmG, 0, colMajor, 0);
                        System.arraycopy(tmp, 0, skin, k, 16);
                    }
                }

                if (prog == 0) return;
                GLES20.glUseProgram(prog);
                GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
                GLES20.glUniformMatrix4fv(uJoints, skin.length / 16, false, skin, 0);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glUniform1i(uTex, 0);

                for (int k = 0; k < m.meshes.length; k++) {
                    Mesh me = m.meshes[k];
                    if (me.gpuVbo == 0) {
                        int[] ids = new int[2];
                        GLES20.glGenBuffers(2, ids, 0);
                        me.gpuVbo = ids[0]; me.gpuIbo = ids[1];
                        me.interleaved.position(0);
                        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, me.gpuVbo);
                        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, me.interleaved.capacity(), me.interleaved, GLES20.GL_STATIC_DRAW);
                        me.idx.position(0);
                        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, me.gpuIbo);
                        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, me.idxCount * 4, me.idx, GLES20.GL_STATIC_DRAW);
                    } else {
                        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, me.gpuVbo);
                        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, me.gpuIbo);
                    }
                    GLES20.glUniform4fv(uBase, 1, me.baseColor, 0);
                    if (me.tex >= 0 && me.tex < textures.length && me.tex < m.texCount) {
                        if (!texUp[me.tex]) uploadTex(textures[me.tex], m, me.tex);
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[me.tex]);
                        GLES20.glUniform1i(uHasTex, 1);
                    } else {
                        GLES20.glUniform1i(uHasTex, 0);
                    }
                    attrOff(aPos, 3, GLES20.GL_FLOAT, false, 64, 0);
                    attrOff(aNor, 3, GLES20.GL_FLOAT, false, 64, 12);
                    attrOff(aUV, 2, GLES20.GL_FLOAT, false, 64, 24);
                    attrOff(aWeight, 4, GLES20.GL_FLOAT, false, 64, 32);
                    attrOff(aJoint, 4, GLES20.GL_FLOAT, false, 64, 48);
                    GLES20.glDrawElements(GLES20.GL_TRIANGLES, me.idxCount, GLES20.GL_UNSIGNED_INT, 0);
                }
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
                if (aPos >= 0) GLES20.glDisableVertexAttribArray(aPos);
                if (aNor >= 0) GLES20.glDisableVertexAttribArray(aNor);
                if (aUV >= 0) GLES20.glDisableVertexAttribArray(aUV);
                if (aJoint >= 0) GLES20.glDisableVertexAttribArray(aJoint);
                if (aWeight >= 0) GLES20.glDisableVertexAttribArray(aWeight);
            }

            private void attrOff(int loc, int size, int type, boolean norm, int stride, int offset) {
                if (loc < 0) return;
                GLES20.glEnableVertexAttribArray(loc);
                GLES20.glVertexAttribPointer(loc, size, type, norm, stride, offset);
            }

            private void uploadTex(int tid, Model m, int idx) {
                try {
                    byte[] data = m.imgBytes[idx];
                    if (data == null) { texUp[idx] = true; return; }
                    Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tid);
                    android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                    // 宠物在屏幕上只有 ~110px 高，1024 贴图缩小 ~10 倍：不生成 mipmap 只做 4 点采样
                    // 会严重走样；2 的幂尺寸贴图生成 mipmap 并改用三线性过滤。
                    int bw = bmp.getWidth(), bh = bmp.getHeight();
                    if (bw > 0 && bh > 0 && (bw & (bw - 1)) == 0 && (bh & (bh - 1)) == 0) {
                        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
                    }
                    bmp.recycle();
                    texUp[idx] = true;
                } catch (Throwable t) { Log.e("Pet3D", "texture " + idx, t); }
            }
        }
    }
}
