# 设计：PS2 适配器（ARMSX2）

> 状态：**已实现（0.3.29 / versionCode 32 / 架构 v1.79）**（2026-12-14）
> 依据：`docs/决策-X档存储接入.md`「落点外置」路线 + 本轮 9R 真机探针（ARMSX2 3.0.3 已装、
> 向导走到「自定义文件夹」并选 `/sdcard/ARMSX2`）+ 发布包与源码核对
> 落地：`Ps2Adapter` + 20 例契约单测（`Ps2AdapterTest`），全量单测 698 → 727 全绿
> **真机整链**：文件层四步已在 9R 上跑通（含 `escLeaf` 修复后的重传与恢复对比，§10.1）；
> 补上 BIOS 后**记忆卡运行层也验通**——真 8 MB 卡同步 → 删 → 恢复 → PS2 重读为 `7,998 KB Free`（§10.4）；
> **换机（9R → RK3528 盒子）文件层也验通**：三份文件 md5 与 A 机逐字节一致（§10.5）；
> **换机运行层也验通（9R → razr 2022）**：云端恢复的已格式化卡在 B 机 BIOS 里读成 `7,998 KB Free`，
> 不再退回 `Unformatted`（§10.6，第一台能跑 BIOS 的 B 机）；
> **即时存档整链也验通**（2026-12-14 晚）：真实游戏（战神1 中文版）产出 `.p2s`（10 286 995 B）→ 上云 →
> 删本机 → 恢复 → 读档 `Loaded state from slot 0.`（§10.7；此前无样本时的结论见 §10.2）
> **双向交叉验证也做了**（razr ↔ 9R，§10.8）：razr 新建卡 → 云端第三版 → 9R 自动同步拉下（`Mcd001.ps2` 保留大写原名、不产生重复）；
> razr 的快照 → 9R 从云端恢复 → 9R 启动战神1 载入槽位 1 → `Loaded state from slot 0.`
> 只做 ARMSX2；**NetherSX2 / AetherSX2 明确不做**（它们不能改存档位置，见 §11）

## 0. 一句话

ARMSX2 的「应用数据文件夹」存下来的是**真实 POSIX 路径**，记忆卡与即时存档分别是它下面的
`memcards/` 和 `sstates/` **两个平铺目录**；把根绑到数据根、槽位取这两个目录，就能做到
**零引擎改动**——与 `WholeDirAdapter` 同构，跟 3DS 一样不需要碰 `content://` I/O。

## 1. 已确认的事实（不重复，只列结论）

| 事实 | 来源 |
|---|---|
| 首启向导第 01 步三选一：内部（`Android/data`）/ SD 卡 / **自定义文件夹** | 9R 真机走通 |
| 选「自定义文件夹」要先开**所有文件访问权限**，再用 SAF 选目录 | 同上（弹 `AppManageExternalStorageActivity`，选完 `PickActivity` 授权） |
| 但存下来的是**真实路径**：`OnboardingViewModel.selectCustomStorage(path: String)` → prefs `systemDir`，注释原文 “the native core writes memcards / saves / configs there” | 源码（不是 `content://`） |
| 数据根下会生成：`bios cache cheats covers logs memcards patches sstates textures inputprofiles hostfs` | `libemucore.so` 字符串（发布包，非推测） |
| 即时存档：`sstates/{serial} ({crc8}).{slot:02d}.p2s`，另有 `.autosave.p2s` / `.resume.p2s` / `.p2s.backup` | `pcsx2/VMManager.cpp:2787` 与 `Path::Combine(EmuFolders::Savestates, …)` |
| 即时存档**平铺在 `sstates/`**，不按游戏分子目录（只有「截图 snapshots」有这个开关） | 上述 + 字符串 `Saves snapshots to per-game subfolders` 只出现在 snapshots 语境 |
| 记忆卡：`Mcd001.ps2`（文件卡）或 `Mcd{:03d}/`（文件夹卡） | 字符串 `Mcd001.ps2` / `Mcd{:03d}` / `McdFolderAutoManage` |
| **没有「每游戏一张记忆卡」的设置** | 全库 per-game 只存在于 cycle rate / covers / snapshots |
| BIOS 是硬门槛：4 MB 全零占位被拒（`No PlayStation 2 BIOS files were found in that folder.`） | 9R 实测 |

**由第 6、7 行直接得出**：PS2 的天然粒度是「整机级」。一张共享卡 + 一个平铺 sstates 目录，
两样都跨游戏共享；按游戏切快照技术上做得到（文件名带 serial + CRC），但卡片切不开，
回滚 A 游戏快照会连带把卡片里 B 游戏的存档换掉，制造"快照与卡片不一致"。所以不做。

## 2. 落点：根绑到「应用数据文件夹」

引擎拼恢复目标是 `root.path + "/" + slot.relativePath`，所以根必须正好是那个**同时容纳
`memcards/` 与 `sstates/` 的目录**。

| | 方案 | 判断 |
|---|---|---|
| A | 根 = `/sdcard/ARMSX2`（数据根），槽位 = `memcards` / `sstates` | **采用**。两槽位天然分开，且 `bios/`、`cache/`、`hostfs/` 一律不在槽位里 |
| B | 根 = 数据根，槽位 = 数据根本身 | 不行，会把 `bios/`、`cache/`、`logs/` 一起同步 |
| C | 两个根（`memcards` 一个、`sstates` 一个） | 主页会变成两张卡片，且用户要指定两次目录；没必要 |

### 2.1 归一函数（唯一判据源）

适配器内部只有一个 `resolveRoot(path): String?`，`locate` / `probe` / 手动指定全部调它：

| 输入 | 归一结果 |
|---|---|
| `<root>`（自身含 `memcards/` 或 `sstates/` 子目录） | 原样 |
| `<root>/memcards` 或 `<root>/sstates` | 上跳一级 |
| `<root>/memcards/Mcd001.ps2`（手输到文件） | 上跳两级 |
| `<root>/ARMSX2` 之类不含上述子目录的目录 | 原样接受（`identify` 给出 0 个存档，见 §3 末） |

