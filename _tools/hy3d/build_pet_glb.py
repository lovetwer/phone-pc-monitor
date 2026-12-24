"""把混元 3D 高模转成副屏可用的轻量骨骼动画 GLB。

流程：QEM 减面(保 UV/法线) → 归一化对齐对方身体包围盒 → 身体整身刚性绑定到 root 关节
      → 合入对方 9 段动画与 6 个道具网格 → 内嵌 1024×1024 主贴图 + 原道具贴图 → 输出紧凑 GLB
"""
import struct, json, io, os, sys, math
import numpy as np
from PIL import Image
import fast_simplification as fs

CT = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}
NC = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}
REV_CT = {v: k for k, v in CT.items()}
REV_NC = {v: k for k, v in NC.items()}


def _qmul(a, b):
    ax, ay, az, aw = a; bx, by, bz, bw = b
    return (aw*bx + ax*bw + ay*bz - az*by,
            aw*by - ax*bz + ay*bw + az*bx,
            aw*bz + ax*by - ay*bx + az*bw,
            aw*bw - ax*bx - ay*by - az*bz)


def _quat(axis, deg):
    h = math.radians(deg) * 0.5
    s_ = math.sin(h)
    return (axis[0]*s_, axis[1]*s_, axis[2]*s_, math.cos(h))


def euler_q(rx, ry, rz):
    return _qmul(_quat((0, 0, 1), rz), _qmul(_quat((1, 0, 0), rx), _quat((0, 1, 0), ry)))


def _osc(t, cycles, phase=0.0):
    return math.sin(math.pi * cycles * t + phase)


def _bump(t, start, length):
    u = (t - start) / length
    if u <= 0.0 or u >= 1.0:
        return 0.0
    return math.sin(math.pi * u)

def load_glb(path):
    raw = open(path, "rb").read()
    magic, ver, ln = struct.unpack_from("<4sII", raw, 0)
    assert magic == b"glTF" and ver == 2 and ln == len(raw)
    off = 12; ch = {}
    while off < len(raw):
        cl, ct = struct.unpack_from("<I4s", raw, off)
        ch[ct] = raw[off+8:off+8+cl]; off += 8 + cl
    return json.loads(ch[b"JSON"].decode("utf-8")), ch[b"BIN\x00"]

def acc(j, b, i):
    a = j["accessors"][i]
    bv = j["bufferViews"][a["bufferView"]]
    dt = CT[a["componentType"]]; n = NC[a["type"]]
    stride = bv.get("byteStride", np.dtype(dt).itemsize * n)
    base = bv.get("byteOffset", 0) + a.get("byteOffset", 0)
    out = np.empty((a["count"], n), dtype=np.float32)
    for k in range(a["count"]):
        out[k] = np.frombuffer(b, dtype=dt, count=n, offset=base + k * stride) * (a.get("normalized") and np.issubdtype(dt, np.integer) and np.iinfo(dt).max or 1)
    return out

def acc_raw(j, b, i):
    a = j["accessors"][i]; bv = j["bufferViews"][a["bufferView"]]
    dt = CT[a["componentType"]]; n = NC[a["type"]]
    stride = bv.get("byteStride", np.dtype(dt).itemsize * n)
    base = bv.get("byteOffset", 0) + a.get("byteOffset", 0)
    if stride == np.dtype(dt).itemsize * n:
        arr = np.frombuffer(b, dtype=dt, count=a["count"] * n, offset=base).copy()
        return arr.reshape(-1, n) if n > 1 else arr
    return np.stack([np.frombuffer(b, dtype=dt, count=n, offset=base + k*stride) for k in range(a["count"])])

class Packer:
    def __init__(self):
        self.bin = bytearray(); self.bvs = []; self.accs = []
    def add_bv(self, data, target=None):
        while len(self.bin) % 4: self.bin.append(0)
        off = len(self.bin)
        self.bin.extend(data)
        bv = {"buffer": 0, "byteOffset": off, "byteLength": len(data)}
        if target is not None: bv["target"] = target
        self.bvs.append(bv)
        return len(self.bvs) - 1
    def add_acc(self, arr, ctype, typ, target=None, mn=None, mx=None):
        bv = self.add_bv(np.ascontiguousarray(arr).tobytes(), target)
        a = {"bufferView": bv, "componentType": ctype, "count": len(arr), "type": typ}
        if mn is not None: a["min"] = [float(x) for x in mn]
        if mx is not None: a["max"] = [float(x) for x in mx]
        self.accs.append(a)
        return len(self.accs) - 1

