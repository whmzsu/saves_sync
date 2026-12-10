# SaveSync（存档同步）· M1 骨架

安卓端多平台模拟器存档同步。架构与 UI 契约见上级目录 `../docs/`。

## 工程结构

```
composeApp/
  src/commonMain/kotlin/dev/savesync/mobile/
    domain/     领域模型（不 import android.*）
    sync/       同步引擎（触发 / 调度 / 探针 / 三向合并）
    emulator/   适配器：PpssppAdapter / RetroArchAdapter / PARAM.SFO 解析
    fs/         FileOps 与 PathPolicy（引擎的文件抽象）
    spi/        三个扩展点：EmulatorAdapter / StorageBackend / PlatformRuntime
                + PackageInventory（L1 包清单，非冻结 SPI）
    App.kt      Compose 入口
  src/commonMain/sqldelight/dev/savesync/mobile/db/
    SyncState.sq  RootBinding.sq  AppSetting.sq  EmulatorCustom.sq
    SaveVersion.sq  LocalSnapshot.sq  GameName.sq
  src/commonTest/kotlin/   三向合并 16 例契约表 + gameId 命名规则
  src/androidMain/         MainActivity、AndroidManifest
```

`targetSdk = 29` + `requestLegacyExternalStorage` 是定稿决策（架构 §6.1 / §13），不要顺手改成 35。

## 构建 / 测试

**必须用 `python g.py`，不要直接 `./gradlew`。**

```bash
python g.py :composeApp:assembleDebug      # 产物 composeApp/build/outputs/apk/debug/
python g.py :composeApp:testDebugUnitTest  # 92 例：合并 3 / 探针 13 / WebDAV 14 / 触发 16 / 调度 12 / 适配器 25 / 其它
```

原因：工程在中文路径下时，Gradle 的 test worker 会 `ClassNotFoundException`（类已编译、classpath 也含该目录，但 JVM 读参数时路径被 GBK/UTF-8 解错）。`g.py` 把工程 `subst` 到 `S:` 再执行，构建产物仍落在真实目录。用 Python 而不是 shell 是因为 Git Bash 传中文参数给 Windows 程序时会转码，脚本里拿到的路径已经损坏。

工具链：JDK 20（`local.properties` 指定）、Gradle 8.7、AGP 8.6.1、Kotlin 2.0.20、Compose Multiplatform 1.7.3、SQLDelight 2.0.2。

## 已定的硬约束（改代码前先看）

- 三向合并是**四值输入、三态语义**：`PRESENT / ABSENT / DELETED`，禁止用 `null` 兼表「没有」与「删了」（§5.2.1）
- `gameId` 是远端路径的一段：`psp:<discId>` / `retroarch:<core>/<rom>`，改名等于全库改名（§3.1）
- 删除默认不传播；根不可达不产生删除意图（§5.2.1）
- 适配器只回答"这个根下有什么"：根必须先过 `RootValidator`，`identify` 里还要再挡一次非 `READ_WRITE` 的绑定
- PSP 的 `gameId` 取 `SAVEDATA/<目录名>`，**不拿正则做门槛**（`[A-Z]{4}\d{5}` 只算置信度，否则非标准 ID 会被丢掉）
- 表分事实 / 意愿 / 缓存，「清空索引」只删缓存（§9.1）
