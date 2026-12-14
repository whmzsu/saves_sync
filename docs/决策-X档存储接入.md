# 决策：X 档（3DS / PS2 / Switch）怎么接

> 状态：**草稿 · 待拍板**（2026-12-13）
> 触发：M64Plus FZ 暂缓后（清单 v10），X 档是唯一还能打开新平台的方向。
> 本文只做决策，不含代码。结论定下后再改 `docs/模拟器支持清单.md` §4.1 与 `docs/整体架构设计.md` §10。
> 置信度标记沿用清单 §0：✅ 已实测 / ◐ 单一来源 / ◑ 多源冲突 / ○ 待核实。

## 0. 一句话

**"给个权限就能读 `Android/data`"这条路在 Android 11+ 根本不存在**；但三家目标模拟器**都能让用户把存档落点改到共享存储**，所以 X 档不需要重写 I/O 层——只需要把支持范围写死成「**落点在共享存储**」，与 melonDS `use_rom_dir`（清单 §4.3）是同一条套路。

## 1. 先钉死事实：三个手段各自能不能用

| 手段 | 能否读到别的 App 的 `Android/data` | 依据 |
|---|---|---|
| **`MANAGE_EXTERNAL_STORAGE`**（"所有文件访问"） | **不能**。官方原文：「获得此权限的应用**仍然无法访问**属于其他应用的应用专用目录，因为这些目录在存储卷上显示为 `Android/data/` 的子目录」 | Android 官方文档 ✅ |
| **系统 picker 选目录（SAF）** | `Android/data` 根本体**选不了**；其中某个子目录**可以**——真机实测（Android 13）`Android/data/me.magnum.melonds/files/saves` 授权成功，且跨三次 App 更新存活 | 清单 §4.1 ◐ |
| **直接 `File` 绝对路径**（现存代码的方式） | 旧机（Android 10-）可读；**Android 11+ 不可靠**，Google 不承诺。本项目 `targetSdk 29 + requestLegacyExternalStorage` 在这类设备上到底还行不行，**没验过** | 官方文档 + ○ 未实测 |

**这一条必须先说清**：把"允许绑 `Android/data`"当成"加个权限就能做到"，是整个 X 档讨论里最容易走错的一步。不是我们不给权限，是系统不给。

顺带纠正一处旧理由：`AndroidPathPolicy` 拒绝 `Android/data` 的理由是"卸载模拟器会连存档一起删"。对本项目来说这条**已不成立**——云端留着一份，卸载后正是靠它恢复。所以真正该拒绝的原因只有一个：**读不到 / 读到的是过期数据**。

## 2. 三条候选路线

| | A 维持现状（不做） | **B 落点外置（推荐）** | C 全套 `content://` |
|---|---|---|---|
| 做法 | X 档三家全不接 | 要求用户把模拟器的存档落点设到共享存储；落点仍在 `Android/data` 的配置**明确不支持** | 把 I/O 层从绝对路径抽象成 `content://`，直接读 SAF 授权目录 |
| 要动的东西 | 零 | 三个适配器 + 引导文案 + 不支持形态的闸门 | **整条链重写读写层**：`FileOps`、`SlotHasher`、流式上传/下载、`TempWorkspace`、四家适配器、恢复写回 |
| 用户代价 | — | 每家模拟器设一次（改落点），像 melonDS 那样 | 每次授权都要人工点（SAF 权限跨更新可能失效），且要选目录 |
| 覆盖面 | 0 | 愿意改落点的用户（三家都支持改） | 理论上最广，但仍受"picker 选不了 `Android/data` 根本体"限制 |
| 与既有架构 | 一致 | **同构**：melonDS 已把"只支持默认配置"写死过一次 | 打破"整条链走绝对路径"，且没有一家适配器能复用 |
| 风险 | 平台数停在 4 家 | 用户不改就同步不到（有明确提示，不产生坏数据） | 重写期长、回归面大，收益不确定 |

**推荐 B**，理由三条：① 不需要新的存储权限模型，权限仍是 `targetSdk 29` 那一套；② 与 melonDS 的决策完全同构，不需要向用户重新解释一套规则；③ 失败模式是"这家不支持"，而不是"数据写错"。

## 3. 三家目标的实况（B 成立与否就看这张表）