与 3DS 的差别：3DS 手输 user folder 必须**下钻**到身份目录，猜错就写进没人读的层级；
这里根就是用户自己选的那一层，没有可下钻的对象，所以只做"上跳到数据根"。

### 2.2 候选探测位置（`candidatePaths`）

| 类别 | 路径 |
|---|---|
| 固定 | `/storage/emulated/0/{ARMSX2,armsx2,ARMSX2 Data}` |
| 外置卷 | `/storage/<卷ID>/{同上}`（`/storage` 一级枚举，跳过 `emulated` / `self`，最多 8 个卷） |
| 绝不列 | `Android/data/com.armsx2/…` —— 那是「内部」选项的落点，读不到就不许出现在候选里 |

自动发现只认**含 `memcards/` 或 `sstates/` 子目录**的目录；一个都没命中是正常的
（用户还没跑过游戏），界面走既有的「手动指定目录」，类型 chips 加一条 **PS2**
（`AdapterRegistry.customRootType("ps2")`，`rootKey = "ARMSX2"`，`pathHint` 见上）。

## 3. 槽位：两个整目录

| 槽位 | `relativePath` | `SlotKind` | 含义 |
|---|---|---|---|
| 记忆卡 | `memcards` | `DIRECTORY` | 整卡一换全换（用户已认可） |
| 即时存档 | `sstates` | `DIRECTORY` | 所有游戏的快照放一起 |

两个槽位**各占一个 `gameId`**，所以在主页/恢复页是两条独立条目、各自记版本，互不牵连。

`identify` 的判据：子目录存在且**有可见文件**才算一个槽位；空目录不产槽位
（与 `WholeDirAdapter` 同一条规矩：让上传侧报"没有可上传的文件"不如这里就说 0 个）。
两个都没有 → 0 个存档，根上给说明"还没在 ARMSX2 里存过档"。

### 3.1 checksum

直接用引擎的目录聚合（`sorted(relPath + ":" + sha256(file))`）。注意一个真实风险：
**记忆卡是运行期反复写的**，游戏没退出时读到的可能是半张卡。所以引导里写死「同步前先退出游戏」，
并且不打算加"检测进程在跑就拦"这种闸门（做不到可靠，见 §11）。

## 4. 身份

| 槽位 | `platform` | `gameId` | `displayName` | `variant` | `saveKind` |
|---|---|---|---|---|---|
| 记忆卡 | `ps2` | `ps2:memcard` | `PS2 记忆卡` | `null` | `BATTERY` |
| 即时存档 | `ps2` | `ps2:savestate` | `PS2 即时存档` | `ps2-<ARMSX2 版本>` | `STATE` |

- `gameId` **不含路径也不含版本**：换数据目录、升 ARMSX2 都不裂身份。
- 即时存档打版本段（`SaveVariantResolver` → `ps2-3.0.3`），因为 PCSX2 系快照格式跨版本会变，
  拿错版本恢复出来是坏档。电池存档不打标签（与既有口径一致）。
- 唯一不稳定源：用户把记忆卡改成**文件夹格式**（`Mcd001/`）时目录内部结构变了，但槽位仍是
  `memcards`，云端路径不变——这是优点，格式转换不算换槽位。

## 5. 认什么 / 不认什么

| 目录 | 判定 | 说明 |
|---|---|---|
| `memcards/` 有可见文件 | **采集** | 文件卡 `.ps2` 与文件夹卡都走目录聚合 |
| `sstates/` 有可见文件 | **采集** | 含 `.p2s` / `.p2s.backup` / `.autosave.p2s` / `.resume.p2s` |
| `bios/` | 不采集 | 用户自己的 BIOS 文件，跨设备同步等于分发版权物 |
| `cache/`、`logs/`、`covers/`、`textures/`、`cheats/`、`patches/`、`inputprofiles/`、`hostfs/` | 不采集 | 缓存/封面/作弊码/本机手柄配置 |
| `snapshots/` | 不采集 | 截图，不是存档 |

## 6. 写回与闸门

| 闸门 | 规则 | 为什么 |
|---|---|---|
| 槽位形态白名单 | `slot.relativePath` 必须是 `memcards` 或 `sstates`，其余**拒绝写** | 云端路径可能被历史数据污染；写进 `bios/` 或 `hostfs/` 是往程序目录里塞文件 |
| 合并语义 | 按文件相对路径覆盖，**本地多出来的文件保留** | 与 `WholeDirAdapter` 一致；删文件等于替用户执行删除 |
| 父目录 | 根不存在时由引擎 `ensureParents` 建；适配器用 `mkdirsDeep` | 已知坑：安卓 `mkdirs` 只建一级 |
| 覆盖前备份 | 引擎 `SaveBackup`（`.bak`，保留 N 份） | 既有能力 |
| 写后核对 | 引擎逐文件比哈希 | 既有能力；`writeBack` 必须把那一版的**每个**文件都落到目标目录下 |
| 恢复前闸门 | `restoreBlockerOfSlot(slotPath)`：非白名单形态 → 给原因、不可勾 | — |
| 根级说明 | 走 `rootNotice(binding)` 独立字段 | 不许塞 `note`（会被探针 warning 顶掉，已踩过） |

## 7. 界面：状态 × 文案 × 按钮 × 禁用条件

### 7.1 主页根卡片

| 状态 | 标题 | 第二行 | 说明（`rootNotice` 通道） | 按钮 |
|---|---|---|---|---|
| 两槽位都在 | `PS2` | `记忆卡 + 即时存档 · /storage/emulated/0/ARMSX2` | —（不显示） | 同步 / 修改存档目录 / 移除 |
| 只有记忆卡 | `PS2` | 同上 | `没找到即时存档——在 ARMSX2 里存过快照后才会出现` | 同上 |
| 只有即时存档 | `PS2` | 同上 | `没找到记忆卡——先在 ARMSX2 里存一次游戏内进度` | 同上 |
| 两个都空 | `PS2` | 同上 | `这个目录里还没有 PS2 存档——在 ARMSX2 里存过档后才会出现` | 同上 |
| 根不可写 | `PS2` | 同上 | 沿用探针原话（`capability != READ_WRITE`） | 同步**禁用**（既有机制） |

