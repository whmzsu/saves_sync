# 设计：DuckStation 适配器（PS1）

> 状态：**已完成并真机验收**（0.3.30 / versionCode 33 / 架构 v1.80，2026-12-14）
> 实现：`emulator/DuckStationAdapter.kt` + `DuckStationAdapterTest.kt`（22 例）；单测总数 729 → **751**

## 0. 一句话

DuckStation Android 版的用户目录固定在共享存储 `/storage/emulated/0/duckstation`（设置里只有「游戏目录」能改），
下面 `memcards/` 与 `savestates/` 两个目录就是它的全部存档落点；默认**每游戏一张卡、每游戏每槽位一个快照**，
所以按**一文件一槽位**接入，`SlotKind` / `SaveSlot` / `SlotHasher` / 恢复主链一行未改。

## 1. 已确认的事实（razr 2022 真机实测，DuckStation 0.1-4582）

| 项 | 实测结果 |
|---|---|
| 用户目录 | `/storage/emulated/0/duckstation`，Android 版**不可配置**（设置页逐项核对：只有「游戏目录」是 SAF 选择） |
| 电池存档目录 | `memcards/` |
| 每游戏一张卡（默认） | `memcards/<游戏标题>_1.mcd`，实测 `Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd`，131 072 B（128 KiB） |
| 共享卡模式 | 改成「所有游戏共享一张卡」时文件名是 `shared_card_1.mcd`（也是 128 KiB，整卡共享） |
| 即时存档目录 | `savestates/` |
| 即时存档命名 | `<序列号>_<槽位号>.sav`，实测 `SLPM-86023_1.sav`（4 560 495 B）；默认槽位号从 1 起 |
| 自动 resume 档 | `savestates/<序列号>_resume.sav`（4 560 159 B），退出时自动存，默认开关是开的 |
| 其余目录 | `bios/ cache/ covers/ cheats/ screenshots/ textures/ …` —— 一律不采 |
| 启动崩溃（不是适配器问题） | 无 BIOS 时点游戏 → `MainActivity.doBIOSCheck → hasAnyBIOSImages` 原生 SIGSEGV；把 `scph5501/5502.bin` 放进 `duckstation/bios/` 后正常进 `EmulationActivity` |

## 2. 落点：根绑到用户目录那一层

与 PS2 同一个理由：引擎拼恢复目标是 `binding.path + "/" + slotPath`，根若探到 `memcards/` 或 `savestates/`，
另一类就得多绑一个根。所以：

- `rootKey = "duckstation"`，根 = 用户目录（`/…/0/duckstation`）。
- `resolveRoot` / `normalizeRootPath` 做**上跳**：用户指到 `…/memcards`、`…/savestates` 或其中某个存档文件，
  都归一到用户目录；判据是末段/父段是不是这两个目录名（结构判据，不猜任意目录）。
- `candidatePaths` 只有这一个固定位置，**不编造候选**（Android 版确实没有可配置项）。
- 只接 `capability == READ_WRITE` 的绑定；只读绑定不识别槽位。
- `rootHints = listOf("/storage/emulated/0/duckstation")`。

## 3. 槽位：一文件一槽位（`SlotKind.FILE`）

| 目录 | 扩展名 | 种类 `SaveKind` | 示例槽位 | `gameId` |
|---|---|---|---|---|
| `memcards/` | `.mcd` | `BATTERY`（电池存档） | `memcards/Akumajou Dracula X - Gekka no Yasoukyoku (Japan)_1.mcd` | `ps1:Akumajou Dracula X - Gekka no Yasoukyoku (Japan)` |
| `savestates/` | `.sav` | `STATE`（即时存档） | `savestates/SLPM-86023_1.sav` / `savestates/SLPM-86023_resume.sav` | `ps1:SLPM-86023` |

- 只认这两个目录的**直接子文件**：隐藏文件（`.` 开头）、别的扩展名、子目录里的文件都不算。
- `gameKeyOf` 去掉末尾槽位后缀 `_(?:\d+|resume)$`（大小写不敏感）：`_1` / `_2` / `_resume` 归到同一个游戏；
  共享卡 `shared_card_1.mcd` 归成 `ps1:shared_card`（同一个键，如实展示为 `shared_card`）。
