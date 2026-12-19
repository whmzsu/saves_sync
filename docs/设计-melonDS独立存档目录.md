# melonDS 独立存档目录支持（0.3.45）

> 状态：已实现。解决"存档和 ROM 不在一起、且存档目录在可访问的共享存储下"这一种配置。
> 不改云端协议、`gameId`、`versionKey`、槽位路径、合并/删除/恢复主链；UI 版本不变。

## 1. 问题

melonDS 的 `use_rom_dir`（界面上的 "Save next to ROM file"）默认打开，存档写在 ROM 旁边；
关掉后写到 `sram_dir`，可以是用户在 melonDS 里 SAF 选的任意共享存储目录。当前
`MelonDsAdapter` 只认前一种：`.sav`/`.mlN` 必须有**同目录同名 ROM** 才算槽位。于是关掉开关、
把存档目录指到共享存储的用户，存档一个都扫不到。

源码三条落点（2.0.1，`SharedPreferencesSettingsRepository.getSaveFileDirectory`）：
1. 关掉开关 + 设了 `sram_dir` → 用该目录；
2. 否则 ROM 有父目录 → ROM 所在目录；
3. 否则 → `Android/data/me.magnum.melonds/files/saves`（本策略拒绝）。

断点有三：落点读不到（已消除——用户把 `sram_dir` 指到共享存储）、判据不成立（本版解决）、
ROM 旁那份变死档（靠"单一根、显式改绑"解决，见 §3）。

## 2. 为什么不做"前置类型开关"

讨论过让用户先选"配置 1（存档在 ROM 旁）/ 配置 2（独立目录）"再扫描。否决，四条：

1. **第二判据源**：声明类型与目录客观形态会冲突（选了配置 2 却指到有 ROM 的目录），
   冲突时以谁为准无解——正是项目踩过的"主页 2 个、点进去 0 个"。
2. **状态漂移**：用户改了 melonDS 设置，SaveSync 里的类型不会跟着变。
3. **用户答不准**：落点在私有配置里，免 root 读不到，普通用户说不清自己属于哪种——
   这正是要"探测"而非"询问"的原因。
4. **要动数据库**：`RootBinding` 无模式字段，存类型得 `ALTER TABLE` 加列 + 迁移。

改为**按目录客观形态判模式**：有 ROM 走 ROM 旁模式，无 ROM + 用户手选走独立存档模式。
判据源唯一，不持久化任何模式状态。

## 3. 判据（唯一判据源：`scan()` 的 `romStems`）

模式由"扫描到的 ROM 数"决定，两条路径共用同一个 `scan()`：

| 目录形态 | 识别（`identify`） | 恢复闸门（`restoreBlocker`） |
|---|---|---|
| 有同名 ROM + `.sav`/`.mlN` | ROM 旁模式：收同名配对的档（原逻辑不变） | 同名 ROM 在 → 放行 |
| 无任何 ROM，且 `source=USER_SELECTED` | 独立存档模式：收目录下全部 `.sav`/`.mlN` | 目录内无任何 ROM → 放行 |
| 有 ROM 但无同名存档 | 不认（孤儿档/别家档，原逻辑不变） | 拦（原逻辑不变） |

**为什么恢复闸门不用 `source`**：`restoreBlocker(targetPath)` 只有路径（SPI 冻结签名），
拿不到 binding。但判据本身不依赖 source——"目标存档所在目录里有没有任何 ROM"是纯目录
事实：有 ROM 就必须同名，没 ROM 就是独立目录。三分支自然自洽。

**单一根、显式改绑**：`rootKey` 仍是 `nds-roms`。用户在扫描页手选独立存档目录后，
`confirm()` 会把旧 ROM 目录行 `SUPERSEDED`，ROM 旁那份存档自动停止同步。不做双根并存：
那要改注册表/恢复选根/UI 双根语义，还会产生"哪份是活档"的歧义。

**gameId / 槽位路径不变**：独立模式仍用 `melonds:<存档名去扩展名>`、槽位路径仍是文件名。
ROM 旁设备与独立目录设备之间可以互相同步/恢复（同一游戏同一云端键）。

## 4. 探测与文案

- 自动探测（`hintDirs` 的 `probe()`）**只认 ROM 旁模式**（同名 ROM + `.sav`），不把任意
  "只有 .sav"的目录当候选——否则每个下载目录都会被列出来。用户要绑独立存档目录，走
  扫描页"手动指定目录"（选 melonDS 类型）。
- 手选独立目录时，`identify` 在 `RootBinding.note` 之外还要给一句可执行提示。因为
  `note` 会被探针 warning 顶掉（项目踩过的坑），提示走 `caveat` 独立通道：`probe()` 在
  独立模式下把说明写进返回 binding 的 `note`，`ScanService.probe()` 把它转进 `caveat`，
  扫描页照原样渲染，不新增 UI 控件。
- 文案必须诚实：`SaveSync 无法读取 melonDS 的设置，请确认 sram_dir 指向这里、且
  "Save next to ROM file" 已关闭`。不声称能判断模拟器当前在用哪份。
- 恢复闸门在独立模式下放行"目录下无任何 ROM"的目标；this is intentional——若用户把档
  恢复到 ROM 目录但同名 ROM 缺失，仍按原逻辑拦下。