### 7.2 扫描页候选行

| 元素 | 文案 |
|---|---|
| 标题 | `PS2`（附版本，如 `PS2 · ARMSX2 3.0.3`） |
| 路径 | 数据根绝对路径，如 `/storage/emulated/0/ARMSX2` |
| 适配器原话（`caveat` 通道，不被探针顶掉） | `记忆卡是整卡同步、即时存档是所有游戏放一起；两者都不按游戏分开。前提：ARMSX2 的「应用数据文件夹」选在共享存储里（不能是内部的 Android/data）` |
| 证据行 | `N 个存档（记忆卡 1 · 即时存档 1）` |

### 7.3 恢复页

| 云端槽位 | 状态行 | 可勾 | 说明 |
|---|---|---|---|
| `memcards` | `PS2 记忆卡（整卡）· 云端 N 个版本` | ✅ | 沿用通用机制：默认只勾"本地没有"的，"本地已有不同版本"要人主动勾；覆盖前留 `.bak` |
| `sstates` | `PS2 即时存档（全部游戏）· 云端 N 个版本` | ✅ | 同上；不同 ARMSX2 版本的版本段会折叠到"另有 N 个不同架构/系统的版本" |
| 其他任何形态（`bios`、`saves`、`hostfs`、带子路径的旧数据） | 红字：`这一版的路径不是 PS2 存档目录（只认 memcards 与 sstates），恢复后 ARMSX2 也读不到` | ❌ | 走 `restoreBlockerOfSlot` |

**"整卡 / 全部游戏"为什么写进槽位名而不是单独一行提示**：恢复页每行只有一个能由适配器
自由填的文本位（`displayName`），没有逐条目的备注通道；要加就得动 `PullItem` 与
`CloudPullService`，与"引擎零改动"这条结论冲突。而粒度恰恰是 PS2 最容易误解的地方——
"恢复一版记忆卡"听起来像只影响一个游戏，实际是整张卡一起换。写进名字是唯一能在
**恢复那一刻**说清、又不改引擎的办法。

### 7.4 结果页

不新增计数、不新增文案。

## 8. 引导文案（用户要照着做的三步）

1. 首启向导第 01 步选**「自定义文件夹」**，指向共享存储里的一个目录（如 `/sdcard/ARMSX2`），
   不要用「内部」（那是 `Android/data`，我们读不到）。
2. 系统会先要「所有文件访问权限」，允许后再用选择器选目录——**这两步缺一个都不生效**。
3. 进游戏存一次动手档、存一次即时存档，`memcards/` 与 `sstates/` 才会出现。
4. **同步前先退出游戏**：记忆卡是运行期反复写的，游戏没退时读到的可能是半张卡。

## 9. 引擎与工程改动清单

| 文件 | 改动 | 备注 |
|---|---|---|
| `domain/GameIdentity.kt` | `PLATFORM_PS2 = "ps2"`、`fun ps2(slot: String)` | 纯常量 |
| `emulator/Ps2Adapter.kt` | **新增**：`id = "ps2"`、包名 `com.armsx2`、`resolveRoot` / `candidatePaths` / `locate` / `identify` / `writeBack` / `restoreBlockerOfSlot` / `rootNotice` + `SaveVariantResolver` | 只实现既有 SPI + 一个旁路端口 |
| `data/SyncEngineFactory.kt` | `adapters += Ps2Adapter(fs, inventory)`；`customRootType("ps2", rootKey = "ARMSX2", pathHint = /storage/emulated/0/ARMSX2)` | rootKey 必须与 `locate` 一致 |
| `sync/Stores.kt` | `byGameId` 加 `"ps2" -> Ps2Adapter.ID` | 漏了恢复页会说"没有能写回这个游戏的模拟器" |
| `sync/EmulatorNames.kt` | `"ps2" -> "PS2"` | 单一映射源 |
| `AndroidManifest.xml` | `<queries>` 加 `com.armsx2` | `ArchitectureGuardTest` 有守护用例比对，漏了直接红 |
| `spi/KnownPackages.kt` | 白名单加 `com.armsx2` | 同上 |

**不改**：`SlotKind`、`SaveSlot`、`SlotHasher`、`WebDavBackend`、`CloudPullService` 恢复主链、
`SaveBackup`。PS2 的形态刚好落在既有 `DIRECTORY` 槽位能力里。

## 10. 测试计划

单测（`commonTest/.../emulator/Ps2AdapterTest.kt`，目标 ≥ 12 例）：

| # | 用例 | 断言 |
|---|---|---|
| 1 | 数据根 / `…/memcards` / `…/sstates` / `…/memcards/Mcd001.ps2` 四种输入 | 归一到同一个根 |
| 2 | 只有 `memcards` | 1 个槽位，`relativePath == memcards` |
| 3 | 只有 `sstates` | 1 个槽位，`relativePath == sstates` |
| 4 | 两个都有 | 2 个槽位，`gameId` 互不相同 |
| 5 | 两个子目录都空 | 0 个槽位 + `rootNotice` 有说明 |
| 6 | 根下只有 `bios/` `covers/` `snapshots/` | 0 个槽位（不误采） |
| 7 | 两个不同数据根（`/sdcard/ARMSX2` 与 `/storage/XXXX/ARMSX2`） | **同一个** `gameId`（跨设备一致） |
| 8 | `writeBack` 到 `memcards` | 文件逐字节到位，本地多余文件保留 |
| 9 | `writeBack` 槽位路径 `bios` / `saves` / `memcards/Mcd001.ps2` | 拒绝，错误信息可读 |
| 10 | `restoreBlockerOfSlot` 合法/非法形态 | 前者 null，后者给原因 |
| 11 | `variantFor("ps2:savestate", "sstates")` / `("ps2:memcard", "memcards")` | 前者 `ps2-<ver>`，后者 `null` |
| 12 | `candidatePaths` | 不含任何 `Android/data` 路径 |
| 13 | `saveKindOfSlot` | `memcards` → `BATTERY`，`sstates` → `STATE` |

