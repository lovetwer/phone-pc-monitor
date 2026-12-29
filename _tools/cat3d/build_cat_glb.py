"""把 Vuena / free-low-poly-animals-cc0 的 animal_cat.glb 转成 MonitorX 用的奶团猫资产。

处理：
  - 选 cat_LOD1（1597 顶点，副屏小窗口够用，蒙皮循环更省）
  - 丢弃 ORM，baseColor 贴图缩到 512×512 PNG
  - 归一化：脚底 y=0、整体高 1.0、朝向 +Z（原模型已朝 +Z），脚底足迹中心对齐 x/z 原点
  - 同步缩放骨骼 rest 平移 / 动画平移通道 / inverseBindMatrices
  - 12 段源动画按 9 个目标动作名重新映射（见 ANIM_MAP）
  - 只用 baseColorTexture + baseColorFactor（去掉 KHR_materials_specular / metallicRoughnessTexture）

用法：python _tools/cat3d/build_cat_glb.py
"""
import io
import json
import os
import struct
import sys

import numpy as np
from PIL import Image

CT = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}
NC = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}
REV_CT = {v: k for k, v in CT.items()}
REV_NC = {v: k for k, v in NC.items()}

# 目标动作名 → 源 clip（Pet3D.ANIMS 的 9 个名字必须齐全）
ANIM_MAP = {
    "idle": "idle",
    "feed": "eat",
    "jump": "jump",
    "sleep": "sleep",
    "pat": "sit",
    "wave": "call",
    "hot": "idle_alt",
    "mail": "walk",
    "open": "sit",
}
LOD_MESH = "cat_LOD1"
TEX_SIZE = 512


def load_glb(path):
    raw = open(path, "rb").read()
    magic, ver, ln = struct.unpack_from("<4sII", raw, 0)
    assert magic == b"glTF" and ver == 2
    off = 12
    ch = {}
    while off < len(raw):
        cl, ct = struct.unpack_from("<I4s", raw, off)
        ch[ct] = raw[off + 8: off + 8 + cl]
        off += 8 + cl
    return json.loads(ch[b"JSON"].decode("utf-8")), ch[b"BIN\x00"]


def acc(j, b, i):
    a = j["accessors"][i]
    bv = j["bufferViews"][a["bufferView"]]
    dt = CT[a["componentType"]]
    n = NC[a["type"]]
    stride = bv.get("byteStride", np.dtype(dt).itemsize * n)
    base = bv.get("byteOffset", 0) + a.get("byteOffset", 0)
    if stride == np.dtype(dt).itemsize * n:
        arr = np.frombuffer(b, dtype=dt, count=a["count"] * n, offset=base).reshape(a["count"], n)
        return arr.copy()
    return np.stack([np.frombuffer(b, dtype=dt, count=n, offset=base + k * stride) for k in range(a["count"])])


class Packer:
    def __init__(self):
        self.bin = bytearray()
        self.bvs = []
        self.accs = []

    def add_bv(self, data, target=None):
        while len(self.bin) % 4:
            self.bin.append(0)
        off = len(self.bin)
        self.bin.extend(data)
        bv = {"buffer": 0, "byteOffset": off, "byteLength": len(data)}
        if target is not None:
            bv["target"] = target
        self.bvs.append(bv)
        return len(self.bvs) - 1

    def add_acc(self, arr, ctype, typ, target=None, mn=None, mx=None):
        bv = self.add_bv(np.ascontiguousarray(arr).tobytes(), target)
        a = {"bufferView": bv, "componentType": ctype, "count": len(arr), "type": typ}
        if mn is not None:
            a["min"] = [float(x) for x in mn]
        if mx is not None:
            a["max"] = [float(x) for x in mx]
        self.accs.append(a)
        return len(self.accs) - 1


