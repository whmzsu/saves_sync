# 竞品参考：1Retro（2026-12-18 调研）

> 目的：了解同类「复古游戏存档云同步」产品 1Retro 的形态与开源情况，对照 SaveSync（0.3.39）找差异。
> 所有结论来自公开页面（1retro.com、docs/github.com/one-retro），**未安装、未实测 1Retro**。

## 1. 是否开源

**结论：1Retro 本身不是开源软件**——桌面端、Android 端、掌机端与云端均为闭源商业托管服务（免费层 + 付费订阅，官方 FAQ 明确"目前不支持自托管，正在评估"）。

只在 GitHub 组织 `one-retro` 公开了周边组件：

| 仓库 | 内容 | 许可 |
|---|---|---|
| `one-retro/one-saves` | 1saves 通用存档格式的 Rust 读写/转换库（各主机存档格式解析） | Apache-2.0 |
| `one-retro/corpus` | 各模拟器原生格式存档的测试样本集 | CC0-1.0 |
| `one-retro/docs`、`1fpga.com` 等 | 文档与静态站 | MIT |
| `1retro-android` / `1retro-mister` / `1retro-nextui` | **只是 APK / 包的发布仓库**，不含客户端源码 | 发布脚本类 |
| `one-retro/firmware`（1FPGA 核心）等 | 同作者的另一条 FPGA 产品线 | — |

> 顺带：本项目仓库公开，但根目录**尚未放 LICENSE 文件**，严格来说还没有授予任何开源许可；是否补、选什么许可（如 GPL-3.0 / Apache-2.0）待定。

## 2. 功能对比（SaveSync 0.3.39 vs 1Retro）

| 维度 | SaveSync（本项目） | 1Retro |
|---|---|---|
| 形态 | 仅 Android | Windows/macOS/Linux 桌面 + Android（非 Play，APK/Obtainium）+ MiSTer + OnionOS/NextUI/muOS 掌机 + CLI |
| 后端 | **自建 WebDAV**，数据全在自己服务器 | **托管云**，账号制，不可自托管；另有 WebDAV 挂载出口 |
| 模拟器覆盖 | 8 家 Android 模拟器，真机读写（RetroArch、melonDS、PPSSPP、Citra/Azahar、Dolphin、AetherSX2/PS2、DuckStation、Vita3K） | 号称 43+ 平台，桌面模拟器为主（RetroArch、OpenEmu、Snes9x、mGBA 等）+ FPGA 掌机 |
| 存档识别 | 槽位 = 游戏 + 电池档/即时档，按目录布局与 RetroArch 核心分层识别（扁平路径不认） | 自动检测存档目录，按文件内容把存档匹配到游戏（改名/移动后仍关联），支持 `.sav/.srm/.state` 等 |
| 版本与回滚 | 本地备份份数 + 云端每槽位默认 30 版；删除进 `_trash` 90 天可回滚 | 按套餐限制历史版本数（免费层约 2 版，付费递增/不限） |
| 冲突处理 | 恢复页按版本列表手动选（标注本机/某设备），不做自动合并；同步侧靠墓碑收敛避免重复上传 | 专门的冲突弹窗二选一，保留两版 |
| 独有特色 | 离线游戏名库（约 6 万条，中/英/日名）、设备名可辨识、中文界面、墓碑收敛、自托管零订阅 | 解析游戏内存档元数据（队伍、道具、游戏时长）、1saves 通用格式转换、Web 仪表盘、后台边玩边同步 |
| 费用 | 自建服务器成本，App 无内购 | 免费层约 20–50 MB 存储（官网不同页面文案不一致），付费 $2 / $5 / $10 每月起 |
| 客户端源码 | 公开（未声明许可） | 闭源 |

## 3. 可借鉴的点

1. **存档解析独立成库**：`one-saves` 把各主机/模拟器存档格式解析拆成独立 Rust 库（Apache-2.0），格式规范公开，便于测试样本（`corpus`）复现与第三方复用。SaveSync 目前只做"文件级同步 + 槽位识别"，不解析存档内部；若将来要做存档元数据展示（游玩时长、队伍），可参考其格式库与样本集，而不是自己攒。
2. **按文件内容匹配游戏**：1Retro 用存档内容指纹（类似 `rom-id` 匹配 ROM 头）把存档绑到游戏，改名/移动不丢关联。SaveSync 按 `gameId = 平台 + 标题 ID/核心 + 内容键` 识别，Ubuntu 改 ROM 名的场景（如待确认删除里的"ROM 被改名"）仍是已知弱点。
3. **WebDAV 出口**：1Retro 托管云同时暴露 WebDAV 挂载；SaveSync 反向（自托管 WebDAV 为源），不冲突，但说明 WebDAV 仍是存档同步的通用互操作面。
4. **多端覆盖**：1Retro 的覆盖面来自"每类设备一个客户端"（桌面/掌机/MiSTer/CLI）；SaveSync 目前只在 Android，且明确不走外置落点外的模拟器私有目录（见 `docs/决策-X档存储接入.md`），短期不追桌面端。

## 4. 不采用 / 不改变

- 不因 1Retro 改 SaveSync 的自托管 WebDAV 路线、槽位模型与版本收敛语义。
- 不引入订阅/账号体系；不解析游戏内存档内容（超出当前范围）。
- 不把 1Retro 作为测试基线（未实测，仅公开资料对比）。