真机整链（9R + ARMSX2，**需要真 BIOS + 一个 PS2 游戏**）：

1. 向导走完 → 确认 `/sdcard/ARMSX2/{memcards,sstates}` 真的生成；
2. 扫描 → 认出 `PS2`，两槽位都在；
3. 上传 → 云端出现 `ps2:memcard` 与 `ps2:savestate` 各一版；
4. `rm -rf` 本机两个目录 → 恢复 → 逐文件 `md5sum` 与删除前一致；
5. 进游戏看进度在（记忆卡）与快照能读（即时存档）；
6. 再存一次档 → 下一轮同步应判"本地改了"并上传新版本（证明不抖）；
7. **验"是否实时落盘"**：游戏运行中 `ls -l` 看 `Mcd001.ps2` 的 mtime 是否变化——
   这一条是 PS2 唯一还没被证伪的风险点。

### 10.1 真机实测记录（2026-12-14，9R / ARMSX2 3.0.3 / 无 BIOS）

没有 BIOS 与游戏，所以只跑了"文件层"的四步；第 5–7 步见 §10.2 的替代结论。

| 步 | 结果 | 证据 |
|---|---|---|
| 1 | 通过 | 扫描页 `ARMSX2 v3.0.3 · /storage/emulated/0/ARMSX2 · 2 个条目 · 2 个存档` |
| 2 | 通过 | 主页 `PS2` 卡：`1 个游戏存档 · 1 个即时存档` |
| 3 | 通过 | 云端 `games/ps2_memcard-76117269/memcards/`、`games/ps2_savestate-756d0111/sstates/` 各一版 |
| 4 | 通过 | `rm -rf` 两个目录 → 恢复：记忆卡 md5 `a1fb1b5b…`、快照 md5 `e6b42de4…`，与删除前逐字节一致；文件名仍是 `SLUS-20062 (0F32A1C4).00.p2s` |

第 4 步第一次是**失败**的，抓到的正是 v1.79 那个 `escLeaf` 缺陷：云端版本里的文件名被 `esc()`
有损转义成 `SLUS-20062__0F32A1C4_.00.p2s-170b3b35`，下载后名字变了 → 聚合校验（带相对路径）
当场对不上 → `云端版本校验失败（checksum 与内容不符）`。改成可逆转义后重传，云端名字为
`SLUS-20062~20~280F32A1C4~29.00.p2s`，恢复出来与本地同名字、同 md5。

**旧格式版本不可修复**：`esc()` 丢掉的字符（空格→`_`、括号→`_`）在云端名字里已经不存在，
无法还原。这类版本（v1.79 之前上传、且槽位内有非安全文件名）只有一条出路——
**在恢复页「删除这版」，然后在本机重新同步一次**（新版会用 `~HH` 名字重传）。
`unescLeaf` 对没有 `~` 的名字原样返回，正是为了不把老数据当转义串解坏。

### 10.2 第 5–7 步：用上游源码替代，不做运行验证

ARMSX2 官方明示不含 BIOS/游戏（"用户必须自行提供合法取得的 BIOS 文件与游戏备份"），
没有自有 PS2 就无从取得 BIOS。所以第 7 步不靠实测，改看 PCSX2 源码（ARMSX2 基于 PCSX2 2.7）：

`pcsx2/SIO/Memcard/MemoryCardFile.cpp`：

- `FileMemoryCard::Save()`：`Seek` + `fwrite` **立即写**，但**没有 `fflush` / `fsync`**；
- `FileMemoryCard::EraseBlock()`：同样立即 `fwrite`，同样不 flush；
- 卡片校验和（`0x210`）**只在 `Close()` 里回写**，随后 `fclose` 隐式刷盘。

三条推论，比"实时落盘"这句含糊话有用得多：

1. **不会读到撕裂的卡**：字节都经 `std::FILE*` 缓冲，我们另进程读到的是已 `write()` 的部分，
   看不到模拟器还在自家缓冲区里的半块——最坏是"内容滞后"，不是"半个块"。
2. **mtime 也不会实时变**：528 字节的块写在 stdio 默认缓冲里，通常要攒到 4 KB 或 `Close()` 才落盘。
   所以第 7 步的假设**不成立**，引导里必须写"先退出游戏再同步"，不能指望边玩边同步。
3. **运行中同步会截到 stale checksum**：`0x210` 是关游戏时才写的，运行中拷走的卡可能
   "数据新、校验和旧"。这种卡能不能被 PS2 接受**未验**（PCSX2 读卡不校验，BIOS/游戏是否校验没测），
   所以照样按"退出游戏再同步"处理，不去赌。

### 10.3 BIOS 是硬门槛，没有绕过入口（2026-12-14 真机确认）

想验运行层时先试过"不要 BIOS 也进 App"这条路，结论是**进不去**：

- 首启向导共三步（01 应用数据文件夹 / 02 BIOS 位置 / 03 ROM 位置），
  第 02 步只有「选择 BIOS」一个选项，**没有跳过按钮**；
- 点「下一步」无任何反应，界面停在原地（不是报错弹窗，是直接不响应）；
- 缓存里塞 4 MB 全零文件也被拒：「No PlayStation 2 BIOS files were found in that folder.」，
  所以它不是"有文件就放行"，会校验内容。

推论：**没有 BIOS 连主界面都到不了**，记忆卡管理器（APK 里有 `assets/memcard/icon_shapes.txt`，
说明功能存在）也进不去。运行层不可能靠"绕过 BIOS"验，只能真 BIOS。

PS2 BIOS 是 Sony 的版权固件，没有任何合法免费分发渠道；对着这块不做下载，
唯一正当来源是用户从自己的主机 dump。**别再去 GitHub 找 `ps2bios` 仓**——
那类仓全是盗版镜像，除了版权问题，文件还常是截断/拼装的，拿它验出来的结论也不可信。

