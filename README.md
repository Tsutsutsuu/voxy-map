# Voxy Map

<p align="left"><img src="img/icon.png" width="112" alt="Voxy Map icon"></p>

**[English](#voxy-map)** | [简体中文](#简体中文)

> ***What you see is what you get*** — the map draws exactly as far as you can see.
> Voxy Map turns Voxy's existing LOD data into a real-time fullscreen map: **no chunk loading, no world generation** — the world you can see becomes a 3D terrain map.

Client-side only. **Fabric 26.2 · Fabric 26.1.2 · NeoForge 1.21.1.**

Works best together with **Voxy SeedGen** — it pre-generates distant terrain from the world seed, so even places you never actually loaded can be drawn on the map:
<https://modrinth.com/mod/voxy-seedgen>

![Preview](img/preview.png)

## Why Voxy Map

- **Real block colours** — the map can now be drawn in each block's actual colours, and this is the default style; for now only vanilla blocks are covered, mod support is planned.
- **See the whole world at a glance** — the map is built directly from the LOD data Voxy has already stored, so opening it shows the entire explored world at once; nothing is loaded or generated while the map is open, and newly explored areas appear on the map as you play.
- **Opens fast, runs well** — the first open takes a few seconds, and each world keeps its own cache, so afterwards (even after restarting the game) it opens almost instantly; while the map is open, world rendering is paused so the frame rate goes to the map.
- **An immersive 3D map** — GPU-rendered voxel terrain at a true 1:1 scale: middle-click switches, drag to orbit, scroll to zoom; it updates live, stays smooth, and 2D/3D switch seamlessly.
- **Waypoints, built in and Xaero-compatible** — Voxy Map keeps its own waypoints per save and dimension (right-click the map to add one, the bottom-left **Waypoints** button opens the manager/editor). When Xaero's Minimap is installed its waypoints also appear in the same manager with an amber **XAERO** badge and can be edited, hidden or deleted there through Xaero; on the map they carry a thin amber ring.
- **Works with your pack** — Fabric 26.2 / 26.1.2 and NeoForge 1.21.1; supports Voxy SeedGen, terrain mods and biome mods; 9 languages; built-in waypoints plus Xaero's Minimap waypoints.
- **Looks good and is easy to tune** — seven palettes (default: the 200-colour **Block colours** material palette), contours, hillshade, water-depth shading, biome borders and labels, a right-click menu (copy / teleport / export PNG), per-world memory, and an in-game config screen where every option is explained.

## Screenshots

### 3D mode

![3D mode 0](img/en_12.png)

![3D mode 1](img/en_13.png)

![3D mode 2](img/en_14.png)

![3D mode 3](img/en_15.png)

### 2D mode

Using the **Tectonic mod**'s "i use voxy btw" preset terrain, Voxy SeedGen distance 382 chunks, yellow box = real render distance:

![Fullscreen map far (Tectonic terrain)](img/en_11.png)

**Vanilla terrain**, Voxy SeedGen distance 382 chunks, yellow box = real render distance:

![Fullscreen map far (vanilla terrain)](img/en_9.png)

**Vanilla terrain**, Voxy SeedGen distance 382 chunks, yellow box = real render distance:

![Fullscreen map far (vanilla terrain)](img/en_1.png)

Close-up: contours, hillshade, water-depth shading, biome borders and labels:

![Fullscreen map close-up (vanilla terrain)](img/en_2.png)

### Config screen

![Config screen](img/en_7.png)

### Six palettes

Using the **Tectonic mod**'s "i use voxy btw" preset terrain, Voxy SeedGen distance 382 chunks, yellow box = real render distance (natural / gradient / GMT / nautical / gradient-turbo / gradient-soft):

![Six palettes (Tectonic terrain)](img/1.png)

## Quick start

| Build | Install |
| --- | --- |
| Fabric 26.2 | Fabric 26.2 + Fabric API + [Voxy](https://modrinth.com/mod/voxy) |
| Fabric 26.1.2 | Fabric 26.1.2 + Fabric API + [Voxy](https://modrinth.com/mod/voxy) |
| NeoForge 1.21.1 | NeoForge 21.1.224+ + [Voxy](https://modrinth.com/mod/voxy) + [Roxy](https://modrinth.com/mod/roxy) + Sodium |

- Download the matching jar from [Releases](https://github.com/Tsutsutsuu/voxy-map/releases), drop it into `mods/`, launch the game and press **N**.
- The first open takes about 10–20 s depending on the explored area; after that each world is cached and reopens in 1–2 s, and opening/closing inside one session is instant.

## Controls

| Action | Default |
| --- | --- |
| Open / close map | `N` |
| Re-centre on the player | `Space` |
| Zoom | Mouse wheel |
| Pan | Hold left mouse button and drag |
| Switch 2D ↔ 3D | Middle-click, or the **3D** button at the top-right |
| Orbit the 3D camera | Hold middle mouse button and drag |
| Map menu | Right mouse button (copy coordinates / teleport / add waypoint / export PNG / add a Xaero waypoint) |
| Waypoint manager | Bottom-left **Waypoints** button; **Add here** creates a waypoint at the player. No extra key binding. |
| Toggle player track | Bottom-left **track** button |
| Debug panel | `Q` |
| Close | `Esc` |

## Compatibility

- **9 languages**: English, 简体中文, 繁體中文, 日本語, Русский, Deutsch, Français, Español, Português (BR); all text is translatable, so resource packs can override or add languages.
- **Terrain mods**: the sea level and colour range are read from the world's actual data, so custom terrain keeps the right coastline and colour spread (the screenshots use Tectonic terrain).
- **Biome mods**: biome names and borders come from the data stored for the world, and modded biomes follow the game language.
- **Xaero's Minimap (optional)**: Voxy Map's own waypoints work without it. With it installed, Xaero's waypoints are listed in Voxy Map's manager with an amber **XAERO** badge and their set name; you can add one from the right-click menu or the manager, and edit/hide/delete normal Xaero waypoints there (saved through Xaero itself, respecting Xaero's editing setting). Disabled Xaero waypoints appear as hidden.
- **NeoForge 1.21.1 + Roxy**: use **Voxy SeedGen 0.3.0**, not 0.3.1. SeedGen 0.3.1 targets native Voxy 0.6.0; under Roxy's translated Voxy 0.2.16 its mixins read `sectionRenderDistance` as `int` (Roxy exposes `float`) and expect different `saveSection`/`Logger` signatures, so loading terrain crashes. SeedGen 0.3.0 works with Roxy + Voxy 0.2.16.
- Client-side only — nothing needs to be installed on the server.

## Configuration

Everything is in the in-game config screen, and every option is explained there. You can also edit the file directly: Fabric `config/voxymap-client.json`, NeoForge `config/voxymap-client.toml`. The config only sets defaults for new worlds; each world remembers its own palette, overlays, map scale and zoom.

The complete option list is in **[TECHNICAL.md](TECHNICAL.md#config-reference)**.

## FAQ

- **The map only covers part of the world / the edges are black?** Voxy is missing (NeoForge also needs Roxy), or SeedGen is not installed and the map only covers what Voxy actually stored. Black edges mean "no data", not a rendering error.
- **Stuck on "loading terrain" on NeoForge 1.21.1?** If Voxy SeedGen 0.3.1 is installed alongside Roxy, replace it with **Voxy SeedGen 0.3.0**: 0.3.1 targets native Voxy 0.6.0 and crashes under Roxy's translated Voxy 0.2.16. Also make sure Voxy, Roxy and Sodium are all present.
- **The map looks wrong right after opening, or some areas do not appear?** It corrects itself once loading finishes; if it still looks wrong, click **Refresh** in the bottom-right corner.
- **Frame rate feels low?** Keep `skipWorldRender` on (it is by default); turning off the biome overlay or using a coarser map scale also helps.
- **Only part of the map's tiles show up?** This is most likely the VRAM budget; adjust it in the config screen to match your GPU's memory.

## Known limitations

- Currently overworld only — the Nether and the End are not drawn.
- Biomes are matched by registry name, so identically named biomes from different mods may rarely collide.

Implementation details, the full option list and build instructions: **[TECHNICAL.md](TECHNICAL.md)**.

## Support

- Issues and suggestions: <https://github.com/Tsutsutsuu/voxy-map/issues>
- Map data: [Voxy](https://modrinth.com/mod/voxy) · distant pre-generation: [Voxy SeedGen](https://modrinth.com/mod/voxy-seedgen)

## License

MIT — see [LICENSE](LICENSE). Icon and screenshots © Tsutsutsuu.

---

# 简体中文

<p align="left"><img src="img/icon.png" width="112" alt="Voxy Map 图标"></p>

[English](#voxy-map) | **[简体中文](#简体中文)**

> ***所见即所得*** —— 能看多远，地图就画多远。
> 直接把 Voxy 已有的 LOD 数据变成一张实时地图：**不加载区块、不生成地形**，能看到的世界就是一张 3D 地图。

纯客户端模组，支持 **Fabric 26.2 · Fabric 26.1.2 · NeoForge 1.21.1**。

配合 **Voxy SeedGen** 使用效果最佳 —— 它按世界种子预生成远景数据，就算没有真正加载过区块，也能绘制地图：
<https://modrinth.com/mod/voxy-seedgen>

![预览图](img/preview.png)

## 亮点

- **新的按方块实际颜色着色** —— 现在已经支持按照方块实际颜色绘制地图，已经设为默认配置，暂时只支持原版方块，Mod支持计划中。
- **一眼看完整张地图** —— 地图直接用 Voxy 已经存下的 LOD 数据构建，打开就是整片探索过的世界；开图期间不加载、不生成任何东西，之后探索到的新区域也会实时出现在地图上。
- **开得快，性能好** —— 首次打开几秒出图，每个世界都有自己的缓存，之后（包括重启游戏后）几乎秒开；开图时世界渲染会暂停，帧率全留给地图。
- **沉浸式的 3D 地图** —— GPU 渲染、按真实 1:1 渲染的体素地形：中键拖动就能切换；拖动环绕、滚轮缩放，实时刷新，性能好。2D 模式和 3D 模式之间无缝切换。
- **自带路径点，也兼容 Xaero** —— Voxy Map 自带独立路径点，每个存档的每个维度分开保存（地图右键即可添加；左下角「路径点」按钮打开管理器/编辑器）。安装 Xaero's Minimap 后，Xaero 路径点也会出现在同一个管理器里，带琥珀色 **XAERO** 徽标，可在其中通过 Xaero 编辑、隐藏或删除；地图上的 Xaero 标记额外带细琥珀色外圈。
- **兼容你的整合包** —— Fabric 26.2 / 26.1.2 与 NeoForge 1.21.1 都能用；支持 Voxy SeedGen、地形模组和群系模组；9 种语言；自带路径点并支持 Xaero's Minimap 路径点。
- **好看也好调** —— 7 套配色（默认：**方块颜色**的 200 色材质色表）、等高线、山体阴影、水深着色、群系边界与标签、右键菜单（复制 / 传送 / 导出 PNG）、每个世界独立记忆，以及每项都有说明的游戏内配置屏。

## 截图

### 3D 模式

![3D模式-0](img/zh_12.png)

![3D模式-1](img/zh_13.png)

![3D模式-2](img/zh_14.png)

![3D模式-3](img/zh_15.png)

### 2D 模式

使用 **Tectonic Mod** 的 "i use voxy btw" 预设地形，Voxy SeedGen 距离 382 区块，黄色框为真实渲染距离：

![全屏地图远景（Tectonic 地形）](img/zh_11.png)

**原版地形**，Voxy SeedGen 距离 382 区块，黄色框为真实渲染距离：

![全屏地图远景（原版地形）](img/zh_9.png)

**原版地形**，Voxy SeedGen 距离 382 区块，黄色框为真实渲染距离：

![全屏地图远景（原版地形）](img/zh_1.png)

近景细节：等高线、山体阴影、水深着色、群系边界与标签：

![全屏地图近景（原版地形）](img/zh_2.png)

### 配置界面

![配置界面](img/zh_7.png)

### 6 种配色

使用 **Tectonic Mod** 的 "i use voxy btw" 预设地形，Voxy SeedGen 距离 382 区块，黄色框为真实渲染距离（自然地形 / 渐变 / GMT / 航海 / 彩虹渐变 / 柔和渐变）：

![6 种配色对比（Tectonic 地形）](img/1.png)

## 快速开始

| 构建 | 需要安装 |
| --- | --- |
| Fabric 26.2 | Fabric 26.2 + Fabric API + [Voxy](https://modrinth.com/mod/voxy) |
| Fabric 26.1.2 | Fabric 26.1.2 + Fabric API + [Voxy](https://modrinth.com/mod/voxy) |
| NeoForge 1.21.1 | NeoForge 21.1.224+ + [Voxy](https://modrinth.com/mod/voxy) + [Roxy](https://modrinth.com/mod/roxy) + Sodium |

- 从 [Releases](https://github.com/Tsutsutsuu/voxy-map/releases) 下载对应 jar，放进 `mods/`，启动游戏，按 **N**。
- 首次打开约 10–20 秒（取决于探索范围）；之后每个世界有缓存，重开 1–2 秒，同一游戏进程内反复开关是瞬时的。

## 操作

| 操作 | 默认键 |
| --- | --- |
| 打开 / 关闭地图 | `N` |
| 对准玩家 | `Space` |
| 缩放 | 鼠标滚轮 |
| 平移 | 按住鼠标左键拖拽 |
| 2D ↔ 3D 切换 | 中键短按，或右上角 **3D** 按钮 |
| 3D 环绕 / 旋转 | 按住鼠标中键拖拽 |
| 地图菜单 | 鼠标右键（复制坐标 / 传送 / 添加路径点 / 导出 PNG / 在 Xaero 添加路径点） |
| 路径点管理器 | 左下角「路径点」按钮；「在此新增」在玩家位置创建路径点。不新加快捷键。 |
| 显示 / 隐藏轨迹 | 左下「轨迹」按钮 |
| 调试面板 | `Q` |
| 关闭地图 | `Esc` |

## 兼容性

- **9 种语言**：English、简体中文、繁體中文、日本語、Русский、Deutsch、Français、Español、Português (BR)；所有文本都可翻译，资源包可以覆盖或新增语言。
- **地形模组**：海平面与高度色带都按世界实际数据来，自定义地形也能保持正确的海岸线和配色层次（截图使用 Tectonic 地形）。
- **群系模组**：群系名称与边界来自世界存下的数据，模组群系会跟随游戏语言显示。
- **Xaero's Minimap（可选）**：不装也能使用 Voxy Map 自带路径点。安装后，Xaero 路径点会连同所属集合显示在 Voxy Map 管理器中，带琥珀色 **XAERO** 徽标；可从右键菜单或管理器添加，也可在管理器中编辑、隐藏或删除普通 Xaero 路径点（通过 Xaero 自身保存并遵循其编辑权限设置）。被停用的 Xaero 路径点显示为已隐藏。
- **NeoForge 1.21.1 + Roxy**：请使用 **Voxy SeedGen 0.3.0**，不要用 0.3.1。0.3.1 面向原生 Voxy 0.6.0；在 Roxy 翻译的 Voxy 0.2.16 下，它的 mixin 按 `int` 读取 `sectionRenderDistance`（Roxy 为 `float`），且 `saveSection`/`Logger` 签名也不同，加载地形会崩溃。0.3.0 与 Roxy + Voxy 0.2.16 可用。
- 纯客户端模组，不需要安装在服务端。

## 配置

所有选项都在游戏内配置屏里，每项都有说明。也可以直接编辑配置文件：Fabric 为 `config/voxymap-client.json`，NeoForge 为 `config/voxymap-client.toml`。配置只决定新世界的默认值，每个世界会记住自己的配色、叠加层、地图比例与缩放。

完整选项说明见 **[TECHNICAL.md](TECHNICAL.md#配置参考)**。

## 常见问题

- **地图只覆盖了一部分 / 边缘是黑的？** 没装 Voxy（NeoForge 还需要 Roxy），或者没装 SeedGen，地图只覆盖 Voxy 已存下的数据——黑边是「没有数据」，不是渲染错误。
- **NeoForge 1.21.1 卡在「加载地形」？** 如果同时装了 Roxy 和 Voxy SeedGen 0.3.1，请把 SeedGen 换成 **0.3.0**：0.3.1 面向原生 Voxy 0.6.0，在 Roxy 翻译的 Voxy 0.2.16 下会崩溃。也确认 Voxy、Roxy、Sodium 都已安装。
- **刚打开地图时有错误？某些区块加载不出来？** 等加载完之后会自动修正，如果还是没修正，点右下角刷新就好。
- **帧率偏低？** 保持 `skipWorldRender` 开启（默认就是开）；关闭群系叠加、把地图比例调粗也能减负。
- **只能显示一部分地图瓦片？** 大概率是显存预算的限制原因，可以根据自己显存容量在配置界面调整。

## 已知限制

- 暂时仅支持主世界——下界、末地不绘制。
- 群系按注册名匹配，不同模组的同名群系极少情况下可能显示错误。

实现细节、完整配置表与构建方式见 **[TECHNICAL.md](TECHNICAL.md)**。

## 支持

- 问题与建议：<https://github.com/Tsutsutsuu/voxy-map/issues>
- 地图数据来自 [Voxy](https://modrinth.com/mod/voxy)；远景预生成来自 [Voxy SeedGen](https://modrinth.com/mod/voxy-seedgen)。

## 许可证

MIT，详见 [LICENSE](LICENSE)。图标与截图 © Tsutsutsuu。
