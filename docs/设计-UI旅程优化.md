# UI 旅程优化（0.3.32）状态表

> 状态：**已确认并实现（0.3.32 / vc35，2026-12-15）**——真机验收截图 `docs/screenshots/M53-*.png`，单测 788 例全绿
> 口径：用户拍板「①②③ 先按保守口径定，出状态表再动代码」。
> 保守 = 不动已跑通的数据语义（扫描默认勾选、首次相遇状态机），只补「看得见、收得回、说得对」；
> 恢复页把“替用户预勾”收回成显式的一键动作。
> 随包带上第一轮低风险项：主页「未确认」拆两态 + 过期文案。
> 不改架构版本（仍 v1.81）；目标发版 0.3.32 / vc35。

## 0. 决定摘要

| # | 问题 | 拍板（保守口径） | 不改的 |
|---|---|---|---|
| ① | 扫描页默认勾选是否改成“只勾有存档的” | **不改默认勾选**（每组一条代表，沿用 `defaultSelection` / `pickRepresentative`）；补底部汇总行点名“将启用谁”，加页级「全不选 / 全选可用」 | 换机时“扫描→确认→目录已绑好→恢复页可写”的链路不变 |
| ② | 恢复页默认勾选 | **默认一项都不预勾**；`本机没有的 S 个` 改成显式按钮「全选本机没有的（S）」；组头「全选/全不选」对 ≥1 个可选项的组都显示；恢复/删除后刷新不再自动预勾 | 逐条可勾判据、异平台不默认的判据（原 `defaultSelectable`）原样保留，只是从“默认勾”改成“一键全选的范围” |
| ③ | 首次相遇是否按模拟器分别选 | **不拆状态机**，仍是全局二选一、不可关闭；只改列表：按模拟器分组、列全、可滚动 | 三个判据、幂等性、按钮位置与文案主体、busy 进度框 |
| 附 | 主页新确认根显示「未确认」且行内同步禁用 | 拆成 `BROKEN`（打不开）/ `NOT_SYNCED`（未同步），未同步放行行内同步 | 其余状态优先级不变 |
| 附 | 两处过期文案 + 路径后缀粘连 | 改文案，见 §5 | — |

**本轮不做**（列出来防止顺手扩大）：恢复页按组折叠、扫描页 0 根卡片折叠、首次相遇按组分别选、主页横幅压缩、恢复页底部长错误折叠。

---

## 1. 扫描页（①）

### 1.1 不变的部分

- `ScanController.defaultSelection(report)`：按 `(模拟器, rootKey)` 分组，每组 `pickRepresentative` 一条（有存档优先 → 已启用 → 第一条）。
- `start()` 扫完即默认勾选；单模拟器单可信路径仍自动确认并提示「已自动确认 1 个目录…」。
- 每张模拟器卡片右上角「全选/全不选」（`usableRoots.size > 1` 时）保持。

### 1.2 新增：底部汇总行 + 页级切换

底部栏结构（自上而下）：现有 `message` → **汇总行**（`Text(weight 1f, maxLines = 2, ellipsis)` + `TextButton` 页级切换）→ 现有 `[重新扫描] … [确认 N 个目录]`。

| # | 处境 | 判定 | 汇总行文案 | 页级按钮 | `[确认]` | `[重新扫描]` |
|---|---|---|---|---|---|---|
| S1 | 扫描中 | `loading` | （不显示） | （不显示） | 禁用「确认 0 个目录」 | 禁用 |
| S2 | 扫描失败 | `error != null` | （不显示） | （不显示） | 禁用「确认 0 个目录」 | 可用 |
| S3 | 只为「手动指定」进来，还没扫 | `!scanned && !loading` | （不显示） | （不显示） | 禁用「确认 0 个目录」 | 可用 |
| S4 | 扫过但没有可用根 | `scanned && selectableCount == 0` | 「没有可用的存档目录」 | （不显示） | 禁用「确认 0 个目录」 | 可用 |
| S5 | 有可选项，一个没勾 | `selectableCount > 0 && selectedCount == 0` | 「未选任何目录」 | 「全选可用（G 个）」可用 | 禁用「确认 0 个目录」 | 可用 |
| S6 | 勾了部分 | `0 < selectedCount < 每组代表数 G` | 汇总规则见下 | 「全不选」可用 | 可用「确认 N 个目录」 | 可用 |
| S7 | 全勾 | `selectedCount == G` | 汇总规则见下 | 「全不选」可用 | 可用「确认 N 个目录」 | 可用 |
| S8 | 保存中 | `saving` | 冻结显示 | 禁用 | 禁用「保存中…」 | 禁用 |

