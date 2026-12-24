# MonitorX 真3D宠物资产（glTF 2.0 / GLB）

运行时由 `app-native/src/com/desk/monitorx/Pet3D.java`（OpenGL ES 2.0 + glTF 核心子集 + GPU 线性混合蒙皮）直接读取，零第三方库、零原生 so，API 23 可用。

## 交付物

| 文件 | 角色 | 顶点 | 三角面 | 大小 |
|---|---|---|---|---|
| `glb/xiaotuanzi.glb` | 小团子（混元3D 高模减面） | 55,245 | 59,366 | 4.58MB |
| `glb/naituanmao.glb` | 奶团猫（混元3D 高模减面） | 70,562 | 75,088 | 5.53MB |
| `glb/xiaojiyou.glb` | 小机友（混元3D 高模减面） | 75,354 | 79,856 | 5.91MB |

合计约 16.0MB，APK 约 15.5MB（打进去的是压缩后的 GLB）。

## 生成流程（`_tools/hy3d/build_pet_glb.py`）

混元 3D 生成的高模 → QEM 减面（保 UV/法线） → 归一化对齐到原角色身体包围盒（Y-up、脚底原点、高约 1.0） → 身体平滑蒙皮（按到各骨骼世界位置的距离衰减混合：armL/armR + ornament，奶团猫另加 tail，其余权重归 root） → 合入原 9 段动画与 6 个道具网格 → 重新打包内嵌贴图与缓冲 → 输出紧凑 GLB。

> 不要按最近邻从旧程序化低模继承权重：两者拓扑/比例不一致，会把脸绑到 `eyeL/eyeR`、腿绑到 `armR` 等，眨眼/摆臂时撕裂叠面。现在的做法是给混元身体做平滑权重（半径按各模型调，单顶点最多 3 个部件骨骼 + root，部件权重上限 0.92，避免边界拉裂）：`xiaotuanzi` armL/armR 0.14、ornament 0.20；`naituanmao` armL/armR 0.14、ornament 0.16、tail 0.20；`xiaojiyou` armL/armR 0.11、ornament 0.16。`eyeL/eyeR` 不参与（混元模型的脸部位置和旧骨骼对不上，绑了会出凹坑）。道具网格仍用原道具骨骼。

```bash
python _tools/hy3d/build_pet_glb.py            # 三只全量重建（依赖 fast_simplification / numpy / Pillow）
python _tools/hy3d/build_pet_glb.py xiaotuanzi # 只重建一只
```

`_tools/hy3d/hy3d_*.glb` 是混元3D 原始高模（源文件，不进 APK）。

## 结构

- 角色：1 个 skin、13 根骨骼（`root` 下挂 `armL/armR/eyeL/eyeR/ornament/tail` + 6 个道具骨骼 `envelope/letter/fish/fan/sweat/extra`），层级深度 1。
- 身体：`root` 带动全身（位移/旋转/缩放），两侧手臂区跟 `armL/armR`、头顶叶芽/天线/耳朵区跟 `ornament`、奶团猫尾巴跟 `tail` 做平滑混合；道具网格各自绑定对应道具骨骼。
- 网格：身体 1 个 primitive + 11–12 个道具 primitive（共 12–13 个 primitive），JOINTS_0 为 UNSIGNED_BYTE、WEIGHTS_0 为 FLOAT、索引 UNSIGNED_INT。
- 贴图：每只 2 张内嵌 PNG —— 角色主贴图 1024×1024（baseColor）+ 信封封蜡爱心小贴图 256×192；其余材质用 `baseColorFactor`。
- 动画：每只 9 段，名称精确 `idle/feed/jump/open/pat/mail/hot/sleep/wave`，每段 2.0 秒、17 关键帧、translation/rotation/scale、LINEAR 插值，首尾姿态一致可无缝循环。
- 道具不用时缩放 0.001 隐藏，对应动画里显形活动。

## 运行时接入（Pet3D.java）

