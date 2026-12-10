# SaveSync · 安卓模拟器存档同步

把 PPSSPP / RetroArch 的存档通过 WebDAV 同步到你自己的云盘，支持换机恢复。

当前状态：**M9 完成**（架构 v1.25 / UI v0.16，单测 311 例全绿，TV 盒子真机验证，**手机尚未验证**）。
接手前请读 [`../docs/交接-项目现状.md`](../docs/交接-项目现状.md)（能力边界、代码地图、硬约束、已知坑、下一步）。

## 工程结构

```
composeApp/
  src/commonMain/kotlin/dev/savesync/mobile/
    domain/     领域模型（不 import android.*）
    sync/       同步引擎：协调器 / 五步探针 / 三向合并 / 远端对账 / 换机下拉 / 目录健康
    emulator/   适配器：PpssppAdapter / RetroArchAdapter / PARAM.SFO 解析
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
  src/commonTest/   311 例：合并契约 / 探针 / WebDAV / 触发 / 适配器 / 扫描 / 健康 / 排期
```

## 构建 / 测试

```bash
python g.py :composeApp:assembleDebug      # 产物 composeApp/build/outputs/apk/debug/
python g.py :composeApp:testDebugUnitTest
```

用 `g.py` 而不是 `./gradlew`：中文路径下 JDK 20 的 test worker 会把 classpath 解错
（`ClassNotFoundException`，类实际已编译）。`g.py` 已自适应——纯 ASCII 路径直接调 `gradlew`，
非 ASCII 才 `subst` 到临时盘符（可用 `SAVESYNC_DRIVE=T:` 换盘符）。

工具链：JDK 20（`local.properties` 指定，该文件不入库）、Gradle 8.7、AGP 8.6.1、
Kotlin 2.0.20、Compose Multiplatform 1.7.3、SQLDelight 2.0.2。
`targetSdk = 29` + `requestLegacyExternalStorage` 是定稿决策（架构 §6.1 / §13），**不要顺手改成 35**。

## 硬约束（改代码前先看完整版：交接文档 §4）

- 三向合并**四值输入、三态语义**：`PRESENT / ABSENT / DELETED`，禁止用 `null` 兼表「没有」与「删了」
- `gameId` 是远端路径的一段：`psp:<discId>` / `retroarch:<core>/<rom>`，改名等于全库改名
- 删除默认不传播；根不可达不产生删除意图，也不写 `lastSuccessAt`
- 降级只 `updateProbe`，绝不 `activate`（后者会把同 rootKey 的好行挤成 `SUPERSEDED`）
- 恢复降级的根之前必须 `fs.kind == DIRECTORY`（`RootValidator` 第 1 步会 mkdirs）
- 一个类型只能有一个 ACTIVE 目录；换路径 = 旧行 `SUPERSEDED`、不删
- **界面永不说假话**：「已同步」必须有 `lastSuccessAt`；「每 10 分钟检查」必须真的有东西在跑

## 文档

设计文档与每个里程碑的真机报告都在 `../docs/`。按需查，不必从头读：

- `整体架构设计.md` — 数据表、触发模型、合并语义、各项定稿决策
- `用户旅程与UI设计.md` — 页面状态机与文案口径
- `M0` ~ `M9` — 每个里程碑的来源、改动、真机验证表、踩过的坑
