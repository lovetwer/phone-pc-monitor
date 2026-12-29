# MonitorX 真3D宠物资产（glTF 2.0 / GLB）

运行时由 `app-native/src/com/desk/monitorx/Pet3D.java`（OpenGL ES 2.0 + glTF 核心子集 + GPU 线性混合蒙皮）直接读取，零第三方库、零原生 so，API 23 可用。

> **默认已切回 2D 精灵动画**：`Cfg.pet3d` 默认 `false`，并在首次启动时用 `pet2dDefault` 标记把旧存档里存过的 `pet3d=true` 一次性迁移成 `false`；设置页「3D 宠物」开关保留可手动再开（打开时会现场后台预解析 GLB）。`Pet.init` 只在 `Cfg.pet3d=true` 时才 `Pet3D.prewarmAsync`。
> 2D 精灵表在 `app-native/assets/pet/sheet/`（3 只 × 9 动作 = 27 张 PNG，`PetSheet.load` 读取）。

## 交付物

| 文件 | 角色 | 来源 | 顶点 | 三角面 | 大小 |
|---|---|---|---|---|---|
| `glb/xiaotuanzi.glb` | 小团子 | 混元3D 高模减面 | 55,245 | 59,366 | 4.58MB |
| `glb/naituanmao.glb` | 奶团猫 | Vuena「Free Low-Poly Animals」(CC0 1.0) 的 `animal_cat.glb` | 1,597 | 2,452 | 0.46MB |
| `glb/xiaojiyou.glb` | 小机友 | 混元3D 高模减面 | 75,354 | 79,856 | 5.91MB |

合计约 11.0MB（奶团猫从 5.53MB 降到 0.46MB）。

## 奶团猫（`_tools/cat3d/build_cat_glb.py`）

**来源与授权**：Vuena「Free Low-Poly Animals (CC0)」——`animal_cat.glb`，CC0 1.0 公共领域（无需署名；致谢仅在文档里保留）。原始文件在 `_tools/cat3d/animal_cat.glb`，`cover.png` 为造型预览。

转换脚本做的事（`python _tools/cat3d/build_cat_glb.py`）：

- 源模型有 2 个 LOD（cat_LOD0 4226 顶点 / cat_LOD1 1597 顶点）和 12 段 30fps 动画；转换只保留 **cat_LOD1**（副屏小窗口够用，蒙皮循环更省）。
- 贴图只留 albedo（原 1024 → **512×512 PNG**，约 37KB），丢弃 ORM（metallicRoughness / KHR_materials_specular 扩展），材质改成 `baseColorTexture + baseColorFactor + metallicFactor 0 / roughnessFactor 0.9`。
- 归一化：原模型已是 Y-up、脚底 y=0、朝向 +Z；按高度缩放到 **整体高 1.0**（scale≈1.779），脚底足迹（y<2% 高度的顶点）中心对齐 x/z 原点；同步缩放节点 rest 平移、动画 translation 通道、inverseBindMatrices。
- 19 根骨骼全部保留（`cat` → `Root` → `Hips` → `Spine`/`Tail_1`/`BackUpperLeg_*`，`Spine` → `Neck` → `Head` → `Jaw`/`Lids`/`Ear_L`/`Ear_R`，`Spine` → `FrontUpperLeg_*` → `FrontLowerLeg_*`，`Tail_1` → `Tail_2`），1 个 skin；顶点属性为 `POSITION/NORMAL/TEXCOORD_0`、`JOINTS_0`(UNSIGNED_BYTE)、`WEIGHTS_0`(FLOAT)，索引 UNSIGNED_SHORT（运行时会转成 int 上传）。
- 只保留 8 段源 clip（idle、idle_alt、walk、jump、eat、sit、sleep、call），按目标动作名复制/改名。

**动作名映射**（`build_cat_glb.py` 的 `ANIM_MAP`）：

| MonitorX 动作 | 源 clip | 说明 |
|---|---|---|
| idle | idle | 待机呼吸/摆尾 |
| feed | eat | 低头吃东西 |
| jump | jump | 起跳（也是「陪玩」用的动作） |
| sleep | sleep | 趴下睡觉 |
| pat | sit | 被摸→坐下 |
| wave | call | 抬爪招呼/叫 |
| hot | idle_alt | 不套 hit（避免像挨打），换成另一段待机 |
| mail | walk | 来信→走两步 |
| open | sit | 拆信→坐下 |

- 新猫模型**没有**鱼干/扇子/信封/信纸/汗滴这些道具网格（原道具是旧低模自带的）；`pat` 的爱心、陪玩毛线球仍由 2D 层补画，`mail/open/feed/wave/hot` 的 3D 道具不再出现。

## 小团子 / 小机友（`_tools/hy3d/build_pet_glb.py`）

混元 3D 生成的高模 → QEM 减面（保 UV/法线） → 归一化对齐到原角色身体包围盒（Y-up、脚底原点、高约 1.0） → 身体平滑蒙皮（按到各骨骼世界位置的距离衰减混合：armL/armR + ornament，其余权重归 root） → 合入原 9 段动画与 6 个道具网格 → 重新打包内嵌贴图与缓冲 → 输出紧凑 GLB。

```bash
python _tools/hy3d/build_pet_glb.py            # 三只全量重建（依赖 fast_simplification / numpy / Pillow）
python _tools/hy3d/build_pet_glb.py xiaotuanzi # 只重建一只
```

