# 设计：3DS 适配器（Azahar / Citra / Lime3DS）

> 状态：**已实现（0.3.27 / versionCode 30 / 架构 v1.78）**（2026-12-13）
> 依据：`docs/决策-X档存储接入.md` §5.3 / §5.4（两轮真机落盘实测：Citra 跑《新马2》、Azahar 跑《卡比猎人Z》）
> 落地：`ThreeDsAdapter` + 21 例契约单测（`ThreeDsAdapterTest`），全量单测 690 例全绿
> 本文定形态与文案；§12 的三项已拍板，正文即实现依据。**还差真机整链**（§10 末段）。

## 0. 一句话

3DS 的存档 = `sdmc/Nintendo 3DS/<id0>/<id1>/title/00040000/<tid8>/` **一整个游戏目录**（里面有 `data/00000001.metadata` 与 `data/00000001/*`）；把**根绑到 `<id0>/<id1>` 这一层**、槽位取 `title/00040000/<tid8>`，就能做到**零引擎改动**（不新增 `SlotKind`、不新增 `Bundle` 概念、不动上传/下载/核对链）。

## 1. 已确认的事实（不重复，只列结论）

| 事实 | 来源 |
|---|---|
| Azahar 首启**强制**用 SAF 选 user folder，可放内部存储或 SD 卡 | 官方 wiki + 三台真机走通 |
| 存档在 `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>/title/<hi>/<lo>/data/…` | 实测两轮（Citra / Azahar） |
| 槽位内文件**由游戏决定**：新马2 是 3 个 `pm4_*.bin`，卡比是 1 个 `savedata.dat` | 实测两轮对比 |
| `<8hex>.metadata`（16 B）与 `<8hex>/` **成对**，缺一个模拟器认不出存档 | 实测两轮 |
| `hi` 只认 `00040000`（本体）；`0004000E` = 更新、`0004008C` = 追加内容 | 实测 + 3DS 标题规范 |
| `nand/`（含 `extdata`、`sysdata`）、`shaders/`、`sysdata/`、`sdmc/Private/` 都**不是**游戏存档 | 实测两轮 |
| `id0` / `id1` 在两台设备、两个模拟器上都是 32 个 0 | 实测四份样本 |

## 2. 落点：根绑到哪一层

引擎拼恢复目标是 `root.path + "/" + slot.relativePath`，写完还要在这个目标上**逐文件核对**。所以根选哪层，直接决定跨设备能不能恢复。

| | A 根 = user folder | **B 根 = `<id0>/<id1>`（采用）** | C 根 = user folder + 适配器改写目标 |
|---|---|---|---|
| `slotPath` | 含 `<id0>/<id1>` 两段 | **不含 id，只有 `title/…`** | 含 id，写回时由适配器换成本机 id |
| 跨设备 | 恢复会写进**对方的** id 目录 → 模拟器读本机的目录 → "恢复成功、进游戏还是旧档" | **同一云端槽位、同一目标结构**，天然对齐 | 逻辑可行，但引擎的写后核对仍盯着未改写的老路径 → 必然报"写回后内容不符" |
| 引擎改动 | 无 | **无** | 要给引擎加"目标可改写"这条口子 |
| 代价 | 静默错档（最坏的一种） | 卡片上显示的是 id 目录全路径，比 user folder 长 | 大 |

**结论 B**。`id0/id1` 在四份样本里都是全 0（Citra 系对"模拟主机"一律用 0），但**不写死**：扫描时按形状找，找到哪个用哪个。

### 2.1 归一函数（唯一判据源）

适配器内部只有一个 `resolveRoot(path): String?`，`locate` / `probe` / 手动指定**全部调它**，不许各写一份：

| 输入 | 归一结果 |
|---|---|
| `<user folder>`（如 `/sdcard/Azahar`） | `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>` |
| `<user folder>/sdmc/Nintendo 3DS` | 同上 |
| `<user folder>/sdmc/Nintendo 3DS/<id0>/<id1>` | 原样（已是根） |
| 目录里没有 `sdmc/Nintendo 3DS`，或没有 id 目录 | `null`（不猜、不建） |