def specs_cat(aname, t):
    """奶团猫：靠头/耳/爪/尾做动作，整身不前仰后合、不拉伸。
    idle 慢呼吸+歪头+尾巴慢摆+耳抖；sleep 蜷成团低头卷尾；pat 歪头蹭+小压回弹；
    feed 低头小口吃点头；jump/play 伏低扑；wave 抬右爪挥；hot 趴低喘；mail/open 张望。"""
    o1 = _osc(t, 1); o2 = _osc(t, 2); o4 = _osc(t, 4)
    if aname == "idle":
        return {"r": {"head": (1.5 * o1, 3.5 * o1, 4.5 * o1), "ornament": (2.0 * o2, 0, 3.5 * o2),
                      "tail": (5 * o2, 16 * o2, 0), "armL": (0, 0, 4 * o2), "armR": (0, 0, -4 * o2)},
                "s": {"root": (1 - 0.004 * o1, 1 + 0.008 * o1, 1 - 0.004 * o1)}}
    if aname == "sleep":
        return {"t": {"root": (0, -0.05, 0)},
                "r": {"head": (18 + 2 * o1, 0, 6 * o1), "ornament": (-4 + 2 * o1, 0, 0),
                      "tail": (10, 34 + 5 * o2, 0), "armL": (0, 0, 8), "armR": (0, 0, -8)},
                "s": {"root": (1.07, 0.86 + 0.008 * o1, 1.05)}}
    if aname == "pat":
        a4 = abs(o4)
        return {"r": {"head": (6 + 3 * o2, 4 * o1, 11 * o1), "ornament": (0, 0, 10 * o4),
                      "tail": (8, 24 * o4, 0), "armL": (0, 0, 5 * o2), "armR": (0, 0, -5 * o2)},
                "s": {"root": (1 + 0.012 * a4, 1 - 0.022 * a4, 1 + 0.006 * a4)}}
    if aname == "feed":
        return {"t": {"root": (0, -0.010 + 0.005 * o4, 0)},
                "r": {"head": (15 + 6 * o4, 0, 2.5 * o2), "ornament": (2 * o4, 0, 3 * o4),
                      "tail": (8, 18 * o4, 0)}}
    if aname == "jump":
        crouch = _bump(t, 0.0, 0.45); leap = _bump(t, 0.35, 0.95); land = _bump(t, 1.25, 0.45)
        return {"t": {"root": (0, 0.21 * leap - 0.025 * crouch - 0.015 * land, 0)},
                "r": {"root": (5 * leap + 3 * crouch, 0, 0), "head": (8 * leap, 0, 0),
                      "armL": (0, 0, -30 * leap - 10 * crouch), "armR": (0, 0, 30 * leap + 10 * crouch),
                      "tail": (0, 20 * o4, 0)}}
    if aname == "wave":
        return {"r": {"armR": (0, 0, 42 + 18 * o4), "armL": (0, 0, -3 * o2),
                      "head": (2, 2 * o2, 5 * o2), "ornament": (0, 0, 4 * o4), "tail": (0, 15 * o2, 0)}}
    if aname == "hot":
        return {"t": {"root": (0, -0.035, 0)},
                "r": {"head": (12 + 4 * o4, 0, 3 * o4), "ornament": (0, 0, 5 * o4),
                      "tail": (0, 8 * o4, 0), "armL": (0, 0, 8), "armR": (0, 0, -8)},
                "s": {"root": (1.04, 0.90 + 0.008 * o4, 1.04)}}
    if aname == "mail":
        return {"r": {"head": (2, 12 * o1, 3 * o2), "ornament": (0, 0, 3 * o2), "tail": (0, 14 * o4, 0)}}
    if aname == "open":
        return {"r": {"head": (10 + 3 * o2, 7 * o1, 2 * o2), "ornament": (0, 0, 3 * o4),
                      "tail": (0, 12 * o2, 0)}}
    return {}


