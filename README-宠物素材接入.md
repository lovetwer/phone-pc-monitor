# MonitorX 宠物素材包

三只宠物全套动作素材，按《宠物角色设定与动作文档.md》生成，白底居中、Q版治愈扁平矢量风。

## 文件

- `pet-assets/`：三只整套 20 秒动作（mp4 + webp 动图）
  - `xiaotuanzi-actions.*` 小团子
  - `naituanmao-actions.*` 奶团猫
  - `xiaojiyou-actions.*` 小机友
- `clips/`：按动作切好的单动作循环片段（360×360 mp4，无声），每只 9 段：
  - `idle` 待机呼吸眨眼 / `jump` 轻蹦 / `wave` 挥手
  - `mail` 抱信蹦跳 / `open` 拆信开心 / `feed` 吃小鱼干
  - `pat` 摸头 / `hot` 扇扇子过热 / `sleep` 打瞌睡

## 接入建议

1. 把 `clips/` 放进 `app-native/assets/pet/`（或服务端 `server-cs/web/pet/`）。
2. `Pet.java` 按状态选片段：mode 6→mail、mode 5→open、mode 3→hot、mode 1→sleep、mode 0→idle/jump/wave 轮换；遥控 feed→feed、pat→pat。
3. 用 `MediaPlayer` + `SurfaceView`/`TextureView` 循环播放对应片段，替换 Canvas 手绘主体；气泡、顶栏、粒子保留现有绘制。
4. 台词按角色文档第 6 节改成三只各说各的。

## 已知瑕疵

- 小团子开头几秒角色偏小、吃鱼干嘴张得大。
- 奶团猫摸头段不明显，结尾睡觉带汗滴。
- 小机友抱信段提前飘 Zzz。
- 切分时段为约略值，接入时可微调起止秒。
