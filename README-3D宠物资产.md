# MonitorX 真3D宠物资产（glTF 2.0 / GLB）

运行时由 `app-native/src/com/desk/monitorx/Pet3D.java`（OpenGL ES 2.0 + glTF 核心子集 + GPU 线性混合蒙皮）直接读取，零第三方库、零原生 so，API 23 可用。

> **默认已切回 2D 精灵动画**：`Cfg.pet3d` 默认 `false`，并在首次启动时用 `pet2dDefault` 标记把旧存档里存过的 `pet3d=true` 一次性迁移成 `false`；设置页「3D 宠物」开关保留可手动再开（打开时会现场后台预解析 GLB）。`Pet.init` 只在 `Cfg.pet3d=true` 时才 `Pet3D.prewarmAsync`。
> 2D 精灵表在 `app-native/assets/pet/sheet/`（3 只 × 9 动作 = 27 张 PNG，`PetSheet.load` 读取）。
>
> 设置页「外观」里有「宠物伙伴」三选一（小团子 / 奶团猫 / 小机友）：选择后写 `monitorx_pet.type`，返回面板时 `MainActivity.onResume → Pet.syncTypeFromPrefs()` 走 `selectPet` 变身动画并持久化；也显示当前选中项。

## 交付物

| 文件 | 角色 | 来源 | 顶点 | 三角面 | 大小 |
|---|---|---|---|---|---|
| `glb/xiaotuanzi.glb` | 小团子 | 混元3D 高模减面 → **Blender 绑骨 + 刷权重 + 手 K 动画** | 55,245 | 59,366 | 3.78MB |
| `glb/naituanmao.glb` | 奶团猫 | 混元3D 高模减面 → **Blender 绑骨 + 刷权重 + 手 K 动画** | 70,562 | 75,088 | 5.14MB |
| `glb/xiaojiyou.glb` | 小机友 | 混元3D 高模减面 → **Blender 绑骨 + 刷权重 + 手 K 动画** | 75,354 | 79,856 | 5.43MB |

合计约 14.3MB。三只现在共用同一套 14 段手 K 动画与事件驱动逻辑，旧版程序化蒙皮资产备份在 `_tools/cat3d/backup_old/{xiaotuanzi,xiaojiyou}.old.bak`（回退直接覆盖即可）。

## 奶团猫（`_tools/cat3d/blender_rig_cat.py`）

**来源**：混元 3D 生成的奶团猫（`_tools/hy3d/hy3d_naituanmao.glb` 原始高模 → `_tools/hy3d/build_pet_glb.py` QEM 减面 + 归一化 + 512×512 主贴图 → `_tools/hy3d/out/naituanmao.glb` 12 primitives）。`blender_rig_cat.py` 的 `SRC_GLB` **必须指向 `_tools/hy3d/out/naituanmao.glb`**，不能指向运行时 `app-native/assets/pet/glb/naituanmao.glb`（后者会被本脚本覆写，第二轮起 11 个道具 primitive 全丢）。改在 **Blender 5.3 里正规绑骨、刷权重、逐段手 K 10 段动作**后导出 GLB。

```bash
blender --background --factory-startup --python _tools/cat3d/blender_rig_cat.py -- --build
python _tools/cat3d/validate_glb.py app-native/assets/pet/glb/naituanmao.glb
```

- `.blend` 工程：`_tools/cat3d/naituanmao_rig.blend`（20 根骨骼、10 个 Action、顶点组可直接打开继续修型/改动作）。
- 骨架 20 根（刚好卡住 `Pet3D.MAX_JOINTS=20`，层级深度 6）：`root → hips → spine → chest → head → earL/earR`，`hips → tail1 → tail2 → tail3`，`chest → armL/armR/legL?`（后腿挂 hips）+ `scarf`，另 5 根道具骨 `envelope/letter/fish/fan/sweat`。
- 权重：区域掩膜 + 贴图颜色采样（薄荷绿围巾/金铃铛精确提权）+ 尾管中心线距离衰减 + 肩部宽过渡防自交，写入 Blender 顶点组，保留前 4 影响并归一化。
- 道具：鱼干/信封/信纸/扇子/汗滴沿用原网格，各自刚性绑到道具骨；rest 与无关动作缩放 0.001 隐藏，对应动作放大显示（导出时节点默认 TRS 为 1，隐藏靠动画 scale 通道）。
- 校验：`_tools/cat3d/validate_glb.py` 覆盖 `Pet3D.java` 的全部解析约束（单 skin、≤20 骨、JOINTS_0 UNSIGNED_BYTE、WEIGHTS_0 FLOAT 归一化、无扩展、≤2 张内嵌贴图且 ≤512px、10 段精确动作名、Y-up 脚底原点高 1.0）。
- 导出后调用 `fix_glb_anim_translation()` 把动画 translation 从 Blender Z-up 局部值 `(x,y,z)` 补转 Y-up `(x,z,-y)`，否则 `jump`/`play` 的起跳会变成前后位移。