### 10.4 运行层实测（2026-12-14 下午，9R / ARMSX2 3.0.3 / scph39001.bin）

BIOS 用的是用户自有 78P01 上那套 RetroArch BIOS 包
（`/storage/sdcard0/RetroArch/system - bios- small-full/pcsx2/bios/`），取 `scph39001.bin`
（4 194 304 B，USA v01.60 2002-07-02）拷进 `<数据根>/bios/`，向导第 02 步识别为
`scph39001.bin · USA v01.60(07/02/2002) · Console`。

**ARMSX2 的真实目录结构**（进主界面后生成，与早先从 `libemucore.so` 字符串推的清单有出入）：

```
PCSX2-Android.ini  bios/  bugreports/  cache/  cheats/  covers/  gamesettings/
hostfs/  inputprofiles/  logs/  memcards/  patches/  resources/  roms/  snaps/
sstates/  textures/
```

截图目录是 `snaps`（不是 `snapshots`），另外多出 `gamesettings` / `hostfs` / `resources` /
`textures` / `bugreports`。两个存档目录 `memcards` / `sstates` 与设计一致，适配器不用改。

**记忆卡管理器不依赖 BIOS 就能建卡，但它不格式化**：「+ 新建记忆卡」出的是 8 650 752 B
（8 MB + ECC）的文件，实测卡头全是 `0xFF`，PS2 读进去仍提示 `Unformatted`。
所以"App 建出来的卡"≠"能用的卡"，必须在 PS2 本体里格式化一次。
（入口在抽屉「记忆卡」，可建 8/16/32/64 MB，类型分文件 / 文件夹。）

用 BIOS 格式化后才是真卡：卡头 `Sony PS2 Memory Card Format 1.2.0.0`，
PS2 记忆卡画面显示 `Memory Card (PS2)/1 · 7,998 KB Free`。

**整链复验（真 8 MB 卡，不是当初手搓的 256 KB）**：

| 步骤 | 结果 |
|---|---|
| 基线 md5 | `Mcd001.ps2` `00c71b7083564c34dc19e688afdbc933`、`mcd002.ps2` `914e26ce…` |
| 同步 | 云端生成 `v20261214T011317Z`，两个文件各 8 650 752 B |
| 删掉本机 `memcards/*` 后恢复 | `已恢复 1 个存档，跳过 49 个` |
| 恢复后 md5 | 与基线**逐字节一致** |
| 再启 BIOS 读卡 | `7,998 KB Free · No data`，**没有**退回 `Unformatted` |

结论：**记忆卡这条运行层通了**——PS2 本体格式化出来的 8 MB 结构（superblock + FAT + 目录 + ECC）
完整穿过"上传 → 云端 → 下载 → 写回"，PS2 重新解析认可。

**即时存档仍缺样本**：`.p2s` 只能在游戏运行时产生。现有的
`SLUS-20062 (0F32A1C4).00.p2s` 是手搓的 128 KB 填充文件，ARMSX2 读它不是合法快照，
所以"快照恢复后能不能读出来"这一条仍未验，要等真实游戏备份。

一个顺带的观察：BIOS 跑完退出后，两个卡文件的 mtime 变了（09:15 → 09:17）但 md5 没变——
正好印证 §10.2 的 `Close()` 回写：关模拟器时它确实重写了一次卡，写回的是同一个校验和。

### 10.5 换机实测（2026-12-14 下午，9R → RK3528 盒子）

换机是这类同步工具的真正卖点，而 PS2 是整机级粒度、最容易在换机时出问题的那个，
所以单机"删了再恢复"通过后必须再验一次跨设备。

**两台设备的差异**（越不同越能暴露假设）：

| | A 机 | B 机 |
|---|---|---|
| 硬件 | OnePlus 9R（SM8250） | RK3528 电视盒子（Cortex-A53，Mali-450） |
| 系统 | Android 14 / API 34 / arm64-v8a | Android 13 / API 33 / arm64-v8a |
| 本机 ID | `d886aa57…` | `d8dc7453…`（全新安装，ID 重生成） |
| ARMSX2 | 3.0.3（armv8.2 变体） | 3.0.3（legacy armv8.0 变体） |
| GPU 能力 | GLES 3.2 + Vulkan | **只有 GLES 2.0** |

**结果：文件层换机通过，运行层在 B 机做不到。**

| 项 | 结果 |
|---|---|
| 扫描/绑定 | B 机扫描页认出 `ARMSX2 v3.0.3 · /storage/emulated/0/ARMSX2 · 17 个条目 · 0 个存档`，绑上后 `rootNotice` 正确说"这个目录里还没有 PS2 存档" |
| 恢复页条目 | `PS2 记忆卡（整卡）`、`PS2 即时存档（全部游戏）`，版本行标 `来自另一台设备（d886aa57）` |
| 恢复后 md5 | `Mcd001.ps2` `00c71b70…`、`mcd002.ps2` `914e26ce…`、`SLUS-20062 (0F32A1C4).00.p2s` `e6b42de4…`，**三份与 A 机逐字节一致** |
| 文件名还原 | 快照落地名仍是 `SLUS-20062 (0F32A1C4).00.p2s`（`escLeaf` 的 `~HH` 转义跨机解开正确） |
| 结果文案 | `已恢复 20 个存档，跳过 30 个` |
| B 机启动 BIOS | ❌ `This GPU driver offers only OpenGL ES 2.0, which ARMSX2 cannot use; the OpenGL renderer needs OpenGL ES 3.0 or newer` |

所以 B 机**只能验文件层**：卡与快照搬运正确，但"PS2 本体重新认可这张卡"这一步只有 A 机做得到。
这不是产品的残缺——用户真换机时新设备当然是能跑模拟器的那台；这里只是手头没有第二台够格的安卓设备。

**两个踩到的坑（都会重复踩）**：

