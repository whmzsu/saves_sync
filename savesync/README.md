# SaveSync · 安卓模拟器存档同步

把安卓模拟器（PPSSPP / RetroArch / DraStic / melonDS / Azahar（3DS）/ ARMSX2（PS2）/ DuckStation（PS1）/ Vita3K（PS Vita））的存档通过 WebDAV 同步到你自己的云盘，支持换机恢复。

当前状态：**架构 v1.86 / UI v0.54 / App 0.3.40（versionCode 43）/ 单测 832 例全绿**。
整链已在真机验过（Redmi K80 至尊版 + RK3528 盒子），文件层与恢复链路可用；少量进度级往返见文末"已知边界"。
**接手请先读 [`../docs/交接-项目现状.md`](../docs/交接-项目现状.md)**（能力边界、代码地图、硬约束、已知坑、下一步），
它是唯一的权威现状描述——本 README 只做入口。

> 交接注意：签名 keystore 与口令**在仓库之外**（`%USERPROFILE%\.savesync\`），丢了就无法再发布覆盖升级包。
> 移交方式见 [`../docs/交接-凭证清单.md`](../docs/交接-凭证清单.md)。

## 工程结构

```
composeApp/
  src/commonMain/kotlin/dev/savesync/mobile/
    domain/     领域模型（不 import android.*）
    sync/       同步引擎：协调器 / 五步探针 / 三向合并 / 远端对账 / 换机下拉 / 目录健康
    emulator/   适配器：PpssppAdapter / RetroArchAdapter / DrasticAdapter / MelonDsAdapter / ThreeDsAdapter / Ps2Adapter / DuckStationAdapter / Vita3KAdapter / WholeDirAdapter
    net/        WebDAV：协议 / 预检 / 服务端预设 / manifest
    fs/         FileOps 与 PathPolicy（引擎的文件抽象）
    spi/        冻结扩展点：EmulatorAdapter / StorageBackend / PlatformRuntime
                + RemoteEnumerator / PackageInventory（旁路端口，非冻结 SPI）
    ui/         每页一个 Controller（StateFlow）+ Screen；纯计算单独成文件便于测
    App.kt      Compose 入口与页面路由
  src/commonMain/sqldelight/dev/savesync/mobile/db/
    SyncState.sq  RootBinding.sq  AppSetting.sq  EmulatorCustom.sq
    SaveVersion.sq  LocalSnapshot.sq  GameName.sq
  src/androidMain/  MainActivity（唯一装配平台实现的地方）、Keystore、SQLDelight 存储
    assets/         离线游戏名库 game-names.tsv（0.3.38 起标准 Android assets，生成脚本 savesync/tools/build_name_db.py）
  src/commonTest/   808 例：合并契约 / 探针 / WebDAV / 触发 / 适配器 / 扫描 / 健康 / 排期 / 恢复闸门 / UI 控制器 / 游戏显示名与名称库缓存
```

## 构建 / 测试

```bash
cd savesync
python g.py :composeApp:assembleDebug      # 产物 composeApp/build/outputs/apk/debug/
python g.py :composeApp:testDebugUnitTest
python g.py :composeApp:assembleRelease    # 签名包，需 local.properties 配好 keystore（或 SAVESYNC_* 环境变量）
```

GitHub 上 push `master` 触发 `ci.yml`（单测 + debug/release 编译门禁，不读密钥）；发版推 `v*` tag 走
`release.yml`（environment `release` 审批 + Secrets 注入 → 单测 + 签包 → 指纹/版本门禁 → GitHub Release）。
发版步骤与密钥规则见 `../docs/发布与签名.md` §7。

用 `g.py` 而不是 `./gradlew`：中文路径下 JDK 20 的 test worker 会把 classpath 解错
（`ClassNotFoundException`，类实际已编译）。`g.py` 已自适应——纯 ASCII 路径直接调 `gradlew`，
非 ASCII 才 `subst` 到临时盘符（可用 `SAVESYNC_DRIVE=T:` 换盘符）。当前工程路径是纯 ASCII，走的直连分支。

工具链：JDK 20（`local.properties` 指定，该文件不入库）、Gradle 8.7、AGP 8.6.1、
Kotlin 2.0.20、Compose Multiplatform 1.7.3、SQLDelight 2.0.2。
`targetSdk = 29` + `requestLegacyExternalStorage` 是定稿决策（架构 §6.1 / §13），**不要顺手改成 35**；2026-12-18 用户拍板不上 Google Play，维持侧载（`docs/技术预案-targetSdk升级与存储访问.md` 已归档不执行）。

## 硬约束（改代码前先看完整版：交接文档 §4）

- 三向合并**四值输入、三态语义**：`PRESENT / ABSENT / DELETED`，禁止用 `null` 兼表「没有」与「删了」
- `gameId` 是远端路径的一段：`psp:<discId>` / `retroarch:<core>/<rom>` / `melonds:<rom>`，改名等于全库改名
- 删除默认不传播；根不可达不产生删除意图，也不写 `lastSuccessAt`
- 降级只 `updateProbe`，绝不 `activate`（后者会把同 rootKey 的好行挤成 `SUPERSEDED`）
- 恢复降级的根之前必须 `fs.kind == DIRECTORY`（`RootValidator` 第 1 步会 mkdirs）
- 一个类型只能有一个 ACTIVE 目录；换路径 = 旧行 `SUPERSEDED`、不删
- 写回有白名单：melonDS 只认 `.sav` / `.ml0`–`.ml8`；恢复前用可选 SPI `restoreBlocker()` 挡孤儿档（本机无同名 ROM）
- **界面永不说假话**：「已同步」必须有 `lastSuccessAt`；「每 10 分钟检查」必须真的有东西在跑

## 已知边界（详细见交接文档 §5 / `docs/模拟器支持清单.md`）

- melonDS `.mlN` 即时存档的槽位对应关系按源码推断，未做真机逐槽验证
- 部分模拟器只验到"文件往返一致"，未做"进游戏读回进度"级验证
- 盒子（RK3528）ROM 裁了 DocumentsUI/SAF，做不了需目录选择器的场景；真机测试优先用 K80 或 AVD

## 文档

设计文档与每个里程碑的真机报告都在 `../docs/`（截图在 `../docs/screenshots/`）。按需查，不必从头读：

- `用户指南.md` — **给使用者**：安装 → 配云盘 → 扫描确认 → 日常同步 → 换机恢复，含八家模拟器的专属约束与全局边界
- `交接-项目现状.md` — **权威现状**：架构/UI/版本/单测、能力边界、代码地图、硬约束、已知坑、下一步
- `交接-凭证清单.md` — 签名 keystore 与口令在哪、怎么移交
- `整体架构设计.md` — 数据表、触发模型、合并语义、各项定稿决策
- `用户旅程与UI设计.md` — 页面状态机与文案口径
- `模拟器支持清单.md` — 各模拟器适配状态与边界
- `发布与签名.md` — release 出包与验签
- `M0` ~ `M27` — 每个里程碑的来源、改动、真机验证表、踩过的坑