判据细节：id 目录 = `sdmc/Nintendo 3DS/` 下**含 `title/` 的一级子目录**（`Private/` 之类排除）。多于一个 id 目录时取 `title/00040000` 下子目录最多的那个，并在根的说明里写清"这台机器上有 N 个身份目录，只同步了这一个"。

### 2.2 候选探测位置（`candidatePaths` 与 `locate` 同源）

| 类别 | 路径 |
|---|---|
| 固定 | `/storage/emulated/0/{Azahar,azahar,citra-emu,Citra,citra,Lime3DS,lime3ds}` |
| 外置卷 | `/storage/<卷ID>/{同上}`（`/storage` 一级枚举，跳过 `emulated` / `self`，最多 8 个卷） |
| 绝不列 | `Android/data/<包名>/files` —— **读不到就不许出现在候选里**（列出等于骗人） |

一个都没命中是正常的：界面走既有的「手动指定目录」，类型 chips 里加一条 **3DS**（`AdapterRegistry.customRootType`），用户填 `<user folder>` 或 id 目录都行，仍然过 `resolveRoot`。

## 3. 槽位：一个游戏一份

| 方案 | 做法 | 判断 |
|---|---|---|
| **整游戏目录（采用）** | `slotPath = title/00040000/<tid8>`，`SlotKind.DIRECTORY` | `.metadata` 与 `00000001/` 天然同在一个目录里；引擎现成的目录聚合/上传/合并写回/写后核对全部直接可用 |
| 按槽位切（`data/00000001`） | 槽位更细 | `.metadata` 在目录**外**，要么新增 `SlotKind`（要改 10 处 `when`），要么给 `SaveSlot` 加旁挂字段（**漏改不报错**，v1.77 的教训） |
| 按 `data/` 切 | `slotPath = title/00040000/<tid8>/data` | 也行，但槽位名会变成 `data`，恢复页/待确认页一排全是 "data"；且不如整游戏目录语义直白 |

代价（写清楚，不藏）：**这个游戏的所有存档槽位是一个整体**，改其中一个也会整份上传；版本历史按"游戏"记，不按"存档槽"记——与 PPSSPP 的 `SAVEDATA` 槽位同构，可接受。若将来真要按槽位切，再引入 `SlotKind.BUNDLE`（届时 10 处 `when` 会编译报错，正好逼着逐个改）。

### 3.1 checksum

直接用引擎的目录聚合（`sorted(relPath + ":" + sha256(file))` 拼接）。已验证两次落盘内容稳定、没有日志/临时文件混进 `data/`，所以不会出现"每轮都判改了"。`metadata` 一起进哈希——它变了存档也等于变了，符合事实。

## 4. 身份

| 字段 | 值 | 理由 |
|---|---|---|
| `platform` | `3ds`（新增 `GameIds.PLATFORM_3DS`） | 与 `nds` / `melonds` 分开，格式互不通用 |
| `gameId` | `3ds:<tid16 小写>`，如 `3ds:00040000001a0000` | 唯一稳定标识；**不含路径**，所以换 id 目录、换 user folder 都不裂身份 |
| `displayName` | `001a0000`（title id 低 8 位，大写显示） | 见下 |
| `variant` | `null` | 电池存档，不依赖版本 |
| `saveKind` | `BATTERY` | — |

**关于游戏名**：3DS 存档里没有可读的游戏名（`metadata` 只有 16 B 尺寸/标志位），Azahar 的游戏库在它自己的私有数据库里也读不到。所以 v1 **诚实显示 title id**，并在恢复页/主页说明一句"3DS 存档按游戏 ID 命名"。v2 候选：扫 user folder 内的 `.cci/.3ds/.cia`，读 NCSD 头 → 首个 NCCH 的 `0x118` 拿 title id，用 ROM 文件名当游戏名（**只在用户把 ROM 放在 user folder 里时有效**，先不做）。

## 5. 认什么 / 不认什么