def specs_bun(aname, t):
    """小团子：软团子靠弹跳和叶芽，不扭不拉；sleep 压扁成团；pat 被摸缩一下。"""
    o1 = _osc(t, 1); o2 = _osc(t, 2); o4 = _osc(t, 4); o8 = _osc(t, 8)
    if aname == "idle":
        return {"t": {"root": (0, 0.026 * abs(_osc(t, 2)), 0)},
                "r": {"ornament": (5 * o2, 0, 12 * o2), "armL": (0, 0, -5 * o2), "armR": (0, 0, 5 * o2)},
                "s": {"root": (1 - 0.006 * o4, 1 + 0.012 * o4, 1 - 0.006 * o4)}}
    if aname == "sleep":
        return {"t": {"root": (0, -0.035, 0)},
                "r": {"ornament": (14 + 3 * o1, 0, 4 * o1), "armL": (0, 0, 9), "armR": (0, 0, -9)},
                "s": {"root": (1.09, 0.82 + 0.010 * o1, 1.09)}}
    if aname == "pat":
        a4 = abs(o4)
        return {"r": {"ornament": (4 * o2, 0, 14 * o4), "armL": (0, 0, 6 * o2), "armR": (0, 0, -6 * o2)},
                "s": {"root": (1 + 0.018 * a4, 1 - 0.036 * a4, 1 + 0.018 * a4)}}
    if aname == "feed":
        return {"t": {"root": (0, 0.010 * o4, 0)},
                "r": {"ornament": (7 * o4, 0, 5 * o2), "armL": (0, 0, -3 * o2), "armR": (0, 0, 3 * o2)}}
    if aname == "jump":
        crouch = _bump(t, 0.0, 0.40); hop1 = _bump(t, 0.25, 0.85); hop2 = _bump(t, 1.15, 0.60)
        return {"t": {"root": (0, 0.20 * hop1 + 0.06 * hop2 - 0.02 * crouch, 0)},
                "r": {"ornament": (4 * hop1, 0, 8 * o2)},
                "s": {"root": (1 + 0.008 * hop1, 1 - 0.020 * crouch + 0.020 * hop1 - 0.010 * hop2, 1 + 0.008 * hop1)}}
    if aname == "wave":
        return {"t": {"root": (0, 0.016 * abs(o4), 0)},
                "r": {"armR": (0, 0, 32 + 14 * o4), "ornament": (0, 0, 10 * o2)}}
    if aname == "hot":
        return {"r": {"ornament": (0, 0, 14 * o8), "armL": (0, 0, 6 * o8), "armR": (0, 0, -6 * o8)}}
    if aname == "mail":
        return {"t": {"root": (0, 0.010 * o2, 0)},
                "r": {"ornament": (3 * o2, 0, 6 * o2)},
                "s": {"root": (1.0, 1.0 + 0.006 * o1, 1.0)}}
    if aname == "open":
        return {"r": {"ornament": (4 * o4, 0, 6 * o2)},
                "s": {"root": (1.0, 1.0 + 0.006 * o1, 1.0)}}
    return {}


def specs_bot(aname, t):
    """小机友：机械感——悬浮微上下、天线晃、转头扫描、播报点头、过热抖动。"""
    o1 = _osc(t, 1); o2 = _osc(t, 2); o4 = _osc(t, 4); o8 = _osc(t, 8)
    if aname == "idle":
        return {"t": {"root": (0, 0.018 * o1, 0)},
                "r": {"root": (0, 1.5 * o1, 1.2 * o1), "ornament": (0, 0, 7 * o2),
                      "armL": (0, 0, -5 * o2), "armR": (0, 0, 5 * o2)}}
    if aname == "sleep":
        return {"t": {"root": (0, -0.03, 0)},
                "r": {"root": (4, 0, 4 * o1), "ornament": (10 + 2 * o1, 0, 0),
                      "armL": (0, 0, 8), "armR": (0, 0, -8)},
                "s": {"root": (1.03, 0.93 + 0.008 * o1, 1.02)}}
    if aname == "pat":
        return {"r": {"root": (0, 9 * o2, 0), "ornament": (0, 0, 10 * o4),
                      "armL": (0, 0, 5 * o2), "armR": (0, 0, -5 * o2)}}
    if aname == "feed":
        return {"t": {"root": (0, -0.008 + 0.006 * o4, 0)},
                "r": {"root": (5 * o4, 0, 0), "ornament": (4 * o4, 0, 4 * o2)}}
    if aname == "jump":
        crouch = _bump(t, 0.0, 0.35); leap = _bump(t, 0.25, 0.90); land = _bump(t, 1.15, 0.45)
        return {"t": {"root": (0, 0.20 * leap - 0.025 * crouch - 0.012 * land, 0)},
                "r": {"root": (3 * leap, 0, 0), "ornament": (3 * leap, 0, 5 * o2),
                      "armL": (0, 0, -18 * leap), "armR": (0, 0, 18 * leap)}}
    if aname == "wave":
        return {"t": {"root": (0, 0.006 * o2, 0)},
                "r": {"root": (0, 3 * o2, 0), "armR": (0, 0, 40 + 16 * o4), "ornament": (0, 0, 6 * o2)}}
    if aname == "hot":
        return {"t": {"root": (0, 0.004 * o8, 0)},
                "r": {"root": (0, 0, 4.5 * o8), "ornament": (0, 0, 12 * o8)},
                "s": {"root": (1.01, 0.98 + 0.008 * o8, 1.01)}}
    if aname == "mail":
        return {"r": {"root": (0, 6 * o1, 0), "ornament": (0, 0, 5 * o2)}}
    if aname == "open":
        return {"r": {"root": (4 + 2 * o2, 4 * o1, 0), "ornament": (0, 0, 5 * o4)}}
    return {}