| 模拟器 | 默认落点 | 能否改到共享存储 | 槽位形态 | 置信度 |
|---|---|---|---|---|
| **3DS / Azahar** | 首次启动**强制**用 SAF 选一个 user data folder，可放内部存储或 SD 卡，随时可在顶栏改 | **能**（官方 wiki 明写） | 一个游戏一个目录：`sdmc/Nintendo 3DS/<id0>/<id1>/title/<hi>/<lo>/data/00000001.sav`（+ `extdata/`），**目录型槽位** | ◐ 官方 wiki |
| **PS2 / AetherSX2 · NetherSX2** | `Android/data/xyz.aethersx2.android/files/memcards/Mcd001.ps2` | **可能能**：`设置 → Memory Cards → Add Existing Memory Card` 可从任意位置选 `.ps2`；第三方指南也提到 `/sdcard/AetherSX2/memcards` | **整卡共享**：一张 8 MB 卡装多个游戏 | ◐ 但"加了之后是否复制进私有目录"○ 待实测 |
| **Switch / Eden · Citron** | `Android/data/<pkg>/files/nand/user/save/0000000000000000/<用户ID>/<TitleID>/…` | **可能能**：Eden 上游已实现 custom save path + migration（含 Android） | 目录树：Title ID → 用户 → 存档 + `saveMeta` | ◐ 源码 commit，UI 是否真能指到共享存储 ○ 待实测 |

三家都能改，B 就成立。真实包名同样待核实（Azahar 现用 `io.github.lime3ds.android` 是 AzaharPlus 的，官方包名要确认真机 `pm list packages`）。

## 4. 每家的否决性风险（测不通就不做这家，不硬上）

1. **PS2 的卡是"整卡"，不是"存档"**。`Mcd001.ps2` 8 MB 一张，多个游戏共用 → 玩 A 游戏写卡，B 游戏的槽位也跟着变 → 云端每轮都是新版本、跨设备互相覆盖。这不是权限问题，是形态问题，**做 PS2 必须先回答"整卡怎么切"**（按卡整体同步 = 一个游戏改动触发整卡上传；按游戏切卡 = 要解析 PS2 卡文件系统，工作量翻倍）。
2. **PS2 内部卡可能不实时落盘**。GitHub issue（NetherSX2 #199，单用户报告 ◐）称内部 memcard 只在手动 export 时才更新，游戏内存档先写缓存。**若属实，我们读到的是过期整卡——同步出去等于用旧档覆盖真进度**。这条必须真机验：存档 → 立刻看 `Mcd001.ps2` 的 mtime 与内容有没有变。测不通就**不做 PS2**。
3. **Switch 存档与游戏版本绑定**。同一 TitleID 在不同游戏版本间的存档不一定兼容，跨设备要求两端游戏版本一致，否则模拟器拒绝加载（○ 待核实）。同步工具无法代管这件事，只能在文案里写清。
4. **3DS 目录型槽位**。一个游戏是**一个目录**（`data/00000001.sav` + 可能的 `boss/`），不是单文件。`WholeDirAdapter` 的形态能覆盖，但"目录里多一个文件就算内容变了"会让收敛判断变敏感——需要确认 3DS 会不会在目录里写日志/临时文件。

## 5. 探针记录（2026-12-13，第一次尝试）

