# 技术预案：targetSdk 29 锁定与上架 Play 的存储改造（已归档：不上 Play）

> **2026-12-18 用户拍板：不上 Google Play** → 维持路线 A（`targetSdk 29` + `requestLegacyExternalStorage`，只走 GitHub Releases 侧载）。
> 本文件留档备查，P1–P5 **不执行**；不按 Play 要求升 targetSdk、不做 AAB / 隐私政策 / Data safety。
>
> 原始结论摘要：**当前 `targetSdk = 29` 已经无法上架 Google Play**（自 2026-08-31 起新应用与更新都要求 API 36+）。
> 若要上 Play，推荐路线是 **targetSdk 36 + `MANAGE_EXTERNAL_STORAGE`（所有文件访问）
> 保留现有绝对路径 `FileOps`**，而不是重写成 SAF tree I/O。

## 1. 现状盘点（代码事实）

| 项 | 现状 |
|---|---|
| SDK | `compileSdk = 35`、`minSdk = 24`、`targetSdk = 29`（`build.gradle.kts`） |
| 存储权限 | `WRITE_EXTERNAL_STORAGE`（无 `maxSdkVersion`）、`READ_EXTERNAL_STORAGE`（`maxSdkVersion=32`）、`android:requestLegacyExternalStorage="true"`；**未声明** `MANAGE_EXTERNAL_STORAGE` |
| 读写路径 | 全部走绝对路径的 `FileOps`（`AndroidFileOps.kt`，215 行，底层 `java.io.File`）；`commonMain` 里只有 `FileOps.kt` 注释提到 `java.io.File`，引擎/适配器不直接碰文件 API |
| SAF 现状 | 只当**目录选择器**用：`OpenDocumentTree` 拿 tree doc id → `TreeDocumentId` 反解绝对路径 → 仍走 `FileOps`；不持有 URI 授权、不读 `content://` |
| 适配器根 | 8 家全部落到共享存储绝对路径（`/storage/emulated/0/...` 或用户 SAF 选出的外置目录）；3DS / PS2 / Vita3K 靠「落点外置」要求用户把数据目录放共享存储 |
| 包可见性 | `<queries>` 已按 v1.78 补齐（ColorOS 14 上验证过），另有 OPPO 运行时权限 `com.android.permission.GET_INSTALLED_APPS` |
| 后台组件 | 无 Service / 无 WorkManager / 无 AlarmManager（前台 A 路线），不存在前台服务类型、精确闹钟等新限制 |
| 原生库 | 只有 Compose 带的 `libandroidx.graphics.path.so`（4 个 ABI，约 7–11 KB），无自研 NDK |
| 现有使用面 | GitHub Releases 侧载；真机覆盖 Android 10 AVD、Android 14 razr、Android 16 K80、两台 MI MAX、RK3528 裁剪盒子 |

## 2. Google Play 硬要求（2026-12-18 查证）

| 要求 | 内容 | 对我们的影响 |
|---|---|---|
| 目标 API 级别 | 自 2026-08-31 起：新应用/应用更新须以 **Android 16（API 36）** 或更高为目标；现有应用须 API 35+ 才能继续向更高 OS 版本的新用户可见 | `targetSdk 29` 不满足，无法提交任何更新/新应用 |
| 「所有文件访问」权限 | 声明 `MANAGE_EXTERNAL_STORAGE` 须在 Play 管理中心填权限声明表并获批准；仅限与核心功能直接相关且可归入许可用途（官方列举：文件管理器、**备份与还原应用**、杀毒、文档管理、设备间数据迁移等）。未批准/未声明可能被拒或下架 | 我们的核心是"模拟器存档同步/备份恢复"，可争取「备份与还原 / 设备间数据迁移」；但是高风险权限，审核有不确定性 |
| 原生库 16 KB 页对齐 | targetSdk 35+ 的应用自 2025-11 起需支持 16 KB page size | 需检查 `libandroidx.graphics.path.so` 对齐；必要时升 Compose/AGP，或由 Play 预发布报告验证 |
| 提交格式 | 新应用必须用 Android App Bundle（AAB） | 目前只产 APK；需加 bundle 任务与上传密钥（现有 keystore 可作 upload key，走 Play App Signing） |
| 新个人开发者账号 | 需完成封闭测试（通常 12 名测试者连续 14 天）等前置条件 | 上线周期要预留 |

## 3. 为什么 targetSdk 一升，现有读法就崩

- Android 10 及以下：`requestLegacyExternalStorage` 有效，绝对路径可读共享存储。
- targetSdk ≥ 30 时该开关被系统**忽略**；没有 `MANAGE_EXTERNAL_STORAGE` 也没有 SAF 授权时，
  用 `java.io.File` 访问 `/storage/emulated/0/...` 会被 scoped storage 拦下——
  而我们已踩过坑：安卓上无权限常表现为 `list()` 返回空/写入静默失败，正好撞「界面永不说假话」的红线。
- 另外 `MANAGE_EXTERNAL_STORAGE` 也**读不到别的 App 的 `Android/data`**（架构 v1.78 已定论），
  X 档仍必须走「落点外置」，这条不因升级 targetSdk 而改变。

## 4. 可选路线对比