## 5. 判定表（界面文案 × 按钮 × 禁用）

| 场景 | 卡片/探测文案 | 确认使用 | 禁用条件 |
|---|---|---|---|
| 同名 ROM + `.sav`（自动探测命中） | 现有"在 N 个 .sav 旁找到同名 ROM…" | 可点 | 探针写入失败 |
| 手选目录、无 ROM、只有 `.sav`/`.mlN` | "melonDS 独立存档目录（请确认 sram_dir 指向这里…）" | 可点 | 探针写入失败 |
| 手选/自动目录里有 ROM 但无同名档 | "没有找到同名 ROM，可能不是 melonDS 当前在用的那份" | 可点（档数为 0 时无意义） | — |
| `Android/data/…/files/saves` | 路径策略拒绝 | 不显示 | 策略层拒绝 |

## 6. 改动清单

- `MelonDsAdapter.kt`：`identify` 增独立模式分支；`restoreBlocker` 改三分支；`probe`
  在独立模式下写说明（仅手选触发）；白名单 `writeBack` 不动。
- `SyncEngineFactory.kt`：手选类型标签 "melonDS 的 ROM 目录" → "melonDS（ROM 旁 / 独立存档目录）"，
  `pathHint` 增一个独立目录示例。
- 文档：`模拟器支持清单.md` §4.3 / §8.2c 改写边界；本文件；发版说明 v0.3.45。
- 单测：`MelonDsAdapterTest` +独立目录识别/不误认/恢复三分支；`ScanServiceTest` +手选纯存档目录探针。

## 7. 已知边界

- 无法读取 melonDS 的 `sram_dir` 设置：用户必须自己确认存档目录指向正确位置。
- 独立存档目录里混放 ROM 时，退化回 ROM 旁判据（有 ROM 即要求同名），避免把 ROM 旁的
  孤儿档误当独立档。真机确认：用户不会把 ROM 放进 sram_dir。
- 旧版本/其它设备的存档互不覆盖：`gameId` 相同，按云端版本合并逻辑处理，不受模式影响。

## 8. 真机验证记录（2026-12-19，0.3.45，v2.0.1 GH）

合成测试目录 `/storage/emulated/0/MelonDS_Saves`（无 ROM）：`PokemonBlack.sav`（1 MB，
md5 `09600381…`）、`MarioKart.ml0`（89 B，槽位 `MarioKart.ml0`）、`sub/NestedGame.sav`
（512 KB，md5 `9ae01a8c…`）。

- **razr（Android 14 / API 34，`db2fbbc9`）**：手选目录 → 探针「一级 3 个条目，认出 3 个
  存档」→ 主页「2 个游戏存档 · 1 个即时存档」+ 独立模式说明 → 同步上传 3 个（云端
  `games/melonds_*` 含 `.meta/<versionKey>` 表）→ 删本机 3 文件 → 恢复页手动勾 3 项 →
  已恢复 3 个（跳过 101），md5 与原件一致、mtime 为上传前原始时间。
- **一加 9R（Android 11 / API 30，`d44ed111`）**：空目录手选 → 探针「一级 0 个条目，认出
  0 个存档」+「仍然添加」→ 主页「0 个存档 · 暂无存档」→ 从云端恢复勾 `PokemonBlack`、
  `NestedGame` → 已恢复 2 个（跳过 107）；文件 1048576 / 524288 B，md5 一致，mtime 12:05:02
  （非恢复时刻）→ 再同步「本机已是最新」。
- `.ml0` 在 9R 的恢复页被标「不同架构/系统」（来源 API 34 vs 本机 30），不参与「全选本机
  没有的」；按 `Compatibility.kt` 既定语义，异平台档仍可手动勾选（未勾选恢复）。
- **未验**：melonDS 实际加载恢复出的文件（合成数据不是合法存档）；只验证 SaveSync
  扫描/上传/恢复/跨设备一致性和 mtime 还原。

## 9. 0.3.46 应用内文案补全（v1.89）

0.3.45 的界面只写清了独立模式那一半；0.3.46 补齐、判据与行为不变：

- 手动指定/检查目录弹窗：`CustomRootType.explain` 写明两种设置各填哪个目录（开着
  「Save next to ROM file」填 ROM 目录；关掉并设了 `sram_dir` 填那个存档目录；不用先选模式）。
- 检查结果：`RootCandidate.modeNotice`（`probeCustomRoot` 取 `adapter.rootNotice`，
  与确认后主页卡片同一句）写明按哪种模式识别；认 0 个时不再说"选错了模拟器类型"。
- 主页：ROM 旁模式 `rootNotice` 对称返回说明（此前返回 null，手动指定的 ROM 目录无字）；
  空目录也按独立存档目录说明。
- 扫描页空态：`EmulatorAdapter.noRootsHint` 给 melonDS 专属句（目录是用户在 melonDS
  设置里自己选的），不再套用"目录由它自己建出来"。
- 排版验证（Android 14 AVD，1080×2340）：弹窗版内容变长后检查结果最后一行
  「无法确认 melonDS 能否写入…」被 `AlertDialog` 裁掉且不可滚——`ScanScreen.CustomRootDialog`
  的 text 区包 `verticalScroll` 后上滑可见；全屏「修改存档目录」页原本就有滚动，正常。