**手 K 动作（每段 2.0s / 48 帧循环，首尾一致）**：

| 动画名 | 剧情 | 表现 |
|---|---|---|
| `idle` | 休息呼吸 | 胸腔慢呼吸、歪头、尾巴慢摆、耳微抖 |
| `sleep` | 睡觉蜷缩 | 蹲低团身、低头、尾巴前卷、耳朵耷拉、慢呼吸 |
| `play` | 扑玩/跳舞 | 左右交替扑跳、腾空、歪头甩尾 |
| `feed` | 吃东西 | 鱼干出现、低头咀嚼点头、摇尾（手臂垂放） |
| `pat` | 摸头歪头 | 歪头蹭蹭、耳朵软下来、开心小弹 + 快摇尾 |
| `jump` | 起跳 | 蹲伏 → 腾空 → 落地回弹 |
| `wave` | 扇风降温 | 扇子显现、身体侧摆小跳（手臂垂放） |
| `hot` | 过热 | 蔫蔫低头、耷耳、冒汗滴、急促喘气 |
| `mail` | 叼信张望 | 信封出现、左右张望、小跳 |
| `open` | 拆信 | 撕信封 + 举信纸、开心起跳 |
| `danceA` | 放歌节奏舞 | 左右踏步、点头、甩尾（手臂垂放） |
| `danceB` | 切歌庆祝舞 | 大幅左右蹦跳、转体、耳朵弹（手臂垂放） |
| `notify` | 电脑来消息 | 叼信惊喜起跳、左右张望、快摇尾（手臂垂放） |
| `alarm` | 温度/监控报警 | 惊跳冒汗、耷耳、急促甩尾（手臂垂放） |

**事件驱动（不做定时主动表演）**：`Pet.tickPcEvents()` 监听音乐开始/切歌（**只认歌名 + 歌手变化**；服务端 `mIdx` 是歌词行号、`mLrev` 是歌词版本号，播放中不停变，不能当切歌信号；`hold=true` 的假暂停帧也不触发）轮换播 `danceA`/`danceB`/`play`；`isHot()` 越线或来消息含「报警/告警/温度过高/过热/警告」（或 `kind=alarm`）播 `alarm`；`onNotify()` 先播 `notify` 再接 `mail → open` 拆信回应。这些事件同时自动加经验/心情/亲密度（单次切歌 = 跳一次舞、经验 +2）。养成已去掉饱食/饥饿：数值不衰减、经验不打折、顶栏只显示 `心情 / 亲密`，养成卡为 `心情 / 亲密度 / 经验` 三项。

旧版程序化蒙皮资产备份在 `_tools/cat3d/naituanmao_procedural.bak.glb`（需要回退直接覆盖即可）。

## 小团子 / 小机友（`_tools/cat3d/blender_rig_pet.py`）

与奶团猫同一套 Blender 正规流程（导入混元减面源 → 绑骨 → 程序化刷权重 → 共用 `build_actions_v2` 的 14 段手 K 动画 → 导出 + `fix_glb_anim_translation`），按模型配置骨骼与权重：

```bash
blender --background --factory-startup --python _tools/cat3d/blender_rig_pet.py -- --model xiaotuanzi --build
blender --background --factory-startup --python _tools/cat3d/blender_rig_pet.py -- --model xiaojiyou  --build
blender --background --factory-startup --python _tools/cat3d/blender_rig_pet.py -- --model xiaotuanzi --poses   # 14 段姿态快速预览（Workbench，pv_<model>_<clip>_<a|b>.png）
python _tools/cat3d/validate_glb.py _tools/cat3d/xiaotuanzi_blender.glb
python _tools/cat3d/_tile.py xiaotuanzi sheet_xtz.png   # 姿态联系表
```