| 目录 | 判定 | 说明 |
|---|---|---|
| `title/00040000/<8hex>/data/` 有文件 | **采集** | 正常游戏存档 |
| `title/00040000/<8hex>/` 存在但 `data/` 空或没有 | 不采集 | 还没存过档，0 存档是事实，不是错误 |
| `title/0004000E/…`（更新）、`title/0004008C/…`（DLC） | 不采集 | 系统数据，跨设备同步只会打架；根上有说明 |
| `nand/**`（含 `extdata`、`sysdata`） | 不采集 | 模拟主机身份 + 系统配置 + 部分游戏的 extdata；**已知缺口**，见 §11 |
| `sdmc/Nintendo 3DS/Private/**`、`shaders/**`、`sysdata/**`、`config/**` | 不采集 | 缓存/本机身份，同步过去只会冲突 |
| 即时存档（位置未验证） | 不采集 | 两轮探针都没做过 savestate；`states/` 里长什么样没证据，先不写 |

## 6. 写回与闸门

| 闸门 | 规则 | 为什么 |
|---|---|---|
| 槽位形态白名单 | `slot.relativePath` 必须匹配 `title/00040000/[0-9a-f]{8}`，否则**拒绝写** | 云端路径可能被历史数据/手工改动污染；写错一层就是往 `sysdata` 或 `0004000E` 里写，坏的是系统数据 |
| 合并语义 | 按文件相对路径覆盖，**本地多出来的文件保留** | 与 `WholeDirAdapter`/PPSSPP 一致；删文件等于替用户执行删除 |
| 父目录 | 根不存在的层级由引擎 `ensureParents` 建；适配器只 `mkdirs` 目标目录 | 已知坑：安卓 `mkdirs` 只建最后一级 |
| 覆盖前备份 | 引擎 `SaveBackup`（`.bak`，保留 N 份） | 既有能力，不重复实现 |
| 写后核对 | 引擎逐文件比哈希 | 既有能力；`writeBack` 必须把云端那一版的**每个**文件都落到目标目录下 |
| 恢复前闸门 | `restoreBlockerOfSlot(slotPath)`：形态不符 → 返回原因、不可勾；`restoreBlocker(targetPath)` 返回 `null` | 3DS 存档与 ROM 无关，模拟器按 title id 读，不要求本机有 ROM |
| 根级说明 | `rootNotice(binding)` 走独立字段 | 不许塞 `note`（会被探针 warning 顶掉，已踩过） |

## 7. 界面：状态 × 文案 × 按钮 × 禁用条件

### 7.1 主页根卡片

| 状态 | 标题 | 第二行 | 说明（`rootNotice` 通道） | 按钮 |
|---|---|---|---|---|
| 正常、有存档 | `3DS` | `游戏存档 · /storage/emulated/0/Azahar/sdmc/Nintendo 3DS/0000…0000` | —（不显示） | 同步 / 修改存档目录 / 移除 |
| 根可读、无任何存档 | `3DS` | 同上 | `这个目录里还没有游戏存档——在 Azahar 里进游戏存过一次档后才会出现` | 同上 |
| 只有更新/追加内容 | `3DS` | 同上 | `只发现更新与追加内容（0004000E / 0004008C），游戏本体存档不在；这两类不同步` | 同上 |
| 多个身份目录 | `3DS` | 同上 | `这台机器上有 N 个 Nintendo 3DS 身份目录，只同步了存档最多的那个；其余请用「手动指定目录」单独添加` | 同上 |
| 根不可写 | `3DS` | 同上 | 沿用探针原话（`capability != READ_WRITE`） | 同步**禁用**（既有机制） |

### 7.2 扫描页候选行

| 元素 | 文案 |
|---|---|
| 标题 | `3DS`（附版本，如 `3DS · Azahar 2125.1.2`） |
| 路径 | 绝对路径（id 目录全路径，不折叠成 user folder——那是两回事） |
| 适配器原话（`caveat` 通道，不被探针顶掉） | `只同步游戏本体（00040000）的存档；nand（含 extdata / sysdata）、着色器、config 都不同步。前提：Azahar 的用户文件夹在共享存储里（不能是 Android/data）` |
| 证据行 | `N 个存档`（= `title/00040000` 下有内容的目录数） |