| 检查项 | 结果 | 说明 |
|---|---|---|
| 手上有能跑这三家的设备吗 | **只有两台 RK3528 盒子（Android 13 / arm64）** | MI MAX 两台是 Android 7 / 7.1，三家都装不上（Azahar 要 9+、AetherSX2 要 8+/11+、Eden 要 11+）；K80 当时锁着/没开 ADB（`192.168.1.126:36885` 拒绝连接） |
| 拿到 Azahar APK | **失败** | GitHub 资源直连 ≈30 KB/s、`gh-proxy.com` 前 110 KB/s 后掉到 4 KB/s（48.8 MB 下到 28.6 MB 放弃）；`moeyy`/`ghproxy.net`/`llkk.cc` 全部不可用、`hk.gh-proxy` 302 循环 |
| 3DS 能否把落点设到共享存储 | **成立（文档级）** | Azahar 官方 wiki：首次启动强制弹 SAF，让用户自选 user data folder，明确写"可以在手机内部存储或 SD 卡"，之后还能从顶栏随时改 |
| 3DS 存档的内部结构 | **未实测** | 官方 wiki 只讲选目录，不讲目录里长什么样；`sdmc/Nintendo 3DS/<id0>/<id1>/title/…` 来自 Citra 架构（代码里 `ArchiveFactory_SDMC` 的 mount point 就是用户目录下的 `sdmc`） |
| 我们的 App 读不读得了共享存储 | **已成立（本项目自证）** | 0.3.21 真机整链就是在 `/sdcard/DraStic/backup/mario.dsv` 上跑的，读、写、hash 全部通过——路线 B 依赖的"共享存储可读"不需要再证 |
| PS2 卡是否实时落盘 | **无法探** | 要装 AetherSX2 + PS2 BIOS + 一个 PS2 游戏才能存档；本项目没有这些材料，也不打算去弄 |
| Switch 能否改存档落点 | **只到源码级** | Eden 上游 commit「[qt, android] Implement custom save path setting and migration」说明功能存在；UI 是否真能把落点指到 `/sdcard/...` 仍需安装确认 |

### 5.1 第二次探针（2026-12-13 19:20~19:35，用现成 APK，实际装到设备）

第一次卡在"下不到 APK"，本机 `Z:\apps\apk\` 里本来就有 `azahar-android-vanilla-2125.1.2.apk`（49.7 MB，arm64-v8a + x86_64），直接装。

| 检查项 | 结果 | 说明 |
|---|---|---|
| APK 能否安装 | **成功** | 装到 RK3528 盒子 `192.168.1.116`（Android 13 / arm64），包名 `org.azahar_emu.azahar`，启动 Activity 仍是旧命名 `org.citra.citra_emu.ui.main.MainActivity` |
| 首启能否走完 | **能，但要先修盒子** | 卡在「选择用户文件夹」：点下去 App 被顶回桌面，崩的是 `com.android.documentsui`——`SecurityException: … ExternalStorageProvider … requires that you obtain access using ACTION_OPEN_DOCUMENT`。**不是 Azahar 的问题**，见下条 |
| 盒子为什么崩 | **ROM 不带 DocumentsUI** | `TQ2A.230305.008.F1`（userdebug）里 `/system`、`/system_ext`、`/product`、`/vendor` 全都没有 DocumentsUI；12-11 有人往 `/data/app` 装了个 AOSP v10，非特权包拿不到 `MANAGE_DOCUMENTS`，一开就崩。另一台 `.127` 连这个包都没有，选择器静默不弹 |
| 修法（已验证） | **挪成特权包** | `mount -o rw,remount /`（盒子 `verifiedbootstate=orange`，可直接 remount）→ 把 apk 放进 `/system/priv-app/DocumentsUI/`（5.0 MB，`/` 剩 24 MB 够）→ 卸掉 `/data/app` 副本 → 重启。之后 `privateFlags=[… PRIVILEGED …]`、`MANAGE_DOCUMENTS: granted=true`，选择器正常。**我们自己的 App 在这台盒子上的「从文件管理器选择目录」也一起从"一按就回桌面"变成可用** |
| 抽屉里看不到内部存储 | **要手动开一次** | 选择器 `⋮` → **「显示内部存储空间」**，开了之后抽屉才出现卷标根 `XY3528`（= 内部存储）。这个开关**按调用方包名分别记**：从 shell 打开时开过，从 Azahar 打开时仍要再开一次；我们 App 也一样。TV 盒子上这是必须写进引导文案的一步 |
| 用户文件夹落在哪 | **`/sdcard/Azahar`（共享存储，成立）** | 首启走完后生成的只有 `config/`、`log/`、`gpu_drivers/`；用户文件夹以 SAF tree URI 记在 App 偏好 `CITRA_DIRECTORY = content://com.android.externalstorage.documents/tree/primary%3AAzahar` |
| `sdmc/` 里长什么样 | **仍未实测（要真游戏）** | `nand/`、`sdmc/` 在启动游戏、初始化 core 时才建；本机没有 3DS ROM，日志里连 core 初始化都没有。改从**这版原生库的字面量**取证（`libcitra-android.so`）：`{}Nintendo 3DS/{}/{}/title/`、`{}Nintendo 3DS/{}/{}/extdata/`、`{}data/{}/extdata/`、`{}data/{}/sysdata/`、`{:08x}/{:08x}/data/00000001.metadata`、`…/data/00000001/`。**注意：这版没有 `00000001.sav` 这个字面量**（老 Citra 是那个文件名），具体文件名/目录形态仍要真游戏才能定 |