- 源文件仍是 `_tools/hy3d/out/<model>.glb`（混元减面源，12/13 primitives；**不要**指向运行时目录，会被覆写）。产物：`_tools/cat3d/<model>_rig.blend`、`<model>_blender.glb`，复制到 `app-native/assets/pet/glb/<model>.glb`。
- **小团子**（17 骨）：`root→hips→spine→chest→head→{earL,earR,scarf(头顶叶子)}`，`chest→{armL,armR}`，`hips→{legL,legR}` + 5 根道具骨。无尾巴。纵向柔和分层（软体过渡带较宽）、双耳按 y>0.66 且排除叶子区域、叶子单独跟 `scarf` 骨、短手 ARM_W=0.62、短脚按 x 分左右。
- **小机友**（15 骨）：`root→hips→spine→chest→head`，`head→{armL,armR(两侧圆盘),scarf(天线)}`，`hips→{legL,legR}` + 5 根道具骨。无耳无尾。整只盒子权重归 `head`（头骨 head 放在盒底 y=0.24，转动时整盒倾斜，不弯折屏幕脸）；天线细杆跟 `scarf`，顶部灯球是独立 primitive（`warn` 材质）刚性绑到 `scarf`（导出多一个 `Extra_01` 网格节点）；侧面圆盘 ARM_W=0.80。
- 道具 primitive 与奶团猫布局一致：小团子 prim1..11、小机友 prim2..12 按 信封(2)/信纸(2)/鱼干(3)/扇子(3)/汗滴(1) 映射到 5 根道具骨；小机友 prim1 是天线灯球。
- 校验：`validate_glb.py` 两只均 PASS（小团子 17 骨、小机友 15 骨，14 段动画齐全）。小机友导出后 `meshes[0]` 是 `Extra_01` 灯球，validator 的 body bbox 检查会报一条 `body height/origin off spec` WARN，属检查脚本按 `meshes[0]` 取身体的假设，实际 `PetBody` 包围盒仍为 `[-0.36,0,-0.3]~[0.36,0.96,0.3]`，不影响运行时。
- 真机（魅族 U20）已验证：小团子 / 小机友 3D 待机、切歌跳舞、来信 `notify→mail→open`、陪玩 `play`、报警均正常，倾斜姿态下耳/叶/圆盘/天线无破面（`shots/xtz_dance_grid.png`、`xtz_msg_grid.png`、`xjy_dance_grid.png`、`xjy_msg_grid.png`、`xjy_play_alarm_grid.png`、`zoom_both.png`）。

## 旧版程序化蒙皮（`_tools/hy3d/build_pet_glb.py`，已弃用，仅作源模型生成记录）

混元 3D 生成的高模 → QEM 减面（保 UV/法线） → 归一化对齐到原角色身体包围盒（Y-up、脚底原点、高约 1.0） → 身体平滑蒙皮（按到各骨骼世界位置的距离衰减混合：armL/armR + ornament，其余权重归 root） → 合入原 9 段动画与 6 个道具网格 → 重新打包内嵌贴图与缓冲 → 输出紧凑 GLB。

```bash
python _tools/hy3d/build_pet_glb.py            # 三只全量重建（依赖 fast_simplification / numpy / Pillow）
python _tools/hy3d/build_pet_glb.py xiaotuanzi # 只重建一只
```

`_tools/hy3d/hy3d_*.glb` 是混元3D 原始高模（源文件，不进 APK）。
> 注意：`build_pet_glb.py` 以前也被用来生成奶团猫；现在奶团猫改由 `_tools/cat3d/build_cat_glb.py` 生成，别再把 hy3d 的猫覆盖回去（`peer_orig/naituanmao.glb` 仍可作旧资产参考）。

## 结构（小团子 / 小机友）

- 角色：1 个 skin、17 根（小团子）/ 15 根（小机友）骨骼，层级深度 6，详见上文 `blender_rig_pet.py`。
- 网格：身体 1 个 primitive + 11 个道具 primitive（小机友另有 1 个天线灯球 primitive），JOINTS_0 为 UNSIGNED_BYTE、WEIGHTS_0 为 FLOAT 归一化。
- 贴图：每只 2 张内嵌 PNG —— 角色主贴图 512×512（baseColor）+ 信封封蜡爱心小贴图 256×192；其余材质用 `baseColorFactor`。
- 动画：每只 14 段，名称精确 `idle/feed/jump/open/pat/mail/hot/sleep/wave/play/danceA/danceB/notify/alarm`，每段 2.0 秒、48 帧、LINEAR 插值，首尾姿态一致可无缝循环。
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

- 三只都是混元3D 高模减面（3.8–5.4MB/只、5.9–8.0 万三角面），远超早期 3000 面 / 1.5MB 规格；三只均已 Blender 重绑、共用 14 段手 K 动画（未再二次降面）。
- 3D 道具（鱼干/扇子/信封/信纸/汗滴）保留并由道具骨驱动；`pat` 的爱心、陪玩毛线球仍由 2D 层补画。
- 贴图为单张 baseColor，无 PBR 金属度/粗糙度；光照是固定方向 Lambert。
- 首次进面板时后台线程解析 GLB（三只约 3.8–5.4MB，实测启动后约 0.7s 首次出 3D 帧），这期间自动先画 2D，解析完成后再切到 3D，不会留空。
- 3D 版姿态与 2D 精灵图并非逐帧一致。
- 小团子/小机友没有 `eyeL/eyeR` 骨骼（无眨眼），表情固定为模型贴图；小机友没有耳/尾骨，对应动画键位自动忽略，靠整盒倾斜 + 天线 + 侧面圆盘表达情绪。