1. **ARMSX2 有两个 CPU 变体**。`ARMSX2-3.0.3-a13-armv8.2-sdk33.apk` 用了 LSE atomics（ARMv8.1+），
   装在 Cortex-A53（ARMv8.0）上会直接弹"此版本的 ARMSX2 无法在此设备上运行"。Cortex-A53 /
   A72 这类老核必须换 `ARMSX2-3.0.3-legacy-armv8.0-sdk26.apk`。
2. **「添加自定义模拟器」得到的不是 Ps2Adapter**。那个入口走的是 `WholeDirAdapter`
   （整目录当一份存档），填 `/sdcard/ARMSX2` 会把 17 个子目录连同 **`bios/scph39001.bin`** 一起传上云
   （实测 96 个文件），恢复页分组还显示成 `Custom · PS2`。X 档必须走**扫描页**的 `ARMSX2` 卡片
   （卡片在列表靠下，要往下滚）——那条路才会拿到 `ps2:memcard` / `ps2:savestate` 两个槽位。
   > 顺带一个产品层面的观察：自定义目录模式对"看起来像模拟器数据根"的路径没有任何提示，
   > BIOS 这种版权物就这么上了云。这一条记在 `§11`，属于"自定义目录"的固有性质，暂不改代码。

### 10.6 换机运行层实测（2026-12-14 晚，9R → razr 2022）

§10.5 的 B 机（RK3528 / Mali-450 / GLES 2.0）只能验文件层——它开不了 BIOS。
razr 2022（XT2251-1，骁龙 8+ Gen1）GPU 是 **GLES 3.2 + Vulkan 1.1**，是第一台能跑 BIOS 的 B 机，
所以补上了最后一块：换机后 **PS2 本体能否重新认可从云端恢复的卡**。

**设备**：razr 2022 / Android 14 / arm64 / 7.4 GB / GLES 3.2 + Vulkan（本机 ID `db2bfbc9`）；
ARMSX2 装 `a13-armv8.2` 变体（8+ Gen1 支持 LSE）。BIOS 从 9R 拷真 `scph39001.bin`（md5 `d5ce2c7d…`，与盒子一致）。

**向导踩坑（新机必现，记下来省得重踩）**：
1. razr 折叠屏 `screencap -p` 会先输出一段 `[Warning] Multiple displays…` 前缀再输出 PNG；
   截图要剥掉前缀（找 `\x89PNG` magic），`-d 0` 参数这版 screencap 不支持。
2. 数据根选「自定义文件夹」→ 系统「所有文件访问权限」页的开关 UI 可能不刷新，
   用 `appops set com.armsx2 MANAGE_EXTERNAL_STORAGE allow` 直接授权后再返回，SAF 才认。
3. BIOS 选择要**进到 `bios/` 目录后点"使用此文件夹"**（SAF 是目录选择模式，单击文件无效；
   授权 `bios` 目录后 ARMSX2 自己扫出 `scph39001.bin · USA v01.60`）。ROM 同理选一个空 `roms/` 目录即可过向导。
4. SaveSync 填凭证：服务端下拉选「**WebDAV（自己填地址）**」，地址 `http://192.168.1.68:8080`（不带路径），
   账号 `savesync` / 口令见测试凭证，三字段用 `input keyevent 61`（TAB）导航。
   **razr 默认是讯飞输入法，会把 `:`/`.` 转全角导致地址串位**，切到原生拉丁输入法
   （`settings put secure default_input_method com.android.inputmethod.latin/.LatinIME`）后 ASCII 正常。

**关键结论：换机运行层通了。**

| 步骤 | 结果 |
|---|---|
| razr 建卡 | 记忆卡管理器「+」建的 `MemoryCard.ps2` 是全 FF（8 650 752 B），PS2 读 `Unformatted`；未挂槽，是多余的 |
| ARMSX2 自动生成 | 首次进 BIOS 时自动生成 `mcd001.ps2`/`mcd002.ps2`（挂卡槽 1/2），也全是 FF |
| SaveSync 绑定 | 扫描页只勾 ARMSX2 卡片 → 主页 `PS2 · /storage/emulated/0/ARMSX2` |
| 从云端恢复 | 恢复列表见 `PS2 记忆卡（整卡）`，标「来自另一台设备（d886aa57）」，云端 09:13；提示"本地已有不同版本，勾选会覆盖"（备份到 `savesync-bak/`）→ 勾它 → `已恢复 1 个存档，跳过 56 个` |
| 恢复后 md5 | `mcd001.ps2` `00c71b70…`、`mcd002.ps2` `914e26ce…`，与 9R **逐字节一致**；卡头 `Sony PS2 Memory Card Format 1.2.0.0` |
| **razr BIOS 重读卡** | ✅ `Memory Card (ps2)/1 · 7,998 KB Free · No data`，**没有**退回 `Unformatted` |

**按键技巧（决定成败）**：BIOS 里 `input tap` 有时收不到（按下-抬起太快），
用 `input motionevent DOWN <x> <y>` + sleep 0.3 + `input motionevent UP <x> <y>` 模拟真实按压才稳定。
虚拟手柄 X 键在 1080×2400 屏上是 `(910, 1566)`；主菜单连按 X 进 Memory Card，卡选择画面再按 X 进卡详情。
（首启要穿过语言/时区/DST 一串偏好设置，全是 X 连按。）

所以整条链现在是：**9R 格式化真卡 → 上云 → razr 换机恢复 → razr BIOS 读卡认可**。
这补上了 §10.5 只到文件层的缺口——用户真换机时新设备当然能跑模拟器，运行层验证到此闭环。

### 10.7 即时存档整链实测（2026-12-14 晚，razr 2022 + 战神1 真人游戏）