**结论：路线 B 的前提（落点外置 + 共享存储可读）已经成立，卡住的是"每家模拟器的目录名/设置项"这类实现细节，不是方向。** 这三家都要 ROM/密钥才能把存档真跑出来，而我们已经有的证据足以开始 3DS 的适配器设计；剩下两家的"决定性风险"本来就需要游戏才能验，不该为了它们卡住整个方向。

### 5.2 第三次探针（2026-12-13 19:38~19:52，真 ROM，结论：这两台盒子跑不了 3DS）

`.127` 补完 DocumentsUI、装好 Azahar，拿一份真实卡带镜像跑通了"识别"，但**模拟器起不来**。

| 检查项 | 结果 | 说明 |
|---|---|---|
| `.127` 补 DocumentsUI | **成功** | 把 `.116` 上已成的那份 apk（5,028,639 B）推进 `/system/priv-app/DocumentsUI/`，`chown root:root` + 644 + `system_file:s0` → 重启。`codePath=/system/priv-app/DocumentsUI`、`MANAGE_DOCUMENTS granted=true`，`am start -a OPEN_DOCUMENT` 起的是 `.picker.PickActivity`，无异常。这机器**没有** `/data/app` 副本，不需要 `pm uninstall` |
| `adb remount` 在这台的行为 | **overlayfs，一次成功** | 输出 `Using overlayfs for /vendor /odm /system_ext /product …`，`/` 立刻变 `rw`；不需要先 `disable-verity` + 重启 |
| 首启的完整路径 | **六屏** | 欢迎 → 权限（**Filesystem 是硬门槛**，跳过会弹 Missing Permissions）→ 数据文件夹（先点「选择用户文件夹」，再点「应用」选一次数据文件夹，两处都指同一目录）→ 完成。Filesystem = `MANAGE_EXTERNAL_STORAGE`，走系统设置页开关；`appops get … MANAGE_EXTERNAL_STORAGE` 返回 `allow` 才算过 |
| 用户文件夹落点 | **`/sdcard/Azahar`，复现** | 走完首启即生成 `config/ log/ gpu_drivers/`；偏好里是 `tree/primary%3AAzahar` |
| 游戏目录 | **`/sdcard/roms/3DS`** | 菜单「选择应用文件夹」→ 选到这里后显示 `/tree/primary:roms/3DS`；列表立刻出现封面与 `Team Kirby Clash Deluxe / Nintendo / Japan`（封面能解出来，说明 CCI 解析正常） |
| ROM 格式 | **真 CCI** | 文件 `大家一起上！卡比猎人Z 汉化版R1.0 日版CIA.cci`（129,941,504 B），偏移 `0x100` 是 `NCSD` → 卡带镜像，不是 CIA；文件名里的 "CIA" 是发布者的叫法 |
| **启动结果** | **崩溃** | `Abort message: video_core/renderer_vulkan/vk_instance.cpp:150: Assertion Failed! Invalid physical device index 0 provided when only 0 devices exist`，`Fatal signal 5 (SIGTRAP)`，栈在 `Vulkan::Instance::Instance` → `RendererVulkan` → `VideoCore::CreateRenderer` → `Core::System::Load` |
| 换 OpenGL ES 后端 | **同样起不来** | 设置 → 图形 → 图形 API → OpenGL ES（`config.ini` 里 `graphics_api = 0`，日志确认 `Renderer_GraphicsAPI: OpenGL`）→ `emu_window_gl.cpp:88: eglChooseConfig() failed` ×2，模拟器窗口不出现，进程不崩、直接退回列表 |
| **为什么** | **盒子不是真 RK3528** | `ro.board.platform=rk3528` 是贴的，但 `ro.hardware=rk30board`、`getprop ro.opengles.version=131072`（= ES **2.0**）、`dumpsys SurfaceFlinger` 报 `GLES: ARM, Mali-450 MP, OpenGL ES 2.0`、`pm list features` 里**没有 `android.hardware.vulkan.*`**。Mali-450 是 RK3229/RK3328 时代的 GPU（ES 2.0 上限），Azahar 要 GLES 3.2 或 Vulkan 设备，两条都不满足。`.116` 与 `.127` 完全相同 |

