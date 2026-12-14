# 设计：Vita3K（PS Vita）适配器 —— 0.3.31 / 架构 v1.81

> 对应代码：`savesync/composeApp/src/commonMain/kotlin/dev/savesync/mobile/emulator/Vita3KAdapter.kt`
> 契约单测：`commonTest/.../emulator/Vita3KAdapterTest.kt`（27 例）
> 真机调研与验收：razr 2022（`ZY22G2JHJG` / Android 14 / arm64-v8a / API 34 / Vita3K Android 官方 v12 `0.2.0-12`）

## 1. 模拟器形态（真机调研，2026-12-14）

Vita3K Android 官方最后一版是 **v12（0.2.0-12，2024-06-06）**，包名 `org.vita3k.emulator`，
在 Android 14 上正常运行。它的存档不是普通的「游戏存档目录」，而是完整模拟的 VitaFS：

```
<数据目录>/                          ← 首启向导「Select a pref path → Change Emulator Path」经 SAF 选的目录
  ux0/
    user/00/
      savedata/
        GRZB00002/                   ← 一个游戏一个存档目录（整目录槽位）
          游戏自己定的文件…（data0001.bin、sce_sys/param.sfo 等）
      user.xml
    app/ data/ patch/ …              ← 不采
  os0/ vs0/ ur0/ …                   ← 不采
```

### 1.1 落点外置（X 档路线）

- **默认落点读不到**：`/storage/emulated/0/Android/data/org.vita3k.emulator/files/vita/ux0/…`
  ——`Android/data` 是 X 档屏障（`MANAGE_EXTERNAL_STORAGE` 也读不到，见 `docs/决策-X档存储接入.md`）。
- **v12 起支持自定义数据目录**（Release 12 更新日志：“Allow any folder to be specified as the OS/game data folder”）：
  向导里先跳系统「所有文件访问」开关 → 再走 `ACTION_OPEN_DOCUMENT_TREE` 选目录 → 代码用
  `Os.readlink("/proc/self/fd/<fd>")` 把 `/mnt/user/…` 换成真实 POSIX 路径（`Emulator.java` tag v12 核对）。
  **选完整个 VitaFS 根（ux0/os0/vs0/ur0…）都搬过去**，重启保持；旧的 `Android/data/.../files/vita` 只剩空骨架。
- 因此与 3DS 同构、走「落点外置」：**不重写 `content://` I/O**，用户必须在 Vita3K 首启向导里把数据目录选到共享存储
  （一次即可）。适配器的候选路径里**不会列** `Android/data`——列出来等于骗人。

### 1.2 固件与用户

真机装齐两件官方 PUP（`PSVUPDAT.PUP` 3.74 133.8 MB、`PSP2UPDAT.PUP` 字体 3.73 56.8 MB）、
创建 User1 后生成 `ux0/user/00/user.xml`；当前版本**只同步用户 00**（2026-12-14 用户拍板）。

### 1.3 没有即时存档

Vita3K 没有 save state 功能（只有游戏内存档），所以本适配器**不实现 `SaveVariantResolver`**、槽位全是 `SaveKind.BATTERY`。

### 1.4 `ux0/data` 不采

社区文档与真机调研都表明：官方存档 API（`sceSaveData`）落点是 `ux0/user/<nn>/savedata/<TITLE_ID>/`；
自制软件常直接用 stdio 写 `ux0/data/<名字>/`（实测开源 vitaSnake 的分数写在 `ux0/data/vitaSnake/highscores.txt`，
而 `savedata/GRZB00002/` 只是 Vita3K 建的空目录）。`ux0/data` 没有标题 ID、不是规范存档位，
采进来会把安装数据/配置混进存档槽位——**明确不采**，`rootNotice.note` 里写清楚。

## 2. 槽位与身份

| 项 | 决定 |
|---|---|
| 根 | `<数据目录>/ux0/user/00/savedata`（`ROOT_KEY = "savedata"`） |
| 槽位 | `savedata/<TITLE_ID>` **整目录**（`SlotKind.DIRECTORY`），`relativePath` 只有标题 ID |
| 标题 ID | 9 位字母数字（`[A-Za-z0-9]{9}`），如 `PCSE00001`、自制 `GRZB00002`；统一折叠成大写 |
| `gameId` | `vita:<TITLE_ID>`（`GameIds.vita`） |
| `displayName` | 标题 ID 大写（存档里没有可读游戏名，v1 诚实显示 ID） |
| 空目录 | `savedata/GRZB00002/` 下没有文件 → **不算槽位**（0 个存档是事实，不是错误） |
| 版本段 | 无（电池档恒 `variant = null`） |

引擎改动：**零**。`SlotKind.DIRECTORY`、目录 checksum 聚合、上传/下载/恢复主链全部复用 3DS 已有能力。