def build(name, hy_path, peer_path, out_path, target_faces=45000):
    jh, bh = load_glb(hy_path)
    jp, bp = load_glb(peer_path)

    # 1. 混元高模数据
    p0 = jh["meshes"][0]["primitives"][0]
    v = acc_raw(jh, bh, p0["attributes"]["POSITION"]).astype(np.float64)
    n = acc_raw(jh, bh, p0["attributes"]["NORMAL"]).astype(np.float32)
    uv = acc_raw(jh, bh, p0["attributes"]["TEXCOORD_0"]).astype(np.float32)
    f = acc_raw(jh, bh, p0["indices"]).astype(np.int64).reshape(-1, 3)
    print(f"  [{name}] hy: {len(v)} verts, {len(f)} faces")

    # 2. 边界保护 QEM 减面：保留 UV 接缝不合并，避免贴图揉花或网格撕裂
    _, _, col1 = fs.simplify(v, f, target_count=target_faces, return_collapses=True, preserve_border=True)
    v2, f2, m1 = fs.replay_simplification(v.astype(np.float32), f.astype(np.int32), col1)
    mapping = np.asarray(m1, dtype=np.int64)
    nv = len(v2)
    uv2 = np.zeros((nv, 2), dtype=np.float32); n2 = np.zeros((nv, 3), dtype=np.float32)
    cnt2 = np.zeros(nv, dtype=np.float32)
    np.add.at(uv2, mapping, uv); np.add.at(n2, mapping, n); np.add.at(cnt2, mapping, 1.0)
    uv2 /= np.maximum(cnt2[:, None], 1)
    n2 /= np.maximum(np.linalg.norm(n2, axis=1, keepdims=True), 1e-8)
    print(f"  [{name}] reduced: {nv} verts, {len(f2)} faces")

    # 4. 混元 Z-up → glTF Y-up：正视图为 (x, -z, +y)，再归一到对方身体包围盒
    v2 = np.stack([v2[:, 0], -v2[:, 2], v2[:, 1]], axis=1)
    n2 = np.stack([n2[:, 0], -n2[:, 2], n2[:, 1]], axis=1)
    lo, hi = v2.min(axis=0), v2.max(axis=0)
    ext = np.maximum(hi - lo, 1e-6)
    v2 = ((v2 - lo) / ext) * np.array([0.72, 0.96, 0.60]) + np.array([-0.36, 0.0, -0.30])
    v2 = np.nan_to_num(v2, nan=0.0, posinf=0.0, neginf=0.0)
    inv_scale = ext / np.array([0.72, 0.96, 0.60])
    n2 = n2 / inv_scale[None, :]
    n2 /= np.maximum(np.linalg.norm(n2, axis=1, keepdims=True), 1e-8)

    # 4. 身体平滑蒙皮：按绑定姿态下到各骨骼世界位置的距离做衰减混合（不是最近邻硬切），
    #    手臂/饰件/尾巴等可动部件各跟自己的骨骼动，每个顶点最多 3 个部件骨骼 + root 兜底，
    #    总部件权重限幅 0.92，避免边界撕裂。半径按各模型形状调（无尾巴的小团子/小机友不给 tail 权重）。
    #    骨骼世界坐标 = root 平移 (0,0.42,0) + 子骨骼平移，模型已归一到 [-0.36,0.36]x[0,0.96]x[-0.3,0.3]。
    skin_cfg = {
        "xiaotuanzi": {"armL": 0.14, "armR": 0.14, "ornament": 0.20},
        "naituanmao": {"armL": 0.14, "armR": 0.14, "ornament": 0.16, "tail": 0.20},
        "xiaojiyou": {"armL": 0.11, "armR": 0.11, "ornament": 0.16},
    }[name]
    bone_world = {
        "armL": (-0.29, 0.50, 0.04), "armR": (0.29, 0.50, 0.04),
        "ornament": (0.0, 0.84, 0.0), "tail": (0.26, 0.26, -0.16),
    }
    bone_idx = {"armL": 1, "armR": 2, "eyeL": 3, "eyeR": 4, "ornament": 5, "tail": 6}
    use_head = (name == "naituanmao")
    part_names = list(skin_cfg.keys())
    part_w = np.zeros((nv, len(part_names)), dtype=np.float32)
    for k, bn in enumerate(part_names):
        d = np.linalg.norm(v2 - np.array(bone_world[bn]), axis=1)
        part_w[:, k] = np.clip(1.0 - d / skin_cfg[bn], 0.0, 1.0) ** 2
    if use_head:
        # 奶团猫：颈部以上（y>0.50，0.14 过渡带）平滑绑到新增的 head 关节
        hy = np.clip((v2[:, 1] - 0.50) / 0.14, 0.0, 1.0)
        hy = (hy * hy * (3.0 - 2.0 * hy)).astype(np.float32)
        part_w = np.concatenate([part_w, hy[:, None]], axis=1)
        part_names = part_names + ["head"]
        bone_idx["head"] = 13
    order = np.argsort(-part_w, axis=1)[:, :3]
    joints_new = np.zeros((nv, 4), dtype=np.uint8)
    weights_new = np.zeros((nv, 4), dtype=np.float32)
    part_ids = np.array([bone_idx[bn] for bn in part_names], dtype=np.uint8)
    for k in range(3):
        sel = order[:, k]
        weights_new[:, k + 1] = part_w[np.arange(nv), sel]
        joints_new[:, k + 1] = part_ids[sel]
    tot = weights_new[:, 1:].sum(axis=1)
    cap = np.minimum(tot, 0.92) / np.maximum(tot, 1e-9)
    weights_new[:, 1:] *= cap[:, None]
    weights_new[:, 0] = 1.0 - weights_new[:, 1:].sum(axis=1)
    nz = int((weights_new[:, 1] > 0.01).sum())
    print(f"  [{name}] soft-skin: {nz} verts weighted to part bones ({', '.join(part_names)})")

    # 5. 混元 baseColor 缩到 512×512 + 对方信封贴图
    bct0 = jh["materials"][p0.get("material", 0)]["pbrMetallicRoughness"]["baseColorTexture"]
    im0 = jh["images"][jh["textures"][bct0["index"]]["source"]]
    bv0 = jh["bufferViews"][im0["bufferView"]]
    tex0 = Image.open(io.BytesIO(bh[bv0["byteOffset"]:bv0["byteOffset"]+bv0["byteLength"]])).convert("RGB")
    tex0 = tex0.resize((1024, 1024), Image.Resampling.LANCZOS)
    buf = io.BytesIO(); tex0.save(buf, format="PNG", optimize=True); hy_png = buf.getvalue()
    peer_imgs = []
    for im in jp.get("images", []):
        bv = jp["bufferViews"][im["bufferView"]]
        peer_imgs.append(bytes(bp[bv["byteOffset"]:bv["byteOffset"]+bv["byteLength"]]))

    # 6. 打包新 GLB
    pk = Packer()
    body_pos = pk.add_acc(v2.astype(np.float32), 5126, "VEC3", 34962, v2.min(0), v2.max(0))
    body_nor = pk.add_acc(n2.astype(np.float32), 5126, "VEC3", 34962)
    body_uv  = pk.add_acc(uv2.astype(np.float32), 5126, "VEC2", 34962)
    body_jnt = pk.add_acc(joints_new, 5121, "VEC4", 34962)
    body_wt  = pk.add_acc(weights_new.astype(np.float32), 5126, "VEC4", 34962)
    body_idx = pk.add_acc(f2.astype(np.uint32).ravel(), 5125, "SCALAR", 34963)
    prims = [{"attributes": {"POSITION": body_pos, "NORMAL": body_nor, "TEXCOORD_0": body_uv,
                             "JOINTS_0": body_jnt, "WEIGHTS_0": body_wt},
              "indices": body_idx, "material": 0, "mode": 4}]
    materials = [{"name": "hy_body", "pbrMetallicRoughness": {"baseColorTexture": {"index": 0},
                  "metallicFactor": 0.0, "roughnessFactor": 0.75}}]
    images = [{"name": "hy_body_tex", "mimeType": "image/png", "bufferView": pk.add_bv(hy_png)}]
    textures = [{"source": 0}]; img_map = {}
    for k, data in enumerate(peer_imgs):
        img_map[k] = len(textures)
        images.append({"name": "peer_img_" + str(k), "mimeType": "image/png", "bufferView": pk.add_bv(data)})
        textures.append({"source": len(images) - 1})
    mat_map = {}
    for k, m in enumerate(jp.get("materials", [])):
        nm = json.loads(json.dumps(m))
        bct2 = nm.get("pbrMetallicRoughness", {}).get("baseColorTexture")
        if bct2: bct2["index"] = img_map[jp["textures"][bct2["index"]]["source"]]
        mat_map[k] = len(materials)
        materials.append(nm)
    # 道具网格：从对方 GLB 提取所有含道具骨骼的 primitive
    skin = jp["skins"][0]
    prop_j = set(skin["joints"][7:])
    prop_count = 0
    for m in jp["meshes"]:
        for pr in m["primitives"]:
            if "JOINTS_0" not in pr["attributes"]: continue
            jj = acc_raw(jp, bp, pr["attributes"]["JOINTS_0"]).astype(int).ravel()
            if not any(x in prop_j for x in jj): continue
            attrs = {}
            for key, ai in pr["attributes"].items():
                arr = acc_raw(jp, bp, ai)
                ct = REV_CT[arr.dtype.type]; typ = REV_NC[arr.shape[1] if arr.ndim > 1 else 1]
                attrs[key] = pk.add_acc(arr, ct, typ, 34962)
            idx_arr = acc_raw(jp, bp, pr["indices"])
            idx_acc = pk.add_acc(idx_arr, REV_CT[idx_arr.dtype.type], "SCALAR", 34963)
            prims.append({"attributes": attrs, "indices": idx_acc,
                          "material": mat_map.get(pr.get("material", 0), 0), "mode": 4})
            prop_count += 1

    # 7. 骨骼层级与动画：奶团猫新增 head 关节（颈部以上点头/歪头/张望），耳朵 ornament 挂到 head 下；
    #    道具动画沿用原 GLB 通道，身体关节曲线按品种/动作重新生成（幅度贴合副屏可读性，2s 循环首尾一致）
    def copy_acc(ai):
        a = jp["accessors"][ai]
        arr = acc_raw(jp, bp, ai)
        mn = a.get("min"); mx = a.get("max")
        return pk.add_acc(arr, a["componentType"], a["type"], None, mn, mx)

    new_nodes = json.loads(json.dumps(jp["nodes"]))
    node_idx = {nd.get("name"): i for i, nd in enumerate(new_nodes)}
    head_idx = -1
    if use_head:
        head_idx = len(new_nodes)
        new_nodes.append({"name": "head", "translation": [0.0, 0.10, 0.0], "children": [node_idx["ornament"]]})
        new_nodes[node_idx["root"]]["children"].remove(node_idx["ornament"])
        new_nodes[node_idx["root"]]["children"].append(head_idx)
        new_nodes[node_idx["ornament"]]["translation"] = [0.0, 0.32, 0.0]
        node_idx["head"] = head_idx
    skin0 = jp["skins"][0]
    ibm0 = acc(jp, bp, skin0["inverseBindMatrices"]).astype(np.float32)
    new_joints = list(skin0["joints"])
    if use_head:
        new_joints.append(head_idx)
        # head 绑定姿态世界原点 (0, 0.52, 0)，IBM = translate(0,-0.52,0)，列主序
        ibm0 = np.concatenate([ibm0, np.array([[1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, -0.52, 0, 1]], dtype=np.float32)], axis=0)
    skin_acc = pk.add_acc(ibm0, 5126, "MAT4")
    new_skins = [dict(skin0, joints=new_joints, inverseBindMatrices=skin_acc)]

    TIMES = np.linspace(0.0, 2.0, 17).astype(np.float32)
    time_acc = pk.add_acc(TIMES, 5126, "SCALAR", None, [0.0], [2.0])
    spec_fn = {"naituanmao": specs_cat, "xiaotuanzi": specs_bun, "xiaojiyou": specs_bot}[name]
    prop_nodes = {node_idx[nm] for nm in ("envelope", "letter", "fish", "fan", "sweat", "extra") if nm in node_idx}
    peer_anim = {a["name"]: a for a in jp.get("animations", [])}
    new_anims = []
    for aname in [a["name"] for a in jp.get("animations", [])]:
        channels = []; samplers = []
        pa = peer_anim.get(aname)
        if pa is not None:
            for ch in pa["channels"]:
                tgt = ch["target"]["node"]
                if tgt not in prop_nodes:
                    continue
                smp = pa["samplers"][ch["sampler"]]
                samplers.append({"input": copy_acc(smp["input"]), "output": copy_acc(smp["output"]),
                                 "interpolation": smp.get("interpolation", "LINEAR")})
                channels.append({"sampler": len(samplers) - 1,
                                 "target": {"node": tgt, "path": ch["target"]["path"]}})
        curves = {}
        for tv in TIMES:
            vals = spec_fn(aname, float(tv))
            for key, path in (("r", "rotation"), ("t", "translation"), ("s", "scale")):
                for nm, val in vals.get(key, {}).items():
                    if nm not in node_idx:
                        continue
                    out = euler_q(val[0], val[1], val[2]) if key == "r" else tuple(val)
                    curves.setdefault((path, node_idx[nm]), []).append(out)
        for (path, node_i), comps in curves.items():
            arr = np.array(comps, dtype=np.float32)
            oa = pk.add_acc(arr, 5126, "VEC4" if path == "rotation" else "VEC3")
            samplers.append({"input": time_acc, "output": oa, "interpolation": "LINEAR"})
            channels.append({"sampler": len(samplers) - 1,
                             "target": {"node": int(node_i), "path": path}})
        new_anims.append({"name": aname, "channels": channels, "samplers": samplers})
    mesh = {"name": name + "_3d", "primitives": prims}
    doc = {
        "asset": {"version": "2.0", "generator": "MonitorX hy3d pipeline"},
        "scene": jp.get("scene", 0), "scenes": jp["scenes"], "nodes": new_nodes,
        "meshes": [mesh], "skins": new_skins, "animations": new_anims,
        "materials": materials, "images": images, "textures": textures,
        "samplers": jp.get("samplers", [{"magFilter": 9729, "minFilter": 9729}]),
        "buffers": [{"byteLength": len(pk.bin)}], "bufferViews": pk.bvs, "accessors": pk.accs,
    }
    # 绑定 mesh 到对方第一个带 mesh 的节点
    for nd in doc["nodes"]:
        if "mesh" in nd: nd["mesh"] = 0
    js = json.dumps(doc, separators=(",", ":")).encode("utf-8")
    while len(js) % 4: js += b" "
    while len(pk.bin) % 4: pk.bin.append(0)
    total = 12 + 8 + len(js) + 8 + len(pk.bin)
    out = bytearray(struct.pack("<4sII", b"glTF", 2, total))
    out += struct.pack("<I4s", len(js), b"JSON") + js
    out += struct.pack("<I4s", len(pk.bin), b"BIN\x00") + pk.bin
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    open(out_path, "wb").write(out)
    print(f"  -> {out_path}: {len(out)//1024}KB, {len(f2)} body faces + {prop_count} prop prims, "
          f"{len(new_anims)} anims, {len(images)} textures")

NAMES = {
    "xiaotuanzi": "hy3d_xiaotuanzi_v2.glb",
    "naituanmao": "hy3d_naituanmao.glb",
    "xiaojiyou": "hy3d_xiaojiyou.glb",
}
if __name__ == "__main__":
    root = "D:/Project/oldphone-moniter"
    todo = sys.argv[1:] or list(NAMES)
    for nm in todo:
        # peer 用原始程序化模型（道具网格/骨骼/动画/信封贴图的来源），不要拿已经替换过的产物当 peer
        build(nm, os.path.join(root, "_tools/hy3d", NAMES[nm]),
              os.path.join(root, "_tools/hy3d/peer_orig", nm + ".glb"),
              os.path.join(root, "_tools/hy3d/out", nm + ".glb"))
