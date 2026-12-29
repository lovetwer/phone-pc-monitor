# 进度文档：3D 宠物 + 养成系统（2026-12-24 夜）

> 接手上一个会话的「3D 宠物半成品」，一路做到养成系统。本文件说明做了什么、卡在哪、还剩什么。
> 所有改动都在 `D:\Project\oldphone-moniter` 工作区，本次随文档一起提交到 GitHub；最终 APK 已装到真机（魅族 U20，Android 6）。

## 一、已完成并真机验证

### 1. 真 3D 宠物运行时（`app-native/src/com/desk/monitorx/Pet3D.java`，新增 ~1000 行）
- 纯 Java、无第三方库、API 23：OpenGL ES 2.0 自建渲染器 + glTF 2.0 / GLB 核心子集解析 + 线性混合蒙皮 + 动画采样。
- `TextureView` + 自建 EGL，透明叠在 Stage 上方，只覆盖宠物舞台；`Pet.draw()` 在 3D 激活时跳过 2D 精灵，2D 气泡/爱心/毛线球保留。
- 贴图 mipmap 三线性；`MainActivity` 用 `FrameLayout(Stage + Pet3D.View)` 合成，`syncPet3D()` 每帧同步动作/倾斜/成长缩放/显隐。
- 设置里加了「3D 宠物」开关（`Cfg.pet3d`）；GL 失败/资产缺失自动回退 2D 精灵。

**修过的 4 个 bug（都有真机截图验证）**
1. 换 TextureView 后整层透明 → `SurfaceTexture` 默认缓冲 1×1，必须 `setDefaultBufferSize(w,h)` 并在尺寸变化时重建 EGLSurface。
2. 小团子/小机友花屏（马赛克脸）→ 片元着色器贴图 V 多翻了一次，采到图集接缝。
3. 换宠物后串贴图 → `texUp[]` 贴图缓存只在 onSurfaceCreated 清，模型切换时没失效。
4. GLSurfaceView 叠层切页错位 → 改用 TextureView（普通硬件纹理，不建独立窗口）。

### 2. 3D 资产（`app-native/assets/pet/glb/*.glb`）
- 三只由混元 3D 生成的高模经脚本流水线处理（`_tools/hy3d/build_pet_glb.py`）：QEM 减面到 ~45k 面、1024 贴图内嵌 PNG、9 段动画（idle/feed/jump/open/pat/mail/hot/sleep/wave）、道具节点（信封/信纸/鱼干/扇子/汗滴）、平滑蒙皮（距离衰减到 arm/ornament/tail 等）。
- 大小：小团子 4.58MB、奶团猫 5.53MB、小机友 5.91MB，合计 ~16MB；APK 从 ~1.5MB 涨到 ~15.5MB。

### 3. 养成系统（`Pet.java`、`PetSheet.java`、`Pet3D.java`、`MainActivity.java`）
> 2026-12-29 更新：已改为**纯电脑事件驱动 + 去掉投喂/饥饿机制**（详情见 `宠物角色设定与动作文档.md` 5.3.1 / 5.4）。下面为最初版本，仅作历史记录。
- 四项数值：饱食（80 起，每小时 -12，投喂 +26）、心情（85 起，每小时 -6，摸头 +7 / 陪玩 +10 / 投喂 +5 / 降温 +5 / 拆信 +3）、亲密度（只涨不掉，初识/熟悉/亲密/挚友）、经验等级沿用 `50 + 等级×30`，心情≥80 经验 ×1.2、饱食<20 ×0.5。
- 时间衰减按真实时间结算（离线补扣，上限 12h）。
- 面板顶栏：饱食(橙) / 心情(绿) / 亲密(粉) 三条迷你条 + 数值；低值变红。
- 点宠物弹「养成卡」：名字、Lv、成长阶段、四项数值+状态、还差多少经验升级、提示语；12s 自动收；开卡时隐藏 3D 层。
- 升级：体型 `1 + 0.045×min(等级-1, 8)`（3D / 2D / 矢量三条路径都生效），升级 1.1s 弹跳 + 12 颗金星，阶段 幼崽期/成长期/活力期/闪耀期；修了升级台词被互动台词覆盖的老 bug。
- 状态联动：饱食<25「肚子饿了」、心情<35「有点低落」、饱食<15 陪玩「没力气玩耍」。