- `N = selectedCount`（选中的目录数）；`G = defaultSelection(report).size`（每组代表的数量，也等于「全选可用」点完后的 N）。
- 「全不选」→ `selected = emptySet()`。
- 「全选可用（G 个）」→ `selected = defaultSelection(report)`（不是字面上所有根：同组仍只留一条代表，与默认一致）。
- `message` 非空时（自动确认提示 / 保存结果）照旧显示，不加位置变化。

**汇总行规则（S6 / S7）**：按已选目录所属模拟器聚合，按模拟器显示名排序，`、` 连接；整体 `maxLines = 2`、超出省略：

| 该模拟器已选 | 片段文案 |
|---|---|
| 1 个目录，S 个存档（S>0） | `Vita3K（1 个存档）` |
| 1 个目录，0 个存档 | `PPSSPP（暂无存档）` |
| C 个目录（C≥2），S 个存档（S>0） | `RetroArch（2 个目录 · 3 个存档）` |
| C 个目录（C≥2），0 个存档 | `RetroArch（2 个目录 · 暂无存档）` |

整行前缀：`将启用 N 个目录：`，例：

- `将启用 2 个目录：Vita3K（1 个存档）、PPSSPP（暂无存档）`
- `将启用 5 个目录：RetroArch（2 个目录 · 3 个存档）、Vita3K（1 个存档）、PS2（2 个存档）`

（“暂无存档”照样算启用：它是以后恢复的落点，所以不劝退，只让它可见。）

### 1.3 控制器新增（commonMain，可单测）

- `ScanController.clearSelection()`：`selected = emptySet()`，清 `message`。
- `ScanController.selectAllRepresentatives()`：`selected = defaultSelection(report)`，清 `message`。
- 汇总行由 `ScanUiState` 暴露派生数据（`selectedSummary` 或 `enabledGroups`），UI 不自己拼业务口径。

---

## 2. 恢复页（②）

### 2.1 默认口径（核心改动）

| 项 | 现在 | 改为 |
|---|---|---|
| `PullPlan.defaultSelection` | `items.filter { defaultSelectable }.mapNotNull { defaultVersionKey }` | **`emptySet()`**（进页一项都不预勾） |
| 原「本机没有且同平台」的集合 | 用作默认勾选 | 改名 `PullPlan.suggestedSelection`（同一判据、不动语义），只给「全选本机没有的（S）」用 |
| `RestoreController.start()` | `selected = plan.defaultSelection` | `selected = emptySet()`（等价于新 `defaultSelection`） |
| 恢复完成刷新 | `selected = fresh.defaultSelection`（把剩下的又勾回去） | `selected = emptySet()` |
| 删除版本成功刷新 | 调 `start()` 重置 | 同 `start()`：清空 |

`PullItem.defaultSelectable` 判据**原样保留**（可勾 + 本地 MISSING + 平台同构/未知），它现在只决定“算不算「本机没有的」”。`selectable`、`defaultVersionKey` 不变。

### 2.2 页面级状态表（底部栏）

底部栏结构（自上而下）：现有 `message` → **页级状态行**（`Text(weight 1f)` + `TextButton`）→ 现有 `[重新扫描/再看一次] … [主按钮]`。
页级状态行仅在 `plan != null && !loading && error == null && !finished` 时显示。

| # | 处境 | 判定 | 状态行文案 | 页级按钮 | 主按钮 |
|---|---|---|---|---|---|
| R1 | 读取中 | `loading` | （不显示） | （不显示） | 禁用「恢复 0 个存档」 |
| R2 | 失败/被拦 | `error != null` | （不显示） | （不显示） | 禁用「恢复 0 个存档」 |
| R3 | 云端没有条目 | `plan == null` 或刷新中 | （不显示） | （不显示） | 禁用「恢复 0 个存档」 |
| R4 | 有列表，一项没勾，也没有可一键选的 | `selectedCount == 0 && suggestedCount == 0` | 「未选任何存档」 | （不显示） | 禁用「恢复 0 个存档」 |
| R5 | 有列表，一项没勾，本机没有的 S 个 | `selectedCount == 0 && suggestedCount > 0` | 「未选任何存档 · 本机没有的 S 个」 | 「全选本机没有的（S）」可用 | 禁用「恢复 0 个存档」 |
| R6 | 勾了任意一项（全部/部分/含异平台/含已一致挑版本） | `selectedCount > 0` | 「已选 N 个」 | 「全不选」可用 | 可用「恢复 N 个存档」 |
| R7 | 恢复中 | `pulling` | 「已选 N 个」 | 禁用 | 禁用「恢复中…」 |
| R8 | 本轮已结束 | `finished` | （不显示） | （不显示） | 「完成」（现有，另有「再看一次」） |
| R9 | 删除版本进行中 | `deletingKey != null` | 同 R6 | 「全不选」可用（现有不加锁） | 禁用（现有 `canRestore`） |

