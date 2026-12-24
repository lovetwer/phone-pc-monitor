# MonitorX 宠物素材接入说明（v2 返工版）

按《宠物角色设定与动作文档.md》与 2026-12-24 返工要求重做。生成方式为程序化矢量绘制 + 参数动画（非 AI 视频切段、非白底抠图），透明通道从源头输出。

## 目录

```
pet-assets/                 # 整套演示（9 动作连播，约 18 秒，不进 APK）
  xiaotuanzi-actions.webp   # 透明底动图
  naituanmao-actions.webp
  xiaojiyou-actions.webp
clips/                      # 进 APK 的单动作素材，每只 9 段，共 27 段
  xiaotuanzi-{idle,jump,wave,mail,open,feed,pat,hot,sleep}.webp
  naituanmao-{idle,jump,wave,mail,open,feed,pat,hot,sleep}.webp
  xiaojiyou-{idle,jump,wave,mail,open,feed,pat,hot,sleep}.webp
tools/
  make_pets.py              # 生成脚本（改动作/形象后重跑即可）
  check_assets.py           # 自查脚本（alpha/四角/尺寸/bbox）
preview-grid-dark.png       # 27 段中帧叠深墨绿 #1E2722 预览拼图
```

替换到仓库时：把 `clips/` 下 27 个 WebP 放到 `app-native/assets/pet/`（替换旧 27 段 MP4 + 3 张白底 WebP，旧文件删除），本 README 放仓库根目录。`pet-assets/` 演示文件可不进仓库/APK。

## 素材规格（27 段统一）

- 格式：透明底动图 WebP（`webp_anim`，真 alpha，背景 alpha=0，四角 alpha=0）
- 尺寸：360×360；角色本体高约占画面 62%~68%（叶子/耳朵/天线/粒子在本体之外），中心一致，脚底固定在距底边约 10% 处，脚下椭圆软阴影为半透明 alpha
- 时长/帧率：每段 24 帧 × 83ms ≈ 1.99 秒，约 12fps，无限循环，首尾姿态衔接（参数正弦动画，idle 呼吸无缝）
- 单文件约 260~430KB，27 段合计约 8.6MB

## 动作对照

| 动作 | 内容 |
|---|---|
| idle | 呼吸起伏 + 眨眼（相位 70%~79%），无缝循环 |
| jump | 原地轻蹦两下 |
| wave | 右手抬起挥手 + 轻歪头 |
| mail | 双手抱完整白底绿边信封（粉爱心封蜡）兴奋蹦跳 |
| open | 信封拆开、信纸展开上浮、^ ^ 笑、爱心飘出 |
| feed | 小鱼干从右侧飞入嘴边（前半段），后半段小口咀嚼 |
| pat | 闭眼 ^ ^、轻微压扁回弹（纵向约 -5.5%）、头顶爱心 |
| hot | 右手小纸扇往复扇、> < 眯眼、脸红、两侧蓝汗滴；小机友天线灯橙红 |
| sleep | 闭眼弯线、头一点一点、右上 3 个渐隐 Z（仅此段有 Zzz） |

## 接入建议

1. `app-native/build.sh` 打包 `assets/`（接入方处理）。
2. `Pet.java` 主体绘制换成按状态播放对应 WebP（mode 6→mail、5→open、3→hot、1→sleep、0→idle/jump/wave 轮换；遥控 feed→feed、pat→pat、play 可暂用 jump、cool 可暂用 wave 或 idle），气泡、自动拆信、电脑遥控逻辑保留。
3. Android 6.0（API 23）原生不支持动图 WebP 解码，需用 Fresco/Glide 等库或预解码序列帧；静态 WebP 透明图 API 14+ 支持。接入时请确认解码方案。

## 自查结果（提交前已做）

- Pillow 逐帧检查 27 段全部帧：alpha 最小值均为 0，四角 alpha 均为 0，无伪透明。
- 27 段中帧叠深墨绿 #1E2722 目测：无白色方框、无黑斑、无白边，奶团猫奶油白身体完整，小团子无高光黑洞。
- 逐段抽首/中/尾三帧对照验收表：mail 三只均抱完整信封；open 信纸展开；feed 小鱼干入嘴、无信纸、嘴不大张；pat 无小鱼干、不过度压扁；hot 有扇子汗滴眯眼、小机友天线橙红、无 Zzz；sleep 有 Zzz、无汗滴；非 sleep 段无 Zzz。
- 9 段首帧拼图：角色大小与脚底高度对齐（同一绘制基准）。

## 已知瑕疵

- 画风为扁平矢量手绘风，与上一版 AI 生成形象不完全一致（小团子偏水滴/梨形、奶团猫围巾较直、小机友为方圆机身），但三只配色与标志物按角色文档：小团子薄荷渐变+头顶小叶子、奶团猫奶油白+薄荷围巾金铃铛+尾巴、小机友屏幕脸荧光表情+天线灯。
- 单文件体积偏大（约 260~430KB/段，合计约 8.6MB），因整身运动导致帧间差异大；如需瘦身可降质量或改 PNG 序列帧+运行时合成。
- play（毛线球）、cool（降温光环）、升级撒星等次要动作未单独出素材，接入时可用 jump/wave 暂代或后续补。
- 动作幅度偏克制（为保证循环与不串道具），兴奋感弱于 AI 视频版。