def main():
    root = os.path.dirname(os.path.abspath(__file__))
    src = os.path.join(root, "animal_cat.glb")
    out = os.path.join(root, "..", "..", "app-native", "assets", "pet", "glb", "naituanmao.glb")
    j, b = load_glb(src)

    # ── 1. 选 LOD ──
    mesh_names = [m.get("name") for m in j["meshes"]]
    mi = mesh_names.index(LOD_MESH)
    mesh_j = j["meshes"][mi]
    prim = mesh_j["primitives"][0]
    pos = acc(j, b, prim["attributes"]["POSITION"]).astype(np.float64)
    nor = acc(j, b, prim["attributes"]["NORMAL"]).astype(np.float32)
    uv = acc(j, b, prim["attributes"]["TEXCOORD_0"]).astype(np.float32)
    jnt = acc(j, b, prim["attributes"]["JOINTS_0"]).astype(np.uint8)
    wgt = acc(j, b, prim["attributes"]["WEIGHTS_0"]).astype(np.float32)
    idx = acc(j, b, prim["indices"]).astype(np.uint16).reshape(-1)
    print(f"  src {LOD_MESH}: {len(pos)} verts, {len(idx)//3} tris")

    # 权重归一化（原模型有 4 权重）
    wsum = wgt.sum(axis=1, keepdims=True)
    wgt = wgt / np.maximum(wsum, 1e-8)

    # ── 2. 归一化：脚底 y=0、高 1.0，脚底足迹中心到原点 ──
    ymin, ymax = float(pos[:, 1].min()), float(pos[:, 1].max())
    scale = 1.0 / (ymax - ymin)
    foot = pos[pos[:, 1] < ymin + 0.02 * (ymax - ymin)]
    cx, cz = float(foot[:, 0].mean()), float(foot[:, 2].mean())
    T0 = np.array([-cx * scale, -ymin * scale, -cz * scale], dtype=np.float64)
    pos_new = pos * scale + T0
    print(f"  scale={scale:.4f} foot center=({cx:.4f},{cz:.4f}) -> new bounds "
          f"y[{pos_new[:,1].min():.3f},{pos_new[:,1].max():.3f}] "
          f"x[{pos_new[:,0].min():.3f},{pos_new[:,0].max():.3f}] "
          f"z[{pos_new[:,2].min():.3f},{pos_new[:,2].max():.3f}]")

    # ── 3. 贴图：albedo 缩到 512 ──
    mat_src = j["materials"][prim.get("material", 0)]
    bct = mat_src["pbrMetallicRoughness"]["baseColorTexture"]
    img_src_i = j["textures"][bct["index"]]["source"]
    im = j["images"][img_src_i]
    bv = j["bufferViews"][im["bufferView"]]
    bmp = Image.open(io.BytesIO(b[bv["byteOffset"]: bv["byteOffset"] + bv["byteLength"]])).convert("RGB")
    bmp = bmp.resize((TEX_SIZE, TEX_SIZE), Image.Resampling.LANCZOS)
    buf = io.BytesIO()
    bmp.save(buf, format="PNG", optimize=True)
    tex_png = buf.getvalue()
    print(f"  texture {bmp.size} -> {len(tex_png)//1024}KB")

    # ── 4. 节点 / 骨骼 / IBM 缩放 ──
    nodes = json.loads(json.dumps(j["nodes"]))
    scene = json.loads(json.dumps(j["scenes"]))
    skin = j["skins"][0]
    joints = skin["joints"]
    joint_set = set(joints)

    # 找到顶点实际引用的骨骼（确认 19 根全用到）
    used = np.unique(jnt[wgt > 1e-4])
    print(f"  skin joints={len(joints)} used={len(used)} max_joint_index={int(jnt.max())}")

    for i, nd in enumerate(nodes):
        if "translation" in nd:
            nd["translation"] = [float(nd["translation"][k] * scale) for k in range(3)]
    # 场景根节点加位移 T0：只有带 children 的 "cat" 骨架根节点（mesh 节点不带 children，别动）
    roots = scene[0].get("nodes", [])
    for r in roots:
        if "children" in nodes[r]:
            tr = nodes[r].get("translation", [0.0, 0.0, 0.0])
            nodes[r]["translation"] = [float(tr[k] + T0[k]) for k in range(3)]

    # IBM：IBM' = IBM * D(1/s) * T(-T0)（行主序推导，再转回列主序存储）
    ibm = acc(j, b, skin["inverseBindMatrices"]).astype(np.float64).reshape(-1, 4, 4).transpose(0, 2, 1)
    D_inv = np.diag([1.0 / scale, 1.0 / scale, 1.0 / scale, 1.0])
    Tm = np.eye(4)
    Tm[:3, 3] = -T0
    ibm_new = (ibm @ D_inv @ Tm).transpose(0, 2, 1).reshape(-1, 16)
    # 核对 t=0 绑定位：蒙皮后结果应等于 pos_new（没动过的 bind pose 由各节点 rest 给出，不是动画）

    pk = Packer()
    a_pos = pk.add_acc(pos_new.astype(np.float32), 5126, "VEC3", 34962, pos_new.min(0), pos_new.max(0))
    a_nor = pk.add_acc(nor, 5126, "VEC3", 34962)
    a_uv = pk.add_acc(uv, 5126, "VEC2", 34962)
    a_jnt = pk.add_acc(jnt, 5121, "VEC4", 34962)
    a_wgt = pk.add_acc(wgt.astype(np.float32), 5126, "VEC4", 34962)
    a_idx = pk.add_acc(idx, 5123, "SCALAR", 34963)
    new_mesh = {"name": "naituanmao_cat3d", "primitives": [{
        "attributes": {"POSITION": a_pos, "NORMAL": a_nor, "TEXCOORD_0": a_uv,
                       "JOINTS_0": a_jnt, "WEIGHTS_0": a_wgt},
        "indices": a_idx, "material": 0, "mode": 4}]}

    a_ibm = pk.add_acc(ibm_new.astype(np.float32), 5126, "MAT4")
    new_skin = {"name": "cat", "joints": joints, "inverseBindMatrices": a_ibm}

    # ── 5. 动画重映射 ──
    src_anims = {a["name"]: a for a in j["animations"]}
    anims_out = []
    for target, source in ANIM_MAP.items():
        sa = src_anims[source]
        samplers = []
        channels = []
        for ch in sa["channels"]:
            sm = sa["samplers"][ch["sampler"]]
            tin = acc(j, b, sm["input"]).astype(np.float32).reshape(-1)
            tout = acc(j, b, sm["output"]).astype(np.float32)
            if ch["target"]["path"] == "translation":
                tout = (tout.astype(np.float64) * scale).astype(np.float32)
            a_in = pk.add_acc(tin, 5126, "SCALAR", None, [float(tin.min())], [float(tin.max())])
            a_out = pk.add_acc(tout, 5126, "VEC4" if tout.shape[1] == 4 else "VEC3")
            samplers.append({"input": a_in, "output": a_out, "interpolation": sm.get("interpolation", "LINEAR")})
            channels.append({"sampler": len(samplers) - 1,
                             "target": {"node": ch["target"]["node"], "path": ch["target"]["path"]}})
        anims_out.append({"name": target, "channels": channels, "samplers": samplers})

    # ── 6. 节点整理：只留一个 mesh 节点引用新 mesh ──
    for nd in nodes:
        if nd.get("name") == "cat_LOD0":
            nd["name"] = "naituanmao_mesh"
            nd["mesh"] = 0
            nd["skin"] = 0
        elif nd.get("name") == LOD_MESH:
            nd.pop("mesh", None)
            nd.pop("skin", None)

    doc = {
        "asset": {"version": "2.0", "generator": "MonitorX cat3d pipeline (Vuena CC0)"},
        "scene": j.get("scene", 0),
        "scenes": scene,
        "nodes": nodes,
        "meshes": [new_mesh],
        "skins": [new_skin],
        "animations": anims_out,
        "materials": [{
            "name": "cat_mat", "doubleSided": True,
            "pbrMetallicRoughness": {
                "baseColorTexture": {"index": 0},
                "baseColorFactor": [1.0, 1.0, 1.0, 1.0],
                "metallicFactor": 0.0, "roughnessFactor": 0.9,
            },
        }],
        "images": [{"name": "cat_albedo", "mimeType": "image/png", "bufferView": pk.add_bv(tex_png)}],
        "textures": [{"source": 0}],
        "buffers": [{"byteLength": len(pk.bin)}],
        "bufferViews": pk.bvs,
        "accessors": pk.accs,
    }
    js = json.dumps(doc, separators=(",", ":")).encode("utf-8")
    while len(js) % 4:
        js += b" "
    while len(pk.bin) % 4:
        pk.bin.append(0)
    total = 12 + 8 + len(js) + 8 + len(pk.bin)
    blob = bytearray(struct.pack("<4sII", b"glTF", 2, total))
    blob += struct.pack("<I4s", len(js), b"JSON") + js
    blob += struct.pack("<I4s", len(pk.bin), b"BIN\x00") + pk.bin
    os.makedirs(os.path.dirname(out), exist_ok=True)
    open(out, "wb").write(blob)
    print(f"  -> {os.path.normpath(out)}: {len(blob)//1024}KB, 9 anims, {TEX_SIZE}x{TEX_SIZE} albedo")


if __name__ == "__main__":
    main()