真实游戏样本到了：razr 的 `/sdcard/roms/ps2/` 下有 5 个 ISO（FFX 英/日 ×2、战神1/2 中文汉化、生化危机 CVX），
**空间只剩 12 GB，20 GB 的游戏不能复制**。做法是让 ARMSX2 的 ROM 目录直接指过去
（设置向导 / 更改文件夹 → 第 03 步移除空的 `ARMSX2/roms` → 添加 `/sdcard/roms/ps2` 并授权 → 完成向导 → 刷新游戏列表：
扫出 5 个游戏，含战神1 `SLAJ-97398`）。**即时存档落在数据根的 `sstates/`，与 ROM 目录位置无关**，SaveSync 绑定不变。

**产生/读取快照的界面入口（别再摸错）**：暂停菜单（⏸）→ 滚到「载入 / 管理存档」（卡槽 1–6）→
点「即时存档」(↥) 或「载入」(↧) → **两者打开的是同一个槽位管理页** → **点一张卡槽卡片 = 执行**：
点卡槽 1 存 → 提示 `Saved state to slot 0.`；点卡槽 1 读 → 提示 `Loaded state from slot 0.`
（logcat 同步打 `OSD [LoadStateFromSlot]: Loaded state from slot 0.`）。页面顶上的「导入」是导入外部快照，不是保存。

| 步骤 | 结果 |
|---|---|
| 游戏启动 | 战神1 中文版（`SLAJ-97398` / CRC `CA052D22`）标题画面正常渲染 |
| 生成快照 | `sstates/SLAJ-97398 (CA052D22).00.p2s`，**10 286 995 B**，md5 `07d6e3a9…` |
| 同步上云 | 主页立刻显示 `1 个即时存档`；云端 `ps2_savestate-756d0111/sstates/v20261214T110220Z-db2fbbc9-…/` 同名文件 md5 一致 |
| 删本机 | 主页变为「没找到即时存档（sstates/）」 |
| 从云端恢复 | 勾 19:02:21「来自本机」版（08:34 版来自 d886aa57，那是 §10.4 之前手搓的 128 KB 假快照）→ `已恢复 1 个存档，跳过 56 个` → 文件 10 286 995 B，md5 一致 |
| **读档** | ARMSX2 载入槽位 1 → 提示 `Loaded state from slot 0.`，画面回到快照时刻 ✅ |

至此 PS2 适配器的**两条运行层链路（记忆卡、即时存档）都验通**，缺口清零。
顺带：razr 同步后 `ps2_memcard` 槽位多了一版 `v20261214T110220Z-db2fbbc9`（内容与 9R 那版 md5 相同，只是文件 mtime 变）→
主页出现「3 个存档在云端有两份不同内容」，属正常多版本并存（不自动删）。

### 10.8 双向交叉验证（2026-12-14 晚，razr 2022 ↔ 9R）

§10.6 / §10.7 都是单向（9R 的卡 → razr、razr 的快照 → 本机回读）。补跑反向，并专门验证一个只有跨机才暴露的点：
**9R 的槽 1 文件名是 `Mcd001.ps2`（大写 M），razr 是 `mcd001.ps2`（小写）**——整目录槽位按内容 checksum 合并，
但版本里记录的文件名大小写不同，落到对方机器会不会变成两份 / 覆盖不到？

| 步骤 | 结果 |
|---|---|
| razr 新建卡 | ARMSX2 侧边栏「记忆卡」→ ＋ → 默认名 `MemoryCard`、8 MB、文件 → `memcards/MemoryCard.ps2`（8 650 752 B，md5 `914e26ce…`，与 mcd002 相同 = 已格式化空卡） |
| razr 自动同步 | 云端 `ps2_memcard-76117269/memcards/` 多出第三版 `v20261214T111620Z-db2fbbc9-8757036d/`，3 个文件：`mcd001.ps2`、`mcd002.ps2`、`MemoryCard.ps2` |
| 9R 自动同步 | 10 分钟周期到点自动拉下：`memcards/` 多出 `MemoryCard.ps2`（md5 `914e26ce…` 一致）；**`Mcd001.ps2` 保持大写原名，没有出现第二份小写文件**（/sdcard FUSE 大小写不敏感，写入命中已有文件）；3 文件 md5 与 razr 逐字节一致 |
| 9R ARMSX2 记忆卡页 | 列出 3 张卡：`Mcd001.ps2`（✓卡槽 1）、`mcd002.ps2`（✓卡槽 2）、`MemoryCard.ps2`（未挂槽），均 8.3 MB（截图 `docs/screenshots/cross_9r_memcards_3.png`） |
| 9R 从云端恢复快照 | 恢复页 PS2 即时存档展开 → 勾「云端 19:02:21 · 来自另一台设备（db2fbbc9）· arm64-v8a · API 34 · ARMSX2 3.0.3」→ `已恢复 1 个存档，跳过 51 个` → 落盘 `sstates/SLAJ-97398 (CA052D22).00.p2s` 10 286 995 B，md5 `07d6e3a9…` 与 razr 一致 |
| **9R 读 razr 的快照** | 9R 上装同一 ISO（`/sdcard/ARMSX2/roms/`，4.7 GB 从 razr 拷来）→ 启动战神1 → 载入槽位 1 → `emulog.txt`：`OSD [LoadStateFromSlot]: Loaded state from slot 0.` ✅ |

**结论**：双向都通。大小写差异不产生重复槽位（9R 端保留原名、内容逐字节一致）；
`.p2s` 在「同 ARMSX2 版本（3.0.3）+ 同 API/架构（arm64-v8a / API 34）+ 同 BIOS + 同 ISO」下**可跨机读**。

**过程中的两个坑**：
1. 9R 的 ARMSX2 这次启动**又出现首启向导**（应用数据被清过/重装过），走完向导（数据根仍是自定义文件夹 `/sdcard/ARMSX2`、BIOS 自动认出 `scph39001.bin`、ROM 位置 `ARMSX2/roms`）后 `memcards/` 原样被认——盘上文件不受影响，重走向导即可。
2. Git Bash 里给 `adb pull/push` 传 `/sdcard/...` 会被 MSYS 转成 Windows 路径（`C:/Program Files/.../sdcard/...`），先 `export MSYS_NO_PATHCONV=1`。
3. 9R 锁屏上滑别用屏幕中轴（会触发相机快捷键），用 `x=300` 起步：`input keyevent 224` + `input swipe 300 2000 300 500 200` + `input keyevent 82`。