### 2.1 云端布局（真机实测）

```
games/vita_GRZB00002-<sha8>/
  GRZB00002/
    v20261214T154505Z-db2fbbc9-<ck8>/
      data0001.bin
      data0002.bin
      sce_sys/param.sfo
```

槽位路径不含数据目录、也不含 ux0 层级，换设备（数据目录选在别处）后 `gameId`/`slotPath` 都不变。

## 3. 根归一化与写回闸门

`resolveRoot(path)` 是**唯一判据源**（`locate` / `candidatePaths` / `normalizeRootPath` 共用）：
从输入路径逐层上跳最多 6 层，遇到 `…/ux0/user/00/savedata`（或某层的 `ux0/user/00/savedata`）且目录存在即返回。
所以用户填数据目录（`/storage/emulated/0/Vita3K`）、`ux0`、`ux0/user/00`、`savedata` 甚至某个游戏目录都能归一。

`normalizeRootPath` 认不出时给可执行的下一步：
- 没有 `ux0` → “这个目录下没有 ux0。Vita3K 的存档在数据目录里的 ux0/user/00/savedata，请填首启「Change Emulator Path」选的那个目录（例如 /storage/emulated/0/Vita3K）”
- 有 `ux0` 但还没有 `user/00/savedata` → “……还没有建立。先在 Vita3K 里创建用户并进游戏存一次档，再回来添加”

`writeBack(slot, source)`：
1. 槽位 `kind` 必须是 `DIRECTORY`；
2. `relativePath` 必须匹配 9 位标题 ID（形态白名单，同时供 `restoreBlockerOfSlot` 使用）；
3. 写回目标 `localRef` 的父目录必须是 `…/ux0/user/00/savedata`，且叶子名（大写后）必须等于标题 ID；
   否则拒绝：“写入目标不在 Vita3K 存档根下（根应是 …/ux0/user/00/savedata）”；
4. 源必须是目录；按相对路径逐文件覆盖，**本地多出来的文件保留**（merge 语义，不替用户删文件）。

`restoreBlockerOfSlot(slotPath)`：不是 9 位标题 ID 的云端槽位直接拦，文案
「这一版的路径不是 Vita3K 游戏存档目录（应为 9 位标题 ID），恢复后模拟器也读不到」。

## 4. 只认用户 00

2026-12-14 用户拍板：只同步 `ux0/user/00/savedata`，其他用户目录（`01`…）不扫。
若机器上存在其他两位数字用户目录，`rootNotice` 会明说“这台机器上还有其它 Vita3K 用户目录（01），只同步 00”，
不假装全都同步了。空目录时 `rootNotice` 提示“这个目录里还没有游戏存档——在 Vita3K 里进游戏存过一次档后才会出现”。

## 5. 代码改动清单

| 文件 | 改动 |
|---|---|
| `emulator/Vita3KAdapter.kt` | 新建：上述全部逻辑；包名白名单 `org.vita3k.emulator`；候选目录 `Vita3K` / `vita3k`（主存储 + `/storage` 外置卷）；`CAVEAT` 说明只同步用户 00、ux0/data 与系统数据不同步、前提数据目录在共享存储 |
| `domain/GameIdentity.kt` | 新增 `GameIds.PLATFORM_VITA = "vita"` 与 `GameIds.vita(titleId)`；platform 枚举说明 8→9 种 |
| `sync/Stores.kt` | `byGameId` 加 `"vita" -> "vita3k"`（目录槽位不能交给单文件适配器写回） |
| `sync/EmulatorNames.kt` | 加 `emulatorId == "vita3k" -> "Vita3K"` |
| `spi/KnownPackages.kt` | 加 `VITA3K = listOf("org.vita3k.emulator")` 并并入 `ALL` |
| `androidMain/AndroidManifest.xml` | `<queries>` 加 `org.vita3k.emulator` |
| `androidMain/.../SyncEngineFactory.kt` | 注册 `Vita3KAdapter(fs, inventory)`；`CustomRootType`「PS Vita（Vita3K）」，pathHint `/storage/emulated/0/Vita3K` |
| `commonTest/.../Vita3KAdapterTest.kt` | 新建 27 例契约单测 |
| `commonTest/.../KnownPackagesTest.kt` | `allAdapters()` 加 `Vita3KAdapter` |
| `androidUnitTest/.../ArchitectureGuardTest.kt` | 跨层引用基线 39→**42**（`EmulatorNames` 一行 + 工厂两处 `Vita3KAdapter.ID`），注释同步 |
| `composeApp/build.gradle.kts` | `versionCode 33→34`、`versionName 0.3.30→0.3.31` |

## 6. 单测（27 例）