- 记忆卡与快照是**两个独立条目**（`memcards/…` 与 `savestates/…` 各自一槽位），不强行合并——
  两者文件名一个用游戏标题、一个用序列号，本来也对不上；恢复页按「游戏存档 / 即时存档」两张卡分开列。
- `rootKeyOfSlot` / `saveKindOfSlot` 只看槽位所在目录；`writeBack` 与 `restoreBlockerOfSlot`
  共用 `dirOfSlot` 判据（必须是 `memcards/<单层文件>.mcd` 或 `savestates/<单层文件>.sav`），
  目标必须落在数据根下、源必须是普通文件，`bios/` 之类目录写回直接拒绝。

## 4. 版本段

实现旁路端口 `SaveVariantResolver`：

- `savestates/` 下的 `.sav` 打 **`duck-<DuckStation 版本>`** 标签（`SaveVariant.duckStation` →
  `"duck-" + sanitize(versionName ?: "unknown")`；0.1-4582 → `duck-0.1_4582`）。
  即时存档是整机内存镜像，跨版本格式不保证可读。
- `memcards/` 下的 `.mcd` **不打标签**：PS1 记忆卡是固定格式镜像，与模拟器版本无关。
- `Compatibility.variantLabel` 新增 `duck-` 前缀解析：`DuckStation 0.1_4582` / `DuckStation 版本未知`。

## 5. 远端布局（引擎现有布局，未改）

文件型槽位（`SlotKind.FILE`）的既有布局：

```
games/ps1_<esc 后 gameId>/<目录名>/v<UTC时间>-<deviceId>-<checksum8>[-<平台段>-dup…]-<版本段>.sav
```

razr 实测（本机 ID `db2fbbc9`，arm64-v8a / API 34）：

```
games/ps1_Akumajou_Dracula_X_-_Gekka_no_Yasoukyoku__Japan_-c5f0a915/
  memcards/Akumajou_Dracula_X_-_Gekka_no_Yasoukyoku__Japan__1.mcd-a2b59b68/
    v20261214T122218Z-db2fbbc9-7706c7d4.sav
games/ps1_SLPM-86023-e552084b/
  savestates/SLPM-86023_1.sav/v20261214T122218Z-db2fbbc9-b58cbd7e-a64-o34-duck-0.1_4582.sav
  savestates/SLPM-86023_resume.sav/v20261214T122218Z-db2fbbc9-9c280a52-a64-o34-duck-0.1_4582.sav
```

版本目录内文件名走可逆转义 `escLeaf`（`(`→`~28`、`)`→`~29`、空格→`~20`），恢复后还原原名、md5 一致。

## 6. 工程改动清单

| 文件 | 改动 |
|---|---|
| `emulator/DuckStationAdapter.kt` | 新增适配器（`EmulatorAdapter` + `SaveVariantResolver`） |
| `commonTest/.../DuckStationAdapterTest.kt` | 新增 22 例契约单测 |
| `domain/GameIdentity.kt` | 新增 `PLATFORM_PS1 = "ps1"` 与 `GameIds.ps1(gameKey)`（第 8 个 platform） |
| `domain/Compatibility.kt` | `SaveVariant.duckStation(versionName)` + `variantLabel` 的 `duck-` 分支 |
| `sync/EmulatorNames.kt` | `emulatorId == "duckstation" -> "DuckStation"` |
| `sync/Stores.kt` | `byGameId` 加 `"ps1" -> "duckstation"` |
| `spi/KnownPackages.kt` | `DUCKSTATION = listOf("com.github.stenzek.duckstation")`，并入 `ALL` |
| `androidMain/AndroidManifest.xml` | `<queries>` 加 DuckStation 包 |
| `data/SyncEngineFactory.kt` | 注册 `DuckStationAdapter(fs, inventory)`；`CustomRootType`：label「PS1（DuckStation）」、pathHint `/storage/emulated/0/duckstation` |
| `KnownPackagesTest.kt` | `allAdapters()` 加入 `DuckStationAdapter` |
| `ArchitectureGuardTest.kt` | 跨层引用基线 36 → **39**（`EmulatorNames` 1 行 + 工厂两处 `DuckStationAdapter.ID`），注释同步 |
| `composeApp/build.gradle.kts` | versionCode 32→33 / versionName 0.3.29→0.3.30 |