**现版本（2026-12-29）**：无饱食、不衰减、不喊饿、经验不打折；顶栏 `心情 / 亲密` 两条迷你条；养成卡三项数值（心情 / 亲密度 / 经验）；经验全部来自电脑事件（放歌/切歌 +2、来消息 +2、温度报警 +2、拆信 +6）与可选遥控互动；定时主动表演已删除。

### 4. 偶发重影的加固
- 现象：左上角出现一块半尺寸的浅色旧面板重影（下层主面板正常）。
- 结论：未能复现（40 步随机压力序列 + 各种切页/主题/灭屏），形态上更像 Flyme 系统合成残留（旧 GLSurfaceView 版也出现过）。
- 加固：`Stage.onDraw` 尺寸自检重排、`Renderer.requestFullClear()`（主题切换/恢复后整屏铺底）、`Panel` 铬层按 `pxScale` 重烘。

## 二、没做完的（下一步）

### 2.1 动作还不够「像猫」 ← 最高优先级
- 现状：整身程序化呼吸/侧晃/压扁回弹 + 放大后的骨骼小动作。用户反馈：**「还是很僵硬，就身体左右摇摆、上下拉伸，有变形；要像猫的动作，比如睡觉、玩耍」**。
- 用户决定：**换一套现成带骨骼动画的猫模型**。
- 已下载候选资产：`_tools/cat3d/animal_cat.glb`（Vuena「Free Low-Poly Animals (CC0)」，GitHub `Vuena/free-low-poly-animals-cc0`，CC0 1.0，无需署名）：
  - 12 段动画：idle / idle_alt / walk / run / jump / eat / sit / sleep / attack / call / hit / death（30fps，原地）；
  - 19 根骨骼、2 个 LOD、内嵌 2 张 PNG（albedo 326KB + ORM 8.7KB）；风格为 Q 版大头圆眼猫。
  - 下载途径：本机 `raw.githubusercontent.com` 不通，走 `api.github.com` + `Accept: application/vnd.github.raw` 拉下来的（注意）。
- 待做：
  1. 资产接入：贴图缩到 ≤512、归一化到「脚底原点 / 高 1.0 / 朝向 +Z」；当前渲染器 `MAX_JOINTS = 16` 要提到 24（Mali-T860 uniform 上限需实测）；
  2. 动作名映射：idle→idle、feed→eat、jump→jump、sleep→sleep，play→run/jump、pat→sit/idle_alt、wave→call、mail/open→walk/sit、hot→hit（或去掉）；缺的可以用同一 clip 起别名；
  3. 深浅主题/换宠物/切页/养成卡隐藏/2D 回退回归；
  4. 小团子、小机友是否也换（同一个作者的 fox/owl 或 Quaternius 的 Animated Animals 全套 CC0 可选）。
- 候选备选：Quaternius「Ultimate Animated Animal Pack」（CC0，12 动物 × 12 动作）、Carve Cloverwhisker Cats（CC0，4k 三角，1.1MB）。

### 2.2 其他遗留
- 3D 资产体积：三只共 16MB / APK 15.5MB（原规格 3000 面 / 1.5MB）；要压就在 `build_pet_glb.py` 降面数和贴图。
- 没做眨眼/表情切换（当前贴图固定）。
- 设置页「3D 宠物」开关只做了代码路径验证（真机截屏抓不到设置页）。
- `_tools/` 下大量临时文件（含 `muse.zip`、`hy3d/` 原始 40MB 高模等）没清理、没提交。
- 重影若再出现，需要抓 SurfaceFlinger 层信息进一步确认。

## 三、提交清单（本次 commit 含）
- 新增：`app-native/src/com/desk/monitorx/Pet3D.java`、`README-3D宠物资产.md`（重写）、`3D宠物资产与接入规格.md`、`PROGRESS-3D宠物与养成.md`
- 修改：`MainActivity.java`、`Pet.java`、`PetSheet.java`、`Cfg.java`、`SettingsActivity.java`、`build.sh`、`宠物角色设定与动作文档.md`、三只 GLB
- 新增脚本：`_tools/hy3d/build_pet_glb.py`（3D 资产流水线）
- 未提交：`_tools/` 其余临时文件、`_tools/cat3d/`（新猫模型候选，待接入）