**测试残留（保留，用户 2026-12-14 明确指示测试游戏不用删除）**：`MemoryCard.ps2` 这张测试空卡在 razr / 云端 / 9R 三处（未挂槽，不影响读卡）；4.7 GB 战神1 ISO 在 9R `/sdcard/ARMSX2/roms/`（`roms` 不在槽位白名单里，不参与同步）；razr 的 `/sdcard/roms/ps2/` 游戏原样保留。

## 11. 已知缺口（写死，别再反复提）

| 缺口 | 影响 | 处理 |
|---|---|---|
| **NetherSX2 / AetherSX2 不支持** | 它们的存档固定写 `Android/data/xyz.aethersx2.android/files/`，官方明确不能改（issue #27 “Not with how it's currently designed”），只能手动 Transfer Data | 不认、不猜、不绕过。用户问就说"换 ARMSX2" |
| **槽位是整机级** | 回滚会换掉所有游戏的记忆卡与快照 | 设计即如此，界面文案已写明；按游戏切会与共享卡片不一致，更糟 |
| **游戏里没退出就同步** | 卡内容滞后 + 校验和 `0x210` 未回写（见 §10.2），不是"半张卡" | 引导写死"先退出游戏"；不做进程检测（不可靠） |
| **v1.79 之前的 PS2 云端版本恢复不了** | 名字被有损转义，聚合校验必失败 | 恢复页「删除这版」+ 本机重新同步（§10.1） |
| **BIOS 不进同步** | 换机要自己拷 BIOS | 刻意如此（版权物） |
| **「添加自定义模拟器」会绕过上面的规则** | 那个入口是 `WholeDirAdapter`，把 `/sdcard/ARMSX2` 整个加进来会把 `bios/` 与 17 个子目录一起传上云（实测 96 个文件），槽位也变成 `custom:PS2` 而不是 `ps2:memcard` | PS2 必须走**扫描页的 ARMSX2 卡片**；自定义目录模式不加路径黑名单（那是用户显式选择，与"不替用户做判断"冲突），只在文档与 §10.5 写清 |
| **换机时新设备要能跑模拟器本体** | GPU 只有 GLES 2.0 的设备（如 RK3528 / Mali-450）能传文件、不能开 BIOS 验卡（§10.5） | 属设备能力，不是产品缺陷；文件层已验通，**运行层在 razr 2022（GLES 3.2）上也验通**（§10.6，恢复卡读成 7,998 KB Free）。**驱动补不了**（2026-12-14 核实）：Mali-450 属 Utgard 架构，ARM 官方 API 上限即 `OpenGL ES 1.1 or 2.0; OpenVG 1.1`，RK3528 datasheet 同写；开源侧 Mesa Lima 明写 `no OpenGL ES 3.x, no OpenCL or Vulkan planned`，Panfrost 只覆盖 Midgard（T 系）及以上；Mali-450 从无 Vulkan 驱动，软件 Vulkan（SwiftShader/lavapipe）在 4×A53 上跑 PS2 GS 不可用。要跑 PS2 只能换 Mali-G 系硬件（RK3566/3568 = G52、S905X3/X4 = G31、S922X = G52） |
| **没有 BIOS 连 App 都进不去** | 首启向导第 02 步硬卡，`下一步` 无响应、无跳过入口（§10.3） | 只能用自有主机的 BIOS；有 BIOS 后记忆卡已验通（§10.4） |
| ~~即时存档没有真样本~~ **已验通（2026-12-14 晚）** | 原缺口：`.p2s` 只能由游戏运行产生，手搓文件不是合法快照 | 用真实游戏（战神1 中文版）验通整链：产出 10 286 995 B `.p2s` → 上云 → 删本机 → 恢复 → 读档成功（§10.7），缺口清零 |
| **数据根在 `Android/data` 时读不到** | 用「内部」选项的用户扫不到 | 与 melonDS / 3DS 同一条策略 |
| **快照版本段只到 ARMSX2 版本** | 同一版本不同渲染后端（Vulkan/OpenGL）的快照兼容性未验 | 先按版本打标签；出问题再说 |

## 12. 拍板结果（2026-12-14）

1. **槽位粒度**：两个整目录（`memcards` / `sstates`）。
2. **即时存档打不打版本段**：打（`ps2-<ARMSX2 版本>`）。实现细节：版本名读不到（`null`）时**不打标签**
   ——与 PPSSPP / DraStic 同一条既有口径，猜一个版本比没有标签更危险；版本名是空串时写 `ps2-unknown`，
   明说"这台机器不知道版本"。
3. **界面文案**：§7 的三张表照此实现。

4. **运行层部分验通**（2026-12-14）：一开始因为 PS2 BIOS 没有合法免费来源，第 5–7 步改由 PCSX2 源码
   给结论（§10.2）。后来用自有 78P01 上那套 BIOS 补做了真机验证——**记忆卡整链已验通**
   （真 8 MB 卡同步 → 删 → 恢复 → BIOS 重新读为 `7,998 KB Free`，§10.4）；
   **换机运行层也验通**（9R → razr 2022，§10.6）；**即时存档整链 2026-12-14 晚用真实游戏验通**（§10.7）；
   **双向交叉验证通过**（razr → 9R，记忆卡新增文件与即时存档跨机载入，§10.8）。
   引导照旧写死「先退出游戏再同步」。

实现时的两处补充（都是既有惯例，不是新决定）：

- **空数据根也允许绑定**（§2.1 第 4 行）：向导刚选完目录、一次游戏都没跑时两个子目录都不存在，
  这时拒绝会让用户连绑定都建不了；"0 个存档"本来就该由 `identify` 说，而不是路径被拒。
- **只有隐藏文件的目录算空**：一个只剩 `.nomedia` 的 `memcards/` 若算一个槽位，上传侧会以
  "没有可上传的文件"失败，在同步时变成一条错误。