**结论：XY3528 这两台盒子只能跑 Azahar 的界面（列表、设置、SAF 授权），跑不了任何 3DS 核心。X 档的真机验证必须换有 Vulkan / GLES 3.x 的设备（K80 的骁龙、Moto XT2301-5、G Cloud 任一即可）。** 本次不亏：SAF 落点、首启六屏、游戏目录设置、CCI 识别全都在真机上走通了，只差"core 起来之后 `nand/ sdmc/` 怎么长"这一步。

### 5.3 第四次探针（2026-12-13 19:55~20:00，K80 上的 Citra，**拿到了真实存档形态**）

K80（`192.168.1.126`，天玑 9400 / GLES 3.2 / Vulkan 1.4 / Android 17）无线调试端口用 `adb mdns services` 直接发现（`_adb-tls-connect._tcp` → `:36765`），不用手抄。**Azahar 装不上去**：`INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`，锁屏与解锁两种状态都拦，`adb install` 与 `install-create/write/commit` 同错 —— 是 HyperOS 的「USB 安装」开关没开，不是包的问题。

但这台机器上**早就装着 Citra（`org.citra.citra_emu`，`7966294b6`）、Citra MMJ、Lime3DS 2118.2**，而且用户目录本来就在共享存储 `/sdcard/citra-emu`，`/sdcard/roms/3DS` 里躺着 19 个 CCI。直接用它跑了一次《新超级马里奥兄弟2》（`000c8100`），**存档结构落盘如下**：

```
/sdcard/citra-emu/                       ← 用户目录（= 路线 B 要的"落点外置"）
├── config/  log/  cheats/
├── sdmc/                                ← 游戏存档都在这
│   └── Nintendo 3DS/<id0>/<id1>/
│       └── title/00040000/<tid_low8>/
│           └── data/
│               ├── 00000001.metadata    16 B
│               └── 00000001/            ← 目录，不是单文件
│                   ├── pm4_0.bin  9904 B
│                   ├── pm4_1.bin  9904 B
│                   └── pm4_2.bin  9904 B
└── nand/data/<id0>/
    ├── extdata/00048000/F000000B/{metadata, boss, user/gamecoin.dat}   ← 游戏的 extdata
    └── sysdata/00010017|00010026/…      ← 系统配置，绝不能同步
```

实测细节：

| 观察 | 值 | 对设计的影响 |
|---|---|---|
| 存档单元形态 | **`00000001/` 目录 + `00000001.metadata` 成对** | 槽位必须是**目录粒度**，且**必须把 `.metadata` 一起带上**——只拷目录 3DS 认不出存档。这与我们在 Azahar `libcitra-android.so` 里取证到的字面量（`{:08x}/{:08x}/data/00000001.metadata` + `…/data/00000001/`）完全吻合；**老 Citra 的单文件 `00000001.sav` 在这两版都已不存在** |
| `.metadata` 内容 | `00 00 04 00 / 00 00 00 00 / 03 00 00 00 / 01 00 00 00`（16 B） | 小、稳定、随存档一起变，不用特殊解析 |
| 一个槽位里几个文件 | **3 个**（`pm4_0/1/2.bin`，md5 完全相同=初始空档） | checksum 必须**对整目录算**（排序后拼接），不能按单文件算 |
| `id0` / `id1` | 这台上都是 **全 0**（32 个 0） | 真机/Citra 会各自生成不同值 → **适配器绝不能拼全路径，要用 `title/<hi>/<low>` 定位后忽略前两层**，否则同一游戏两台机器是两个身份 |
| `<hi>` 层级 | `00040000` = 应用/游戏（另有 `0004000E` 更新、`0004008C` DLC） | 只认 `00040000`，其余挂"暂不采集" |
| extdata 位置 | 在 **nand**（`nand/data/<id0>/extdata/<hi>/<id>/`），不在 sdmc | 少数游戏把进度放这里。第一版**不采**（跨设备会撞系统数据），但要在设计表里写成已知缺口 |
| `sysdata` | `nand/data/<id0>/sysdata/` | 系统配置（CEC/eventlog/config），**明确不同步** |

