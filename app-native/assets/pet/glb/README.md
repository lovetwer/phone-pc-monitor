# MonitorX 真3D宠物资产（glTF 2.0 / GLB）

按 `3D.md` 规格程序化建模生成（Python 低多边形几何拼装 + 骨骼蒙皮动画，非图片、非贴图烘焙）。

## 交付物

| 文件 | 角色 | 大小 | 三角面 |
|---|---|---|---|
| `glb/xiaotuanzi.glb` | 薄荷小团子（叶芽、ω嘴、粉腮红） | 269KB | 1938 |
| `glb/naituanmao.glb` | 奶团猫（三角耳、薄荷围巾、金铃铛、上翘尾） | 313KB | 2812 |
| `glb/xiaojiyou.glb` | 小机友（深墨绿屏幕脸、荧光眼嘴、天线灯） | 277KB | 1950 |

合计 859KB。`preview.png` 为三只正面+35°侧面在深墨绿 `#1E2722`（上排）与白底（下排）的软件渲染预览。

## 规格自查（`tools/check_and_preview.py` 实测 + pygltflib 独立解析）

- 格式：glTF 2.0 二进制 GLB，自包含；无 `extensionsUsed/extensionsRequired`（无 Draco、无 KHR 扩展）、无 morph、无相机/灯光节点。
- 坐标：Y-up、朝向 +Z、脚底原点；高度实测 y=[0.000, 0.998~1.000]，归一 1.0。
- 面数 ≤2812（上限 3000）；骨骼 13 根（上限 24），层级深度 1（上限 6），单顶点 1 个权重（上限 4），权重和=1。
- 贴图：每只 1 张 256×192 PNG 内嵌 bufferView（信封正面爱心封蜡），无外部 URI；其余材质 `pbrMetallicRoughness.baseColorFactor`，配色按角色文档色板。
- 动画：每只 9 段，名称精确 `idle/feed/jump/open/pat/mail/hot/sleep/wave`，每段 2.0 秒、17 关键帧、仅 translation/rotation/scale、LINEAR 插值；全通道首尾姿态差实测 0，循环无跳变。
- 道具为模型内独立节点（各自 mesh + 骨骼）：信封 `envelope`、信纸 `letter`、小鱼干 `fish`、扇子 `fan`、汗滴 `sweat`、小机友过热橙红天线球 `extra`。不用时 scale=0.001 隐藏（绑定姿态亦隐藏），对应动画中显形活动：mail 抱信蹦、open 信纸升起、feed 鱼干飞入咀嚼、wave/hot 扇扇子、hot 汗滴+天线变橙红。
- 单文件 ≤313KB（上限 1.5MB），合计 859KB（上限 4MB）。

## 骨骼结构

`root`（身体）下挂 `armL/armR/eyeL/eyeR/ornament/tail` 与 6 个道具骨骼，共 13 根。顶点按部件刚性绑定到对应骨骼（权重 1.0），端侧线性混合蒙皮可直接跑。眼睛独立骨骼用于眨眼/眯眼（scale Y）。

## 已知瑕疵（如实）

- 低多边形硬边风，曲面有明显分面，与 2D 版柔和矢量风不完全一致；副屏小窗口下不明显。
- 奶团猫尾巴为球链拼装，近看有珠串感；围巾为圆环近似。
- 小机友机身为盒体+椭球盖，圆角过渡生硬。
- 表情变化靠眼睛缩放近似（眨眼/眯眼），无 `^ ^` 月牙眼形态切换；嘴型固定。
- 预览图为软件画家算法渲染，小机友侧面屏幕有对角线伪影，GL 深度缓冲下无此问题。
- 未在真实 glTF 查看器/Android 端侧实测，仅 pygltflib 解析 + 自写校验通过。

## 重新生成

```bash
python3 tools/make_glb.py            # 生成 glb/
python3 tools/check_and_preview.py   # 规格自查 + preview.png
```