### 7.3 恢复页

| 云端槽位形态 | 状态行 | 可勾 | 点勾后的文案 |
|---|---|---|---|
| `title/00040000/<8hex>` | `001a0000（整个目录）· 云端 N 个版本` | ✅ | 沿用"会覆盖整个目录、覆盖前留 .bak" |
| 其他任何形态（含 id 段的旧数据、`data/` 层级、`sysdata`） | 红字：`这一版的路径不是 3DS 游戏存档目录（应为 title/00040000/<8 位 ID>），恢复后模拟器也读不到` | ❌ | — |

### 7.4 结果页

不新增计数、不新增文案。3DS 的槽位就是存档，没有"跳过/收敛"这类特殊条目。

## 8. 引导文案（用户要照着做的三步）

Azahar 首启**强制**让用户选 user folder，这件事本身就是引导；我们只需要说清"选哪里"和"别选哪里"：

1. **选一个共享存储里的空目录**（如 `/sdcard/Azahar`），不要选 `Android/data` 下的任何位置——系统也不让你选。
2. **TV 盒子/部分文件管理器里抽屉只有「下载」**：点右上角 `⋮` → **「显示内部存储空间」**，才会出现卷标根（`XY3528` 这种）。这个开关**按调用方包名分别记**，Azahar 第一次必须自己点一次。
3. **应用文件夹（ROM 目录）另选**，与 user folder 无关；建议放在 user folder 下（如 `/sdcard/Azahar/games`），选择器两下就能点到。

回来后点「同步存档」→ 扫描页出现 `3DS` 候选 → 勾选确认。

## 9. 引擎与工程改动清单

| 文件 | 改动 | 备注 |
|---|---|---|
| `domain/GameIdentity.kt` | `PLATFORM_3DS = "3ds"`、`fun threeDs(tid: String)`（入参折叠小写） | 纯常量 |
| `emulator/ThreeDsAdapter.kt` | **新增**：`id = "3ds"`、四个包名（Azahar / Lime3DS / Citra / Citra MMJ）、`resolveRoot` / `normalizeRootPath` / `locate` / `identify` / `writeBack` / `restoreBlockerOfSlot` / `rootNotice` / `candidatePaths` | 只实现既有 SPI + 一个新的可选方法 |
| `spi/RootPath.kt` + `EmulatorAdapter.normalizeRootPath` | **新增**（带默认实现，老适配器不受影响）：用户手输的 user folder 要在**落库前**下钻成身份目录 | 否则根停在 user folder，恢复会拼到没人读的层级；事后改写目标会被写后核对判成"内容不符" |
| `sync/ScanService.kt` | `probeCustomRoot` 调 `normalizeRootPath`；下钻过就在 note 写"已定位到 …" | 3 行 |
| `data/SyncEngineFactory.kt` | `adapters += ThreeDsAdapter(fs, inventory)`；`customRootType("3ds")` → label `3DS`、`rootKey = "sdmc"`、`pathHint = /storage/emulated/0/Azahar` | rootKey 必须与 `locate` 一致 |
| `sync/Stores.kt` | `byGameId`：`"3ds" -> "3ds"` | 漏了恢复页会说"没有能写回这个游戏的模拟器" |
| `sync/EmulatorNames.kt` | `emulatorId == "3ds" -> "3DS"` | — |
| `sync/CloudPullService.kt` | `emulatorNameOf` 改为委托 `EmulatorNames.of` | 原来这里是**第二份映射表**，加适配器漏登记一处就会出现两个名字 |
| `docs/模拟器支持清单.md` | §6 / §9 状态改"已实现（0.3.27），剩真机整链" | 与本文同步 |
| `docs/整体架构设计.md` §10 | 平台表加 3DS 一行 | 与实现一起改 |