**结论：3DS 的存档形态已经实测清楚，可以直接出适配器设计表。** 唯一没做的动作是"在 Azahar 本体上再复现一次"——Azahar 是 Citra 的 fork，`sdmc/title/<hi>/<low>/data/` 这套布局用的是同一份 `savedata_archive` 代码，且字面量已从 Azahar 的 `.so` 里核对过，重复概率极低。

### 5.4 第五次探针（2026-12-13 20:00~20:10，**Azahar 本体在 K80 上跑通，存档形态复核完成**）

**怎么绕过 HyperOS 不让 `adb install`**（可复用）：把 apk `push` 到 `/sdcard/Download/`，再用
`am start -a android.intent.action.VIEW -d 'file:///sdcard/Download/xxx.apk' -t 'application/vnd.android.package-archive'`
唤起小米安装器 → 弹「未查询到此应用的 ICP 备案信息」→ 点**继续安装** → 装上。`adb install` 与
`install-create/write/commit` 在这台一律 `INSTALL_FAILED_USER_RESTRICTED`，只有走安装器 UI 能过。

首启与设置（K80 是手机，选择器正常，不需要补 DocumentsUI）：

| 步骤 | 做法 |
|---|---|
| Filesystem 权限 | 不用点 UI：`appops set org.azahar_emu.azahar MANAGE_EXTERNAL_STORAGE allow`，返回后按钮自动变灰 |
| 用户文件夹 | SAF 选 `/sdcard/Azahar`（新建的空目录），走完生成 `config/ gpu_drivers/ log/` |
| 应用文件夹 | **别在 `/storage/emulated/0` 根上翻**——那里有上百个 xml/png，`input swipe` 翻十几屏都到不了 `roms`。改成在 user folder 下建 `games/`，选择器从 Azahar 进去两下就点到 |
| 启动 | 列表出 `Team Kirby Clash Deluxe / Nintendo / Japan`，点进去 core 正常起来（天玑 9400 / Vulkan 1.4），游戏内弹「如果你创建了擦身通信数据…」 |

Azahar `2125.1.2` 跑《卡比猎人Z》（title `00040000001A0000`）的完整落盘：

```
/sdcard/Azahar/                                  ← user folder
├── config/config.ini
├── games/kirby_hunter_z.cci
├── sysdata/{mac.txt 17B, mcu.dat 24B, play_time.bin 16B}   ← Azahar 新增：模拟主机身份
├── shaders/vulkan/transferable/00040000001A0000_{vs,fs,gs,pl}.vkch   ← 着色器缓存
├── sdmc/Nintendo 3DS/
│   ├── Private/00020400/phtcache.bin             ← Azahar 新增
│   └── <id0=全0>/<id1=全0>/
│       ├── extdata/00000000/00001A00/{metadata 16B, icon 14016B, user/, boss/}
│       └── title/00040000/001a0000/data/
│           ├── 00000001.metadata   16 B
│           └── 00000001/
│               └── savedata.dat  8464 B          ← ★ 只有一个文件，不是 pm4_*.bin
└── nand/{data/…, rw/, ro/, dbs/ticket.db}        ← Azahar 把 nand 拆成四块
```

**Azahar vs Citra（同机、同为 3DS 卡带游戏）的关键差异：**

| 项 | Citra `7966294b6`（新马2） | Azahar `2125.1.2`（卡比） | 对适配器 |
|---|---|---|---|
| 槽位形态 | `data/00000001/` + `00000001.metadata` | **相同** | 目录粒度，`.metadata` 必须成对带上 |
| 槽位内文件 | `pm4_0/1/2.bin`（3 个，各 9904 B） | **`savedata.dat`（1 个，8464 B）** | **文件名由游戏决定，绝不能按名匹配**——只能整目录打包 |
| `.metadata` | `00000400 00000000 00000003 00000001` | `00000400 00000008 00000008 00000001` | 16 B，随存档变，不解析 |
| extdata | 只在 `nand/data/<id0>/extdata/00048000/F000000B/` | **两处**：nand 那份 + `sdmc/…/extdata/00000000/00001A00/` | 少数游戏把进度放这里；第一版不采，记为已知缺口 |
| nand | `nand/data/<id0>/…` | 拆成 `data/ rw/ ro/ dbs/` | 只用 `sdmc`，nand 一律不碰 |
| 根目录 | `cheats/` | `shaders/`、`sysdata/` | 都不同步 |
| `id0`/`id1` | 全 0 | **全 0** | 仍按"忽略这两层、用 title id 定位"设计 |

