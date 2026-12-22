# SaveSync · 安卓模拟器存档同步

[![CI](https://github.com/whmzsu/saves_sync/actions/workflows/ci.yml/badge.svg)](https://github.com/whmzsu/saves_sync/actions/workflows/ci.yml)

把 8 家安卓模拟器的存档通过 **WebDAV** 同步到你自己的云盘，支持换机恢复。App 不上传存档内容到任何第三方服务，云盘由你自己提供。

> 当前基线：**App 0.3.49（versionCode 52）· 架构 v1.92 · UI v0.58 · 单测 875 例全绿**（最新已发版 `v0.3.48`，0.3.49 待发版）。
> 整链在多台真机验过（Redmi K80 至尊版 / razr 2022 / OnePlus 9R / 双 MI MAX / RK3528 盒子），文件层与恢复链路可用；少量进度级往返见文末边界。
>
> 许可：**源代码 MIT**（见 [LICENSE](LICENSE)）；随包分发的离线游戏名库 `game-names.tsv`、图标与截图**不在 MIT 范围**，来源与条款见 [NOTICE.md](NOTICE.md)。

## 从哪开始

| 你是谁 | 先看 |
|---|---|
| **直接安装 / 升级** | [Releases](https://github.com/whmzsu/saves_sync/releases) 下载 `SaveSync-<版本>.apk` + `SHA256SUMS`，先读 [`docs/用户指南.md`](docs/用户指南.md) |
| **使用者**：怎么装、怎么配云盘、怎么同步、怎么换机 | [`docs/用户指南.md`](docs/用户指南.md) — 面向使用者的操作手册，含八家模拟器的专属约束与常见问题 |
| **接手维护**：能力边界、代码地图、硬约束、已知坑、下一步 | [`docs/交接-项目现状.md`](docs/交接-项目现状.md) — **唯一权威现状描述** |
| **改 UI / 加交互** | [`docs/用户旅程与UI设计.md`](docs/用户旅程与UI设计.md) + [`docs/设计-UI旅程优化.md`](docs/设计-UI旅程优化.md) |
| **加模拟器适配** | [`docs/模拟器支持清单.md`](docs/模拟器支持清单.md) + `docs/设计-<模拟器>适配器.md` |
| **发版 / 验签 / 移交凭证** | [`docs/发布与签名.md`](docs/发布与签名.md) + [`docs/交接-凭证清单.md`](docs/交接-凭证清单.md) |
| **改工程代码（构建 / 目录结构 / SPI）** | [`savesync/README.md`](savesync/README.md) |

## 支持的模拟器

RetroArch · melonDS · PPSSPP · Citra / Azahar（3DS）· DraStic（NDS）· ARMSX2（PS2）· DuckStation（PS1）· Vita3K（PS Vita）。

各家的存档落点、必需设置与不支持的形状**写在用户指南 §5**；适配状态与设计决策在模拟器支持清单。注意：RetroArch 只认核心分层、melonDS 支持「Save next to ROM file」与独立存档目录两种配置、3DS / Vita3K 必须把数据目录外置到共享存储、Vita3K 只认用户 00——这些是硬前提，不满足就扫不到或同步无效。

## 仓库地图

```
README.md              本文件：门面 + 文档导航
.github/workflows/     ci.yml：push/PR 单测 + 编译门禁；release.yml：推 v* tag 签包并发 GitHub Release
savesync/              Compose Multiplatform App（工程说明见 savesync/README.md）
docs/                  用户指南、设计/交接/决策文档、M0~M27 里程碑真机报告
  screenshots/         真机截图（用户指南与设计文档内嵌引用）
archive/               历史探针与调研，只读留存
  m0-probe/            M0 阶段的 PPSSPP 探针工程与截图
  armsx2/              PS2 适配器调研（逐个核过的源码与截图）
  vita/                Vita3K 调研（截图、抓图脚本；APK/固件不入库）
  dav-probe/           WebDAV 服务端兼容性探针脚本（15 项）
.fixtures/             本地测试夹具，不入库
.workbuddy/            项目记忆与工作日志，不入库
```

## 构建速查

在 `savesync/` 目录下用 Python 包装脚本（**不要用 `./gradlew`**，中文路径下 JDK 20 的 test worker 会解错 classpath）：

```bash
cd savesync
python g.py :composeApp:assembleDebug
python g.py :composeApp:testDebugUnitTest
python g.py :composeApp:assembleRelease   # 签名包，需 local.properties 配好 keystore
```

工具链 JDK 20 / Gradle 8.7 / AGP 8.6.1 / Kotlin 2.0.20 / Compose Multiplatform 1.7.3 / SQLDelight 2.0.2。详细约束见 `savesync/README.md`。

## 硬约束速览

改代码前务必读 [`docs/交接-项目现状.md`](docs/交接-项目现状.md) §4 完整版。最容易踩的几条：

- **同一概念只能有一个判据源**：主页数字与页面列表必须调同一个函数/端口（曾因两处判据不同，主页显示 2 个、点进去 0 个）
- **`gameId` 是远端路径的一段**：改名等于全库改名；三向合并是四值输入、三态语义，禁止用 `null` 兼表「没有」与「删了」
- **界面永不说假话**：「已同步」必须有 `lastSuccessAt`；「未知」不等于「没有」（云端版本数取不到记 `-1`，不能当 0）
- **恢复前先过闸门**：写回有白名单，本机无同名 ROM 等孤儿档由 `restoreBlocker()` 拦下；覆盖别人的档必须人主动勾
- **真机优先**：只有拿到真机才能确认的文案/布局，别在模拟器上验完就宣布完成

## 凭证

签名 keystore 与口令**在仓库之外**（`%USERPROFILE%\.savesync\`），丢了就无法发布覆盖升级包。移交方式见 [`docs/交接-凭证清单.md`](docs/交接-凭证清单.md)。
CI 发版只在受保护的 GitHub environment `release` 里经 Secrets 注入（不是备份，也不挂仓库级），规则见 [`docs/发布与签名.md`](docs/发布与签名.md) §7。

## 已知边界

- 部分模拟器只验到「文件往返一致」，未做「进游戏读回进度」级验证
- melonDS `.mlN` 即时存档的槽位对应关系按源码推断，未做真机逐槽验证
- 恢复后保留存档原始 mtime 需系统支持 `utimes`：Android 14+ 可用，Android 7.x 共享存储（如 MI MAX）静默退回恢复时刻；旧云版本没有时间旁路表、找不回原时间
- 盒子（RK3528）ROM 裁了 DocumentsUI / SAF，做不了需目录选择器的场景；真机测试优先用 K80 或 AVD
- 不做常驻后台；并发同步未测；两台设备各改一次不收敛（会并存多版本，需人工挑一版）

完整边界与常见问题见 [`docs/用户指南.md`](docs/用户指南.md) §6–§7。