**不改**：`SlotKind`、`SaveSlot`、`SlotHasher`、`WebDavBackend`、`CloudPullService` 的恢复主链、`SaveBackup`。这是本设计最重要的一条结论——3DS 的形态刚好落在既有 `DIRECTORY` 槽位的能力里。

## 10. 测试计划

单测（`commonTest/.../emulator/ThreeDsAdapterTest.kt`，目标 ≥ 14 例）：

| # | 用例 | 断言 |
|---|---|---|
| 1 | user folder / `sdmc/Nintendo 3DS` / id 目录 三种输入 | 归一到同一个根（同一判据源） |
| 2 | 只有 `sdmc/Nintendo 3DS/Private` | 不产根（不猜） |
| 3 | 两个 id 目录 | 只报 `title` 最多的那个，说明里带"N 个身份目录" |
| 4 | `title/00040000/001a0000/data` 有 `metadata` + `savedata.dat` | 产出 1 个槽位，`slotPath == title/00040000/001a0000` |
| 5 | 两个不同 `id0` 的 fixture（全 0 / 随机 32 hex） | **同一个** slotPath 与 gameId（跨设备一致） |
| 6 | `title/0004000E/…`、`title/0004008C/…` | 不产槽位；`rootNotice` 有说明 |
| 7 | `title/00040000/<tid>/data` 为空 | 不产槽位 |
| 8 | 删掉 `.metadata` | checksum 变（证明 metadata 参与了聚合） |
| 9 | `writeBack` 到合法路径 | 文件逐字节到位，本地多余文件保留 |
| 10 | `writeBack` 槽位路径 `title/0004000E/xxx` / `nand/data/x` | 拒绝，错误信息可读 |
| 11 | `restoreBlockerOfSlot` 合法/非法形态 | 前者 null，后者给原因 |
| 12 | `candidatePaths` | 不含任何 `Android/data` 路径 |
| 13 | 根下没有任何 `sdmc` | `locate` 返回空（不是"0 个存档"的绑定） |
| 14 | `saveKindOfSlot` / `variant` | `BATTERY` / `null` |

真机整链（K80 `192.168.1.126`，用现有 Azahar + 卡比存档）：

1. 扫描 → 认出 `3DS`、槽位数与 `title/00040000` 下目录数一致；
2. 上传 → 云端出现 `3ds:00040000001a0000` 的一版；
3. `rm -rf` 本机 `title/00040000/001a0000`；
4. 恢复 → 逐文件 `md5sum` 与上传前一致；进 Azahar 看进度在；
5. 反向：在游戏里存档 → 下一轮同步应判"本地改了"并上传新版本（证明不抖）。

## 11. 已知缺口（写死，别再反复提）

| 缺口 | 影响 | 处理 |
|---|---|---|
| **extdata 不采** | 少数游戏把部分进度放 `nand/data/<id0>/extdata/<hi>/<id>/`（以及 Azahar 里 `sdmc/…/extdata/` 也有一份）。这类进度换机会丢 | v1 明说；等真遇到"存档同步了但进度没过去"的游戏再评估 |
| **游戏名不显示** | 恢复页/主页只有 title id | v2 候选：从 ROM 头反查（§4） |
| **即时存档不接** | 3DS 的 savestate 落在哪没验证 | 待验；形态像 FILE + `SaveKind.STATE` 就按既有版本段机制补 |
| **只在共享存储** | 落点在 `Android/data` 的用户读不到 | 与 melonDS 同一条策略：不支持、不猜、不绕过 |
| **依赖 `id0/id1` 存在** | 从没启动过游戏的机器没有 id 目录 → 无根 | 引导里说清"先跑一次游戏存个档" |

## 12. 拍板结果（2026-12-13）

1. **槽位粒度**：接受"一个游戏一个槽位"（整游戏目录），不引入 `SlotKind.BUNDLE`。
2. **根显示**：就显示身份目录全路径，不改卡片标题、不动 UI 文案。
3. **节奏**：设计确认后**直接实现**（已完成）；真机整链放到 §10 的 5 步里做。