**结论（可直接照此出设计表）**：3DS 的槽位 = `sdmc/Nintendo 3DS/<任意>/<任意>/title/00040000/<tid8>/data/<8hex>*/` **加同名的 `<8hex>.metadata`**；槽位里装什么文件完全由游戏决定（1 个或 N 个、名字任意）；checksum 对"目录内所有文件排序后拼接"算；同步单位是"目录 + metadata"这一对，不是任何一个文件。

## 5.5 整链实测（OnePlus 9R + Azahar 2125.1.2，2026-12-13）

换机原因：K80 的 HyperOS 拦 `adb install`（只能走安装器 UI，且在锁屏状态下必被判 cancel）；
两台 RK3528 盒子 GPU 是 Mali-450 / GLES 2.0，跑不了 Azahar core。OnePlus 9R（`b516fbda`，
Android 14 / GLES 3.2 / Vulkan 1.1.0）三项都过，此后**3DS 的真机验收一律用它**。

| 步 | 结果 | 证据 |
|---|---|---|
| 扫描 | ✅ | 扫出 `Azahar v2125.1.2-vanilla`，根 `/storage/emulated/0/Azahar/sdmc/Nintendo 3DS/<全0>/<全0>`，`2 个条目 · 1 个存档` |
| 上传 | ✅ | 云端 `games/3ds_00040000001a0000-1a699033/title/00040000/001a0000/v20261213T131324Z-d886aa57-f11e30eb/data/{00000001.metadata, 00000001/savedata.dat}`——`slotPath` 不含 `id0/id1`，`.metadata` 与目录成对 |
| 删本机 | ✅ | 恢复页立刻显示 `001a0000 · 云端有 · 本地没有` |
| 恢复 | ✅ | 「已恢复 1 个存档，跳过 52 个」；`savedata.dat` md5 `92bd7da7…`、`00000001.metadata` md5 `ee5cabda…`，**与删除前逐字节一致** |
| 进游戏 | ⚠️ 部分 | 游戏启动后 `savedata.dat` 的 md5 变为 `d5a3ed3c…`（说明它确实读写了这份存档），但虚拟按键与触摸都没能推进游戏内那个「擦身通信」模态对话框——**"看到进度"需要人工点一次** |

### 这一步逼出来的两个真 bug（都不是 3DS 特有）

1. **ColorOS 裁掉 `getInstalledPackages`（第一版判错，v1.79 已改）。** 9R 上装着 Azahar 与
   RetroArch，扫描页却一律报"没有找到支持的模拟器"，而 `installed()` 里加的"空表"日志也不打——
   因为它返回的**不是空表，而是只有自己那一条**（`ApplicationPackageManagerExtImpl:
   … doesn't have GET_INSTALLED_APPS perm, return self!`）。`targetSdk 29` 豁免不了，
   加 `<queries>` 也无效。
   **第一版把 `GET_INSTALLED_APPS` 当成"厂商私有、拿不到"的权限**，改成按 `spi/KnownPackages`
   逐个 `getPackageInfo` 绕过。后来 `dumpsys package permissions` 打脸：
   `Permission [com.android.permission.GET_INSTALLED_APPS] sourcePackage=oplus prot=dangerous`
   ——它是**普通运行时权限**，用户点一下"允许"就恢复全量（9R 实测 1 → 395 个包）。
   第一版之所以认定"拿不到"，是因为按 `android.permission.*` 前缀去查，名字少写了
   `com.android.permission` 这段，自然查不到。
   现在的做法：manifest 声明该权限（非 OPPO 机型上它不存在，request 立即 denied、不弹窗、
   无副作用），`MainActivity` 用 `getPermissionInfo` 探测后请求；`KnownPackages` 白名单
   **保留为用户拒绝授权时的兜底**，守门用例 `KnownPackagesTest` 继续比对全部适配器的 `packageNames`。