- `N = selected.size`；`S = plan.suggestedSelection.size`（= items 中 `defaultSelectable` 的条数，一条一版）。
- 「全选本机没有的（S）」→ `selected = plan.suggestedSelection`。
- 「全不选」→ `selected = emptySet()`。
- 现有 `message`（「云端有存档，但没有一个能落到本机（先扫描确认目录）」「请至少勾选一个存档」等）照旧显示。

### 2.3 条目级状态表（默认与可勾）

| 条目处境 | 进页默认 | 勾选框可点 | 状态文案（`RestoreController.statusText`） |
|---|---|---|---|
| `problem != null`（无绑定/只读/缺配套/路径不安全） | 未勾 | 否 | 红字原因（不变） |
| `local == MISSING`、同平台/未打标/本机平台未知（即 `defaultSelectable`） | **未勾** | 是 | 现有（空串 → 显示“本机没有 · 云端…”原样） |
| `local == MISSING`、异平台 | 未勾 | 是（要手动勾） | 现有 |
| `local == SAME`、无并列版本 | 未勾 | 否 | 现有 |
| `local == SAME`、有并列版本（`hasParallelVersions`） | 未勾 | 是，默认展开版本列表 | 现有 |
| `local == DIFFERENT` | 未勾 | 是 | 现有 |
| `local == UNREADABLE` | 未勾 | 由 `selectable` 定（不变） | 现有 |

### 2.4 组头「全选 / 全不选」

| 处境 | 现在 | 改为 |
|---|---|---|
| 组内 `selectable.size > 1` | 显示，全选/全不选 | 不变 |
| 组内 `selectable.size == 1` | **不显示** | **显示**（选中/清除这一条） |
| 组内 `selectable.size == 0` | 不显示 | 不变 |
| 组内可选项全部已选 | 文案「全不选」 | 不变 |
| 其余 | 文案「全选」 | 不变 |

点击行为沿用 `toggleGroup`：全选 = 组内每个可选项的 `defaultVersionKey` 加入；全不选 = 清掉组内所有版本键（含同槽位其它版本）。

### 2.5 恢复 / 再看一次后

| 动作 | 之后的 `selected` | 底部按钮 |
|---|---|---|
| 恢复成功并刷新列表 | 空集（不再按 defaultSelection 回勾） | 「再看一次」+「完成」 |
| 点「再看一次」 | 空集（新 `start()`） | 「恢复 0 个存档」禁用，状态行按 R5/R4 |
| 删除某版成功并刷新 | 空集 | 按 R5/R4 |

---

## 3. 首次相遇弹窗（③）

### 3.1 不变的规矩

全局二选一、不可关闭（`onDismissRequest = {}`）、左「用云端的」右「保留本地两份」、按钮代价文案、判据幂等、busy 进度框。

### 3.2 展示规则

- 标题：`云端已有 N 个存档`（N = items.size）。
- 正文说明两段、按钮代价两段、「选完会立刻同步一次，只影响上面这些槽位。」原样。
- 列表：**按 `emulatorName` 分组**（组间按名字排序；组内沿用 `FirstMeetService` 已排好的顺序：模拟器、槽位），组头 `模拟器名（K 个）`，组内每条 `· ${displayName}`（`displayName` 已有“整个目录”处理；因为组头已写模拟器名，不再重复 `emulatorName ·`）。
- **列全**，删掉 `take(4)` 与「…还有 N 个」；内容区 `verticalScroll`，高度超过约 6 行开始滚动。