| 路线 | 做法 | 改动量 | 功能影响 | Play 可行性 | 结论 |
|---|---|---|---|---|---|
| **A. 不主动升级**（现状） | 保持 targetSdk 29，只走 GitHub Releases/侧载 | 0 | 无 | 无法上架/更新 | 不上 Play 时的默认选择；建议把"为何停在 29"在文档里写死，避免反复被问 |
| **B. targetSdk 36 + MANAGE_EXTERNAL_STORAGE**（推荐） | 保留绝对路径 `FileOps`；target 30+ 首次/启动引导用户去系统页授予「所有文件访问」；API 24–29 仍走运行时读写权限 | 中：Gradle 升级 + 权限引导 UI/状态 + 行为变更回归 | 对用户多一次授权步骤；标准机型功能不变；**裁剪 ROM 若没有该设置页会无法授权**（RK3528 风险） | 需权限声明表，可能被拒；获批即可正常发 | 上 Play 的首选 |
| **C. targetSdk 36 + 全面 SAF tree I/O** | 每个根走 `ACTION_OPEN_DOCUMENT_TREE` + 持久 URI 授权，`FileOps` 改成 `content://` 实现 | 很大：重写 `FileOps` 语义（rename/mtime/递归/流式/性能）、绑定表改存 URI、各适配器根发现改人工逐根授权 | **自动探测候选目录基本失效**（SAF 给不了绝对路径）；固定路径模拟器也要用户手动选；体验明显退化 | 最符合隐私规范，审核最稳 | 只在 B 的权限声明被拒、又必须上 Play 时考虑 |
| **D. 双 flavor**（B 的保险版） | `legacy` flavor 保持 target 29 给 GitHub/盒子用户；`play` flavor target 36 + MANAGE 上架 | 中偏大：两套构建/签名/测试矩阵，CI 发两套产物 | 两边用户互不影响 | 同 B | 若必须继续支持 RK3528 裁剪盒子再拆；否则先不做 |

## 5. 推荐路线（B）工作拆分

每一步落地前，涉及界面/文案的部分照惯例先出**判据表**再写代码。

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 决策 | 确认是否真的要上 Play、目标用户是否包含 RK3528 裁剪盒子（决定 B 单包还是 D 双 flavor） | 写下决策记录 |
| P1 工具链 | `compileSdk/targetSdk → 36`；升级 AGP（8.6.1 不支持 compileSdk 36）/Gradle/Kotlin/Compose 到兼容组合；确认离线构建缓存、CI 镜像可用；检查 4 个 `.so` 的 16 KB 对齐 | 本机 `python g.py :composeApp:testDebugUnitTest` 与 `assembleRelease` 通过；APK/AAB 检查通过 |
| P2 权限与入口 | manifest 增加 `MANAGE_EXTERNAL_STORAGE`（target 36 构建）；启动/主页检查 `Environment.isExternalStorageManager()`（API 30+）；未授权时的状态页/横幅与按钮（文案、禁用条件、返回后复查）；API 24–29 保持现有运行时权限；权限被中途收回时沿用现有失败态提示 | 新增权限状态单测/界面状态测试；**未授权时界面明说缺权限，绝不显示成"0 个存档"** |
| P3 行为变更 | 逐项过 target 30→36 的 behavior changes：edge-to-edge（Android 15 强制，处理 insets/状态栏）、Android 16 大屏方向/尺寸限制（`screenOrientation=portrait` 不再强制）、预测性返回、`<queries>` 与 OPPO 权限在 target 36 下复验、存储权限模型（`READ_EXTERNAL_STORAGE maxSdkVersion=32` 等） | 每个变更点有对应真机截图或说明"不受影响" |
| P4 设备回归矩阵 | Android 10 AVD（走旧权限模型）、Android 14 razr（MANAGE 授权 + 拒绝两态）、Android 16 K80、ColorOS 9R（包可见性）、RK3528（若在范围）：8 家适配器扫描/同步/恢复冒烟 | 每家至少一台设备整链通过；权限拒绝态文案正确 |
| P5 Play 上架准备 | AAB 构建与签名（Play App Signing，现有 keystore 作 upload key）、隐私政策页、Data safety（不收集数据，WebDAV 口令本地加密存储）、MANAGE 权限声明表（核心功能：模拟器存档备份与恢复/换机迁移；说明为何 SAF 不可行：需跨 8 家模拟器的固定/共享目录自动发现与双向同步）、内容分级、封闭测试 | 通过审核并成功发布首个 Play 版本 |

## 6. 风险与对策

- **权限声明被拒**：准备申诉材料（说明 SAF 无法自动发现模拟器固定目录、会破坏已有用户的扫描/恢复体验）；若仍被拒，再评估 C 或只保留侧载渠道。
- **裁剪 ROM 无「所有文件访问」设置页**：双 flavor（D）保留 legacy 渠道；文档明确 Play 版只支持标准 ROM。
- **一次大改导致回归**：targetSdk 升级与权限流程单独发版，不和功能改动混在一起；先出判据表、每阶段独立 commit/版本，可回滚。
- **16 KB 页对齐 / 依赖升级**：升级后若 Compose 版本变动，先跑 808 例单测与 release 包体积/启动验收，再真机冒烟。

## 7. 决策记录

- **2026-12-18：不上 Google Play（用户拍板）**。维持路线 A：`targetSdk 29` + 绝对路径 `FileOps`，GitHub Releases 侧载。
  P1–P5 不启动；第 2 条（是否接受「所有文件访问」引导 / RK3528 裁剪盒子 / 单包还是双 flavor）随之不再需要回答。
  日后真要上架再回来按 P1→P5 评估（P2 权限引导界面仍须先出判据表）。