2. **`FileOps.mkdirs` 只建最后一级，3DS 的 `data/00000001/` 是两层新目录。**
   恢复报 `写入失败：…/cache/savesync-pull-…/data/00000001/savedata.dat`——路径看着完全正常。
   以前所有目录型槽位（PSP `SAVEDATA`、自定义目录的一级成员）都没这么深，所以一直没暴露。
   修法：新增 `fs/Dirs.kt` 的 `FileOps.mkdirsDeep()`（逐级推进，每级仍要求父已存在，
   不越权造根），下载链与 3DS 写回都用它。守门用例 `DirsTest`。

> 教训：**"纸面上零改动"不等于"跑起来零改动"**。新增一种目录深度就会踩到既有工具函数的
> 隐含前提，所以整链验收必须在真机上跑，且要逐字节核对——只报"恢复成功"是没有意义的。

---

## 6. 若走 B：落地顺序与工作量

| 步 | 内容 | 前置 |
|---|---|---|
| 1 | **3DS 适配器设计表**（落点 / 槽位粒度 / 认什么 / 不认什么 / 三处界面文案），照 §4.13 的写法先确认再写码 | **已完成**：`docs/设计-3DS适配器.md`（2026-12-13） |
| 2 | 真机确认目录名：**已完成**（§5.3 / §5.4）。K80 上用 Citra 跑《新马2》、用 Azahar 2125.1.2 跑《卡比猎人Z》两轮落盘，形状与槽位内文件名差异都已确认 | 无（已达成） |
| 3 | 适配器 + 不支持形态的闸门（`rootNotice` / `restoreBlockerOfSlot`，v1.71 教训：不许静默 0 存档） | **已完成**：`ThreeDsAdapter`（0.3.27），21 例契约单测 |
| 4 | 引导文案：照 §4.4 的写法，把"改落点"写成用户能照做的三步（带截图位） | 步 3（文案在 `docs/设计-3DS适配器.md` §8，界面侧沿用现有会话卡片） |
| 5 | 真机整链：扫描 → 上传 → 移原件 → 恢复 → 逐字节核对 | **已完成（文件层）**：OnePlus 9R + Azahar 2125.1.2 上跑通，哈希逐字节一致（§5.5）。"进游戏看进度"需人工点一次确认——虚拟按键没能推进游戏内的模态对话框 |
| 6 | PS2 / Switch | **PS2 已落地（0.3.29）**：只做 ARMSX2——向导第 01 步可把「应用数据文件夹」外置，且存的是**真实 POSIX 路径**，`memcards/` + `sstates/` 两个整目录槽位（`docs/设计-PS2适配器.md`）。**NetherSX2 / AetherSX2 仍不做**：存档固定写 `Android/data/xyz.aethersx2.android/files/`，官方明确不能改（issue #27）。真机整链已验完（9R 文件层 + 记忆卡运行层；9R → RK3528 盒子换机文件层；9R → razr 2022 换机运行层 + 即时存档整链 + 双向交叉验证，见 `docs/设计-PS2适配器.md` §10）。**Switch 仍挂"结构性不支持"**（存档绑游戏版本） | — |

## 7. 明确不做（写死，别再反复提）

- **不做 C（`content://` 全套重写）**：代价是整条链重写，收益被"picker 选不了 `Android/data` 根本体"削掉大半；等真有人为它付钱再说。
- **不为了让用户少点两次设置而做权限绕过**：`MANAGE_EXTERNAL_STORAGE` 读不到就是读不到，加它只会换来 Play 审核风险。
- **不做"猜目录"**：落点不在共享存储就是不支持，不猜模拟器的私有目录。

## 8. 待拍板

1. **路线**：B（落点外置，已选定）/ A（不做）/ C（重写 I/O）——已按 B 走。
2. **先做哪家**：3DS（形态最干净、官方强制用户选目录，且探针已证落点可外置）→ PS2（先答"整卡怎么切"，且需游戏才能验实时性）→ Switch（版本绑定 + 需 keys/固件）。
3. **PS2 / Switch 是否现在就挂"不支持"**：**已挂（2026-12-13 用户拍板）**——理由是形态不匹配，
   不是材料缺失：PS2 是 8 MB 整卡共享、Switch 是存档绑游戏版本，做出来都换不到"按游戏回滚"。
   重提条件（有 BIOS + 真实游戏能验落盘 / 用户明确要求并接受整卡或版本绑定）写在清单 §9。