| 处境 | 标题 | 列表 | 按钮 | 点外部 / 返回键 |
|---|---|---|---|---|
| `items.isEmpty()` | 不渲染 | — | — | — |
| `1 ≤ N ≤ 4` | 云端已有 N 个存档 | 按模拟器分组全列（不滚动） | 「用云端的」（左）/「保留本地两份」（右） | 无反应 |
| `N ≥ 5` | 同上 | 分组全列，超出可滚动，无「…还有 N 个」 | 同上 | 无反应 |
| `busy` | `FirstMeetWorking` 原样 | 进度圈 + 现有说明 | `confirmButton = {}`（无按钮） | 无反应 |

---

## 4. 主页行状态拆两态（附）

`RowState` 由 `{ SYNCED, PENDING, ERROR, UNKNOWN }` 改为 `{ SYNCED, PENDING, ERROR, NOT_SYNCED, BROKEN }`，判定优先级与原来一致（只拆 `UNKNOWN`）：

| 优先级 | 状态 | 判据 | 点颜色 | 状态文案 | 行内 `[同步]` | 路径后缀（该根） |
|---|---|---|---|---|---|---|
| 1 | `BROKEN` | 没有 `READ_WRITE` 根（原 `noneWritable`） | `error` | **打不开** | 禁用 | ` （打不开）` 红字 |
| 2 | `ERROR` | `lastResult == "FAILED"` | `error` | 出错 | 可用 | — |
| 3 | `PENDING` | `pendingCount > 0` | `tertiary` | 待确认 | 可用 | — |
| 4 | `SYNCED` | `effectiveSuccess != null` | `primary` | 已同步 | 可用 | — |
| 5 | `NOT_SYNCED` | 其余（可写、从没成功同步过） | `outline` | **未同步** | **可用**（`!syncing` 时） | ` （还没同步过）` |

- 行内 `[同步]` 禁用条件由 `syncing || state == UNKNOWN` 改为 `syncing || state == BROKEN`。
- `[修改存档目录]`、`[移除]` 不变；底部 `[同步存档]` 的 `ready` 判据不变（`cloudConfigured && hasWritableRoot`）。
- `needsReconfirm` 与 `BrokenBanner` 不变。
- 路径后缀统一**前加一个空格**（单根与多根两条分支、两种后缀都改）：
  `/storage/emulated/0/ARMSX2 （还没同步过）`、`/storage/emulated/0/… （打不开）`。

---

## 5. 文案改动表（附）

| 位置 | 现在 | 改为 | 理由 |
|---|---|---|---|
| `HomeScreen` 空态清单第 2 步 hint | `自动找出 RetroArch / PPSSPP 及其存档目录，逐个确认` | `自动找出手机上已装的模拟器及其存档目录，逐个确认` | 已八家，别再点名两家 |
| `ScanScreen` 空态（一个模拟器都没扫到） | `装一个 RetroArch 或 PPSSPP 再扫描，或者手动指定存档目录。` | `装一个受支持的模拟器再扫描，或者手动指定存档目录。` | 同上 |
| `HomeScreen` 路径后缀 | `（还没同步过）` / `（打不开）` 紧贴路径 | 前加空格 | 与路径粘连像同一串 |

---

## 6. 影响面（实现时对照）

- 代码：`ui/ScanController.kt`、`ui/ScanScreen.kt`、`ui/RestoreController.kt`、`ui/RestoreScreen.kt`、`sync/CloudPullService.kt`（`PullPlan` 字段）、`ui/HomeData.kt`、`ui/HomeScreen.kt`、`ui/FirstMeetDialog.kt`。
- 文档（实现后随版更新）：`docs/用户旅程与UI设计.md` → v0.54（§2.3/§4.2 行状态、§4.6 扫描页、§4.12 恢复页、§4.14 首次相遇、§6 状态与文案表）；交接、README 对齐 0.3.32 / vc35。
- 单测：现有断言 `defaultSelection` 非空的用例改为断言 `suggestedSelection`；新增扫描汇总/页级切换、恢复页默认空集/一键全选/组头单条/刷新清空、FirstMeet 分组、主页两态拆分的用例（具体条数实现后写进提交说明）。

## 7. 待确认

1. ② 的落地形态：**默认一项不勾 + 「全选本机没有的（S）」**（而不是保留旧默认只加全不选）；换机用户多点一下，但不会替人预勾别的模拟器。
2. 扫描页汇总行 `maxLines = 2` 截断是否接受（长名字/多家时末尾省略）。
3. 组头按钮对 `selectable.size == 1` 的组也显示（建议：是）。
4. 以上打包为一个版本 **0.3.32（vc35）** 发。