`_tools/hy3d/hy3d_*.glb` 是混元3D 原始高模（源文件，不进 APK）。
> 注意：`build_pet_glb.py` 以前也被用来生成奶团猫；现在奶团猫改由 `_tools/cat3d/build_cat_glb.py` 生成，别再把 hy3d 的猫覆盖回去（`peer_orig/naituanmao.glb` 仍可作旧资产参考）。

## 结构（小团子 / 小机友）

- 角色：1 个 skin、13 根骨骼（`root` 下挂 `armL/armR/eyeL/eyeR/ornament/tail` + 6 个道具骨骼 `envelope/letter/fish/fan/sweat/extra`），层级深度 1。
- 身体：`root` 带动全身（位移/旋转/缩放），两侧手臂区跟 `armL/armR`、头顶叶芽/天线/耳朵区跟 `ornament` 做平滑混合；道具网格各自绑定对应道具骨骼。
- 网格：身体 1 个 primitive + 11–12 个道具 primitive（共 12–13 个 primitive），JOINTS_0 为 UNSIGNED_BYTE、WEIGHTS_0 为 FLOAT、索引 UNSIGNED_INT。
- 贴图：每只 2 张内嵌 PNG —— 角色主贴图 1024×1024（baseColor）+ 信封封蜡爱心小贴图 256×192；其余材质用 `baseColorFactor`。
- 动画：每只 9 段，名称精确 `idle/feed/jump/open/pat/mail/hot/sleep/wave`，每段 2.0 秒、17 关键帧、translation/rotation/scale、LINEAR 插值，首尾姿态一致可无缝循环。
- 道具不用时缩放 0.001 隐藏，对应动画里显形活动。

## 运行时接入（Pet3D.java）

- 渲染层是盖在 `Stage` 之上的透明 `TextureView` + 自建 EGL（不用 SurfaceView，规避整页切换时顶层 SurfaceView 与 HWUI 过渡层的错位）；`Pet3D.VIEW_L=494, VIEW_T=418, VIEW_R=690, VIEW_B=521`（960×540 逻辑舞台），脚底对齐 `FOOT_X=598, FOOT_Y=505`，`BODY_H=72`（再乘养成等级体型 `grow`）。
- 背景清成全透明（`glClearColor(0,0,0,0)`），只叠加宠物本体，地毯/阴影/爱心/气泡仍由 2D `Stage` 画。
- **TextureView 透明关键点**：EGL 窗口 Surface 的帧缓冲尺寸取自 SurfaceTexture 的默认缓冲尺寸，必须在 `onSurfaceTextureAvailable` / `onSurfaceTextureSizeChanged` 里先 `SurfaceTexture.setDefaultBufferSize(w,h)` 再建/重建 EGLSurface。否则 SurfaceTexture 停在初始 1×1，画面只有 1 个像素、整体看起来全透明（readPixels 全 0 alpha）。
- 贴图：`GLUtils.texImage2D` 上传后**不要翻 V**（混元图集翻 V 会采到接缝变黑斑）；2 的幂尺寸贴图生成 mipmap 并三线性过滤（猫 512×512 也走这条）。
- 贴图缓存按模型失效：`onDrawFrame` 里 `if (loaded != m) { loaded = m; Arrays.fill(texUp, false); }`，否则换宠物会串上一只的贴图。
- 仅在面板页且 `Cfg.pet3d` 打开、模型已加载时显示；音乐/游戏/任务管理/镜像页自动隐藏并暂停 GL 线程。
- 回退：`Cfg.pet3d=false`（设置页开关或 `adb shell am start -n com.desk.monitorx/.MainActivity --ez pet3d false --activity-clear-task`）或任一 GLB 解析失败/OpenGL 不可用，`Pet.draw()` 自动回到 2D 精灵图/矢量回退。
- 运行时解析器约束（新增资产需满足）：单 skin、`MAX_JOINTS = 20` 根骨骼以内（Mali-T860 uniform 够用）、仅 `POSITION/NORMAL/TEXCOORD_0/JOINTS_0/WEIGHTS_0` 属性（JOINTS_0 必须 UNSIGNED_BYTE 0–255、WEIGHTS_0 为 FLOAT 归一化）、无扩展、无 morph；索引成分支持 5123/5125，运行时统一按 `GL_UNSIGNED_INT` 画（需驱动支持 `OES_element_index_uint`）。

## 已知取舍

- 小团子/小机友仍是混元3D 高模减面（约 4.6–6.1MB/只、5.9–8.0 万三角面），远超早期 3000 面 / 1.5MB 规格；奶团猫换成 Vuena CC0 低模后是 0.46MB / 2,452 面（LOD1）。
- 奶团猫没有 3D 道具网格（鱼干/扇子/信封/信纸/汗滴），`mail/open/feed/wave/hot` 只剩猫本身动作 + 2D 爱心/毛线球；小团子/小机友保留全部 3D 道具。
- 贴图为单张 baseColor，无 PBR 金属度/粗糙度；光照是固定方向 Lambert。
- 首次进面板时后台线程解析 GLB（猫 0.46MB 很快；团子/机友约 5MB，实测启动后约 0.7s 首次出 3D 帧），这期间自动先画 2D，解析完成后再切到 3D，不会留空。
- 3D 版姿态与 2D 精灵图并非逐帧一致。
- 小团子/小机友的 `eyeL/eyeR` 不参与蒙皮（没有眨眼），表情固定为模型贴图；节点内的动作和原来一样来自旧动画曲线。
