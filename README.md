# LumenPreview (Multi-Version)

纯客户端（Client-Only）实时光照预测与渐变热力膜模组，无需服务端安装，零网络包、零 Mixin。

## 分支与版本说明
`main` 默认分支指向最新维护版本（当前为 **Forge 1.21.1**）：

| 分支 | 加载器 | Minecraft | Java | 构建产物 |
| --- | --- | --- | --- | --- |
| `main` / `forge-1.21.1` | Forge `52.1+` | `1.21.1` | `21` | `lumenpreview-1.0.1+forge-1.21.1.jar` |
| `fabric-1.21.1` | Fabric | `1.21.1` | `21` | `lumenpreview-1.0.1+fabric-1.21.1.jar` |
| `forge-1.20.1` | Forge `47.3+` | `1.20.1` | `17` | `lumenpreview-1.0.1.jar` |
| `fabric-1.20.1` | Fabric | `1.20.1` | `17` | `lumenpreview-1.0.1+fabric-1.20.1.jar` |

## 核心功能
- **手持光源自动触发**：主/副手持有任何发光方块（`BlockState.getLightEmission()`，自动兼容模组灯具）、墙插火把、通电红石灯或**岩浆桶**时自动激活；准星先判定可替换方块（草、雪片、藤蔓、水等），并优先检查真实放置状态与发光等级（水中营火按实际 `0` 亮度处理）。
- **实时多源 BFS 光照预测**：按原版 `max(1, getLightBlock())` 衰减并检查方向面遮挡，避免楼梯/台阶/活板门透光；多盏幽灵灯采用单遍 Dial 桶（15..2）多源 BFS 合并计算，密集排灯性能更稳。
- **渐变热力膜 & 等高线**：4 顶角平滑插值消除格子感；安全区/暗区交界绘制柔和薄 3D 丝带等高线；洞穴暗区与仅夜间危险（露天有天空光）分别柔和提示；读取方块真实顶面高度（农田/泥土径不悬空）。
- **色温动态着色**：默认使用直观的绿 / 黄 / 红 / 青语义色，也可在配置中切换为按光源色系着色（暖琥珀金 / 灵魂青蓝 / 海晶淡碧 / 紫晶粉紫 / 红石珊瑚橙）。
- **零收益提示 + `+N` 覆盖计数**：准星旁显示极简 `+N` 角标；当新灯无法照亮任何新刷怪格（`+0`）时落点光环自动转为灰白冷调。
- **钉住幽灵灯（多灯规划）**：可连续钉住最多 64 盏虚拟光源叠加计算并按世界保存，放下真灯后对应幽灵灯自动消除；损坏存档文件保留不覆盖，且支持从 `1.0.0` 旧规划文件安全导入。
- **光影与截图友好**：`POSITION_COLOR` + 开启深度测试 + 关闭深度写入，防闪烁；`F1` 隐藏 HUD 时自动隐藏。

## 画面图例（一眼区分刷怪与安全）
| 地面颜色 | 准星角标 | 含义 |
| --- | --- | --- |
| **翠绿色渐变膜**（`#1EC96E`） | 绿色 `■ +N` | 放下当前光源后**变安全，不会刷怪** |
| **青蓝色渐变膜**（`#1FAFD6`） | 青色 `◆ K` | 已被**幽灵灯**规划覆盖，**不会刷怪** |
| **珊瑚红薄膜 + 中心小红菱形**（`#E52B3B`） | 红色 `◆ M` | **昼夜都会刷怪**的暗格（洞穴/室内） |
| **琥珀黄薄膜 + 中心小黄菱形**（`#EFA815`） | 黄色 `◆ M` | 白天安全、**夜晚会刷怪**的露天格 |
| **无颜色（地面原样）** | — | 已有足够真实方块光照，**不会刷怪** |
| **灰色晶核** | 灰色 `■ +0` | 当前落点对周围暗区**零增益**（无需再放灯） |
| — | 绿色 `✓` | 预览半径内已**全部安全** |

## 默认快捷键（可在控制设置中修改）
| 按键 | 功能 |
| --- | --- |
| `F8` | 切换模式：自动（手持光源） / 常开 / 关闭 |
| `G` | 在当前准星落点钉住 / 取消幽灵灯 |
| `Alt + G` | 清空全部幽灵灯（避开潜行键 `Shift`） |
| *（默认未绑定）* | 打开配置界面（也可通过「模组列表 → LumenPreview → 配置」进入） |

## 配置文件
首次运行后生成 `config/lumenpreview.json`：
- `mode`: `"AUTO"` / `"ALWAYS_ON"` / `"OFF"`
- `spawnLightThreshold`: 刷怪光照上限（含边界）。1.18+ 默认 `0`（`0` 可刷怪，`>= 1` 安全）；旧版习惯可改为 `7`。
- `dimensionThresholds`: 按维度覆盖阈值。
- `previewRadius`: 热力膜最大水平半径（默认 `16`，范围 `4..24`）。
- `verticalScanRange`: 垂直扫描范围。
- `opacity`: 整体透明度（默认 `0.55`，范围 `0.05..0.85`）。
- `showUnsafeArea` / `showSpawnablePips` / `distinguishDaySafe` / `showZeroGainHint` / `showCoverageHud` / `dynamicColorTemperature` / `contourOutline` / `persistGhostLamps` / `hideOnF1` / `refreshIntervalTicks`

## 构建与运行
- **构建模组包**：
  ```bash
  ./gradlew build
  ```
  产物位于 `build/libs/`（纯客户端，直接放入对应版本 `mods/` 目录；Fabric 需前置 Fabric API）。
- **启动开发环境客户端**：`./gradlew runClient`
- **游戏内配置入口**：**模组列表 → LumenPreview → 配置**（零外部依赖，滑块实时生效）。
- **自动化视觉验收（仅开发期）**：`./gradlew runClient -Pautotest`，自动在独立测试世界（带 `.lumenpreview_autotest` 标记）导出 5 张标准场景 PNG 到 `run/autotest/screenshots/`。

## 许可协议
本项目采用 **GNU Lesser General Public License v3.0 (LGPL-3.0)**，详见 [LICENSE](LICENSE)。

## 下载
- CurseForge：[LumenPreview](https://www.curseforge.com/minecraft/mc-mods/lumenpreview)（Project ID: `1885901`）
- GitHub Releases：[v1.0.1](https://github.com/FrostLeafKEE/LumenPreview/releases/tag/v1.0.1)