覆盖：五种输入归一到同一根；无 `ux0` / 无 `savedata` 的拒绝文案；归一不建目录；槽位路径只含标题 ID、
`SlotKind.DIRECTORY`、`vita:<ID>`；换设备数据目录不同而 `relativePath`/`gameId` 不变；大小写折叠；
空目录不算存档；非 9 位目录名不认；只认用户 00 且根上说明；空目录根上提示；根不是 savedata 层不枚举；
只读根不枚举；错 `rootKey` 不枚举；电池档无版本；写回整目录逐文件到位并保留本地多余文件；
写回自动建目标目录；槽位/源非目录拒绝；脏槽位路径白名单拒绝；根不对拒绝写入；恢复前形态闸门；
候选不含 `Android/data`；外置卷命中；未装模拟器不报已接入；已有绑定优先返回；
包名/`EmulatorNames`/`Stores.byGameId` 归属。

## 7. 真机验收（0.3.31，razr 2022）

设备状态：Vita3K 官方 v12 + 双固件 + User1（`/sdcard/Vita3K`），数据目录已选在共享存储。

测试存档内容：`savedata/GRZB00002/` 下放 3 个文件模拟整目录槽位（`data0001.bin` 4096 B、`data0002.bin` 256 B、
`sce_sys/param.sfo` 124 B；**说明**：vitaSnake 自身不写 savedata，本次用文件填充该空目录以验整条同步链，
槽位内文件内容对适配器是不透明的——与 3DS「槽位里装什么由游戏决定」同一语义）。

| 步骤 | 结果 |
|---|---|
| 扫描 | 自动发现 Vita3K 卡片（`v0.2.0-12`），根归一为 `/storage/emulated/0/Vita3K/ux0/user/00/savedata`，读数「1 个条目 · 1 个存档」与 `CAVEAT` |
| 同步 | 同步完成（同轮其它根：上传 26 个 · 合并 7 个）；云端出现 `games/vita_GRZB00002-d24d8cf1/GRZB00002/v20261214T154505Z-db2fbbc9-71d8c448/{data0001.bin,data0002.bin,sce_sys/param.sfo}`，3 个 md5 与本地逐字节一致（`7bfb657e…` / `6344ae9c…` / `b2d592ec…`） |
| 清空本机 | 主页卡片变「这个目录里还没有游戏存档——在 Vita3K 里进游戏存过一次档后才会出现」「0 个存档 · 暂无存档」（`rootNotice` 真机生效） |
| 云端恢复 | 恢复页出现 Vita3K → `GRZB00002`，勾选后「恢复 1 个存档」→「已恢复 1 个存档，跳过 81 个」；3 个文件落回原路径，md5 与删除前逐一一致 |
| 恢复后状态 | `GRZB00002` 显示「已一致」；主页卡片「1 个存档 · 已同步」 |

### 7.1 验收过程中的设备状态说明

- 扫描页默认勾选全部可用候选（PPSSPP / RetroArch / PS2 / DuckStation / Vita3K 共 6 个目录），
  本轮确认时把 PPSSPP 与 RetroArch 也一并确认并同步了一轮（上传 26 个 / 合并 7 个，云端版本数 60→73）。
  验收后已用主页「移除」撤掉 PPSSPP 与 RetroArch 两个绑定（本地存档未删、云端版本仍在），
  设备绑定恢复为 DuckStation / PS2 / Vita3K。云端多出的 PPSSPP/RetroArch 版本是真实本地存档上传，未清理。
- 测试用 `GRZB00002` 三个文件与 Vita3K 固件/用户/vitaSnake 按“测试游戏不用删除”保留在设备上；
  `ux0/data/vitaSnake/highscores.txt` 仍在，且未被同步（边界按预期生效）。
- 本机 ID `db2fbbc9`；release 0.3.31 签名复用同一 keystore。

## 8. 边界与未做

- **未验证零售游戏产出的真实 savedata 结构**：手上没有可合法 dump 的正版游戏包；本次用填充文件验证
  整条同步/恢复链，槽位内文件结构按社区/官方文档（`ux0/user/00/savedata/<TITLE_ID>/`）确认。
- **未进游戏本体读取恢复后的存档**（文件字节与恢复前完全一致；Vita3K 没有提供可用的带存档自制游戏）。
- **多用户只支持 00**（拍板）；`01` 等不同步，在 `rootNotice` 里说明。
- **`ux0/data` 不采**（定位/设计见 §1.4）；若未来用户有明确需求，需要单独立项（无标题 ID、非规范存档位）。
- 默认落点在 `Android/data` 的机器必须先在 Vita3K 向导里改数据目录，否则扫描不到——这是 X 档路线的既定前提。
- 第二台真机 / 跨机恢复未做（单机闭环 + 单测已覆盖）。