- 渲染层是盖在 `Stage` 之上的透明 `TextureView` + 自建 EGL（不用 SurfaceView，规避整页切换时顶层 SurfaceView 与 HWUI 过渡层的错位）；`Pet3D.VIEW_L=494, VIEW_T=418, VIEW_R=690, VIEW_B=521`（960×540 逻辑舞台），脚底对齐 `FOOT_X=598, FOOT_Y=505`，`BODY_H=72`。
- 背景清成全透明（`glClearColor(0,0,0,0)`），只叠加宠物本体，地毯/阴影/爱心/气泡仍由 2D `Stage` 画。
- **TextureView 透明关键点**：EGL 窗口 Surface 的帧缓冲尺寸取自 SurfaceTexture 的默认缓冲尺寸，必须在 `onSurfaceTextureAvailable` / `onSurfaceTextureSizeChanged` 里先 `SurfaceTexture.setDefaultBufferSize(w,h)` 再建/重建 EGLSurface。否则 SurfaceTexture 停在初始 1×1，画面只有 1 个像素、整体看起来全透明（readPixels 全 0 alpha）。
- 仅在面板页且 `Cfg.pet3d` 打开、模型已加载时显示；音乐/游戏/任务管理/镜像页自动隐藏并暂停 GL 线程。
- 动作放大（运行时）：原动画曲线幅度在副屏上看不出来，`skinMatrices()` 里对 root 缩放 ×1.8、root 小幅旋转 ×1.6、手臂小角度 ×2.6（中角度渐减、大角度保持，避免 wave/jump 的大臂摆变形）、ornament ×2.4、tail ×2.0；`onDrawFrame()` 里再叠一层程序化全身动作（周期整除 2s 循环，首尾无缝）：idle 呼吸 squash-stretch 4.5% + 左右晃约 3°、pat 压扁回弹 + 歪头、feed 点头 8°、wave 摇摆 6° + 轻跳、jump 前倾、mail/open 轻晃、sleep 慢呼吸 + 歪头、hot 快速晃动 4°。
- 回退：`Cfg.pet3d=false`（设置页开关或 `adb shell am start -n com.desk.monitorx/.MainActivity --ez pet3d false --activity-clear-task`）或任一 GLB 解析失败/OpenGL 不可用，`Pet.draw()` 自动回到 2D 动作精灵图。
- 运行时解析器约束（新增资产需满足）：单 skin、≤16 根骨骼、仅 `POSITION/NORMAL/TEXCOORD_0/JOINTS_0/WEIGHTS_0` 属性、无扩展、无 morph；索引用 `GL_UNSIGNED_INT`（需驱动支持 `OES_element_index_uint`）。

## 已知取舍

- 体积/面数超出了早期 3000 面 / 1.5MB 的规格（原低模每只约 300KB / 2800 面），换来更细腻的外形；现在三只合计约 16.0MB。
- 3D 模型本身不含信封/信纸/毛线球等 2D 叠加物，陪玩毛线球与爱心仍由 2D 补画。
- 贴图为单张 baseColor（1024 图集，UV 岛之间有深色接缝/空洞），无 PBR 金属度/粗糙度；光照是固定方向 Lambert。采样必须直接用 glTF UV（`GLUtils.texImage2D` 上传后不要再翻转 V，翻 V 会采到图集接缝，整只变成黑斑/马赛克）；1024 贴图缩到约 110px 渲染需生成 mipmap + 三线性过滤，否则走样。
- 首次进面板时后台线程解析 GLB（约 5MB，实测启动后约 0.7s 首次出 3D 帧），这期间自动先画 2D 精灵图，解析完成后再切到 3D，不会留空。
- 3D 版姿态与 2D 动作精灵图并非逐帧一致，个别动作幅度略有差异。
- 没有做眨眼（`eyeL/eyeR` 的 scaleY 通道未绑定身体顶点）和表情切换，3D 版表情是固定的模型贴图；`pat` 的爱心、`feed` 的咀嚼、`wave` 的摆臂主要靠整套姿态变化 + 道具（鱼干/扇子/信封/信纸/汗滴/天线球）来表现。