架构文档 `docs/整体架构设计.md` v1.80 §10 已登记这次基线调整。引擎、UI、后端零改动。

## 7. 单测（22 例）

`DuckStationAdapterTest` 覆盖：discover/locate（包未装不出候选、只读不识别、根归一上跳）、
真机形态 3 槽位（1 记忆卡 + `_1` / `_resume` 两快照）、`_1/_2/_resume` 归同一 gameId、
共享卡同键、隐藏文件/错扩展名/子目录不算、`writeBack` 成功 / 源是目录失败 / `bios/` 白名单拒绝、
`restoreBlockerOfSlot` 闸门、槽位属性（kind/rootKey/variant）、版本段（`.sav` 带 `duck-0.1_4582`、
`.mcd` 无标签）与 label、`rootNotice` 三种空态。全量 **751 例全绿**（含 android 侧架构守护）。

## 8. 真机验收（2026-12-14，razr 2022 `ZY22G2JHJG` / Android 14 / arm64-v8a / API 34 / SaveSync 0.3.30）

游戏：`/sdcard/roms/PS1/` 恶魔城月下（`SLPM-86023` `.pbp`）；存档由 DuckStation 本体真实产出。

| 步骤 | 结果 |
|---|---|
| 扫描 | DuckStation 卡片出现并绑定，主页「1 个游戏存档 · 2 个即时存档」 |
| 同步 | 结果页「同步完成 · 上传 3 个」；云端 3 个文件 md5 与本地逐个一致；`.mcd` 无版本段、两条 `.sav` 尾带 `a64-o34-duck-0.1_4582` |
| 删本地 3 文件 | 主页变「这个目录里还没有 PS1 存档…0 个存档 · 暂无存档」；主页云端计数 59 → 60 份（新增 3 版） |
| 云端恢复 | 恢复页列出 3 条（`Akumajou…_1.mcd`、`SLPM-86023_1`、`SLPM-86023_resume`，标「来自本机 · arm64-v8a · API 34 · DuckStation 0.1_4582」）→ 底部「恢复 3 个存档」→ 结果「已恢复 3 个存档，跳过 56 个」 |
| 落盘校验 | 三个文件 md5 与删除前备份（`archive/duck_backup/`，未入库）逐一一致：`.mcd` `8a250fe6…`、`_1.sav` `5e3b272a…`、`_resume.sav` `e9505b56…` |

**边界（如实写）**：

- 未在本体里做"读恢复后的档看进度"这一步——恢复出的三个文件与 DuckStation 自己写出的字节完全相同（md5 一致），
  等价于原档；本轮不走游戏内读档。
- 只验了默认「每游戏一张卡」模式；「所有游戏共享一张卡」(`shared_card_n.mcd`) 的整卡语义按文件名如实呈现，不做按游戏切分。
- 只在 razr 2022 一台机器 + DuckStation 0.1-4582 一个版本上验过；跨设备/跨版本（`duck-…` 版本段判"不同构"）
  由版本段机制兜底，未做第二台真机。
- 测试游戏、存档、`duckstation/bios/` 下的 BIOS 与残留按用户 2026-12-14 指示**保留不删**。

## 9. 踩过的坑

1. **KDoc 里写 `memcards/*.mcd`**：`/*` 在 KDoc 内开启嵌套注释，吞掉后面代码（`Unclosed comment` +
   一堆假 `Unresolved reference`）。文案改写成「`memcards/` 下的 `.mcd`」。
2. **无 BIOS 点游戏 SIGSEGV**：崩在 DuckStation 自己的 `doBIOSCheck / hasAnyBIOSImages`，不是适配器；
   BIOS 放进 `/sdcard/duckstation/bios/` 即恢复。
3. **扫描页复选框**：`checkable=true` 节点坐标 ([67,489] 等) 的**中心**才是有效点击区，点左边 x=60
   会误触页面返回/确认。
