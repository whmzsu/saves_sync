package dev.savesync.mobile.debug

import android.content.Context
import android.util.Log
import dev.savesync.mobile.data.AndroidClock
import dev.savesync.mobile.data.SqlDelightRootBindingStore
import dev.savesync.mobile.data.SqlDelightSettingsStore
import dev.savesync.mobile.data.SqlDelightSyncStateStore
import dev.savesync.mobile.data.SyncEngineFactory
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.GameIdentity
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveSlot
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.BindingRootResolver
import dev.savesync.mobile.sync.CloudPullService
import dev.savesync.mobile.sync.DavRemoteReconciler
import dev.savesync.mobile.sync.FileLocalScanner
import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.ManifestPublisher
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullPlan
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.sync.SyncTrigger
import java.io.File

/**
 * M4 真机自检：**换机下拉**（云端驱动）。
 *
 * 换机没法用两台手机跑自检，所以用"在同一台设备上抹掉本地"来模拟：
 * 上传 → 删本地文件 + 删 `local_snapshot` / `save_version`（等价于新设备第一次打开），
 * 保留 `root_binding`（用户在新设备上刚确认过的目录）→ 走 plan/pull → 内容回来。
 *
 * 与 M3 一样，沙箱放在公共 `Documents/`，远端用真实 Apache、隔离的 gameId。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez m4test true`
 */
object M4SelfTest {

    private const val APACHE = "http://192.168.1.68:8080"
    private val dav = DavConfig(APACHE, "savesync", "SaveSync2026!")
    private const val EMU = "m4test"
    private const val ROOT_KEY = "memstick"
    private const val GAME = "psp:M4SELFTEST"
    private const val SLOT = "SAVEDATA/M4SELFTEST"

    suspend fun run(context: Context, db: SaveSyncDb): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0
        fun check(name: String, cond: Boolean, detail: String = "") {
            if (cond) pass++ else fail++
            sb.appendLine("${if (cond) "PASS" else "FAIL"}  $name${if (detail.isNotEmpty()) " — $detail" else ""}")
        }

        sb.appendLine("M4 真机自检（换机下拉：上传 → 抹掉本地 → 从云端恢复）")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT}")
        sb.appendLine()

        val publicBase = File(
            android.os.Environment.getExternalStorageDirectory(),
            "Documents/savesync-m4test",
        ).apply { deleteRecursively(); mkdirs() }
        val root = File(publicBase, "saves").apply { mkdirs() }
        val slotDir = File(root, SLOT).apply { mkdirs() }
        val dataBin = File(slotDir, "DATA.BIN").apply { writeBytes("m4-v1".encodeToByteArray()) }
        File(slotDir, "PARAM.SFO").writeBytes("sfo".encodeToByteArray())
        val aged = System.currentTimeMillis() - 20_000
        slotDir.listFiles()?.forEach { it.setLastModified(aged) }
        slotDir.setLastModified(aged)

        val http = io.ktor.client.HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 15_000
            }
        }
        val factory = SyncEngineFactory(context, db, http, dav)
        val fs = factory.fileOps()
        val clock = AndroidClock()
        val deviceId = factory.deviceId()
        val bindingStore = SqlDelightRootBindingStore(db)
        val stateStore = SqlDelightSyncStateStore(db)
        val settingsStore = SqlDelightSettingsStore(db.appSettingQueries)
        val backend = WebDavBackend(http, dav, deviceId, fs) { System.currentTimeMillis() }
        val manifest = ManifestPublisher(factory.versions(), backend, deviceId)

        // 干净起点：本机测试行 + 远端测试版本（清单最后再清，见收尾）
        runCatching {
            db.rootBindingQueries.deleteByEmulator(EMU)
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            db.syncStateQueries.deleteByEmulator(EMU)
            db.syncStateQueries.deleteByEmulator("*")
        }
        runCatching {
            var guard = 0
            while (guard++ < 50) {
                val list = backend.list(GAME, SLOT).getOrNull().orEmpty()
                if (list.isEmpty()) break
                list.forEach { backend.archive(it) }
            }
        }

        val adapter = object : EmulatorAdapter {
            override val id = EMU
            override val packageNames = listOf("fake.m4test")
            override suspend fun discover(): List<EmulatorInstance> = listOf(
                EmulatorInstance(adapterId = EMU, packageName = packageNames.first(), displayName = "M4 测试模拟器")
            )

            override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = listOf(
                RootBinding(
                    emulatorId = EMU, rootKey = ROOT_KEY, path = root.absolutePath,
                    displayPath = "m4test/saves", source = RootSource.USER_SELECTED,
                    capability = RootCapability.UNKNOWN,
                )
            )

            override suspend fun identify(binding: RootBinding): List<SaveSlot> {
                if (binding.path != root.absolutePath) return emptyList()
                if (!dataBin.exists()) return emptyList()
                return listOf(
                    SaveSlot(
                        game = GameIdentity("psp", GAME, displayName = "M4", sourceEmulator = EMU),
                        kind = SlotKind.DIRECTORY,
                        relativePath = SLOT,
                        checksum = "",
                        sizeBytes = dataBin.length(),
                        modifiedAt = dataBin.lastModified(),
                        localRef = ResourceRef.FsPath(slotDir.absolutePath),
                    )
                )
            }

            override suspend fun writeBack(slot: SaveSlot, source: ResourceRef): Result<Unit> =
                runCatching {
                    val from = File((source as ResourceRef.FsPath).path)
                    from.copyRecursively(slotDir, overwrite = true)
                    Unit
                }
        }
        val registry = object : AdapterRegistry {
            override fun byEmulatorId(id: String): EmulatorAdapter? = if (id == EMU) adapter else null
            override fun all(): List<EmulatorAdapter> = listOf(adapter)
            // 生产实现按 platform 前缀猜适配器（psp → ppsspp）；自检用的假适配器 id 不是 ppsspp，
            // 所以这里显式声明"这个 gameId 归我"，避免为了自检去改生产规则
            override fun byGameId(gameId: String): EmulatorAdapter? = if (gameId == GAME) adapter else null
        }

        // ── ① 扫描 + 确认（新设备的第一步）─────────────────────────────────────
        val scanService = ScanService(
            adapters = registry,
            validator = RootValidator(fs, AndroidPathPolicy()),
            store = bindingStore,
            writer = bindingStore,
            fs = fs,
            clock = clock,
        )
        val report = scanService.scan()
        val candidate = report.emulators.firstOrNull()?.roots?.firstOrNull()
        check("扫描：候选根可写", candidate?.usable == true, candidate?.validationMessage ?: "")
        val written = scanService.confirm(listOfNotNull(candidate?.binding))
        check("确认：写入 1 条绑定", written.saved == 1, "written=${written.saved} ${written.refused.map { it.reason }}")

        // ── ② 上传一次，让云端有东西可恢复 ────────────────────────────────────
        val config = SyncConfig(autoSyncEnabled = true, deviceId = deviceId)
        fun newCoordinator() = SyncCoordinator(
            trigger = SyncTrigger(),
            stateStore = stateStore,
            resolver = BindingRootResolver(bindingStore),
            localScanner = FileLocalScanner(registry, fs, factory.snapshots(), factory.versions(), clock),
            reconciler = DavRemoteReconciler(
                adapters = registry,
                backend = backend,
                fs = fs,
                snapshots = factory.snapshots(),
                versions = factory.versions(),
                clock = clock,
                deviceId = deviceId,
                tempDir = context.cacheDir.absolutePath + "/m4test-dl",
                manifest = manifest,
            ),
            clock = clock,
            reboot = dev.savesync.mobile.data.SharedPrefsRebootDetector(db.appSettingQueries),
            configProvider = { config },
        )
        val r1 = newCoordinator().run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator(EMU))
        check("上传：1 个槽位", r1.reconcile?.uploaded == 1, "uploaded=${r1.reconcile?.uploaded} err=${r1.reconcile?.errorMessage}")

        val afterUpload = backend.enumerateSlots().getOrNull().orEmpty()
        check(
            "清单：上传后云端能枚举到这个槽位",
            afterUpload.any { it.gameId == GAME && it.slotPath == SLOT },
            "refs=$afterUpload",
        )

        // ── ③ 模拟换机：删本地文件 + 删缓存表，保留 root_binding ───────────────
        slotDir.deleteRecursively()

        fun fileCountRestored(): Int = slotDir.listFiles()?.size ?: 0

        runCatching {
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            db.syncStateQueries.deleteByEmulator(EMU)
        }
        check("换机：本地存档已删空", !dataBin.exists())

        // ── ④ plan：云端有、本地没有 → 默认勾选 ───────────────────────────────
        val pullService = CloudPullService(
            backend = backend,
            enumerator = backend,
            adapters = registry,
            bindings = bindingStore,
            snapshots = factory.snapshots(),
            versions = factory.versions(),
            fs = fs,
            clock = clock,
            tempDir = context.cacheDir.absolutePath + "/m4test-pull",
            manifest = manifest,
        )
        val plan = pullService.plan().getOrElse {
            check("计划：拉取云端清单", false, it.message ?: "plan 失败")
            PullPlan(emptyList(), System.currentTimeMillis())
        }
        val item = plan.items.firstOrNull { it.ref.gameId == GAME }
        check("计划：列出 1 个可恢复槽位", plan.items.any { it.ref.gameId == GAME }, "items=${plan.items.size}")
        check("计划：本地判定为缺失", item?.local == LocalPresence.MISSING, "local=${item?.local} problem=${item?.problem}")
        // v0.54：进页不预勾；"本机没有的"进 suggestedSelection 供页级一键全选
        check("计划：进页不预勾", plan.defaultSelection.isEmpty(), "default=${plan.defaultSelection.size}")
        check("计划：进入一键全选集", item != null && item.key in plan.suggestedSelection)
        check("计划：没有阻断原因", item?.problem == null, item?.problem ?: "")

        // ── ⑤ pull：真的把整目录写回来 ────────────────────────────────────────
        val outcome = runCatching { pullService.pull(plan, plan.suggestedSelection) }
            .getOrElse { PullOutcome(failed = 1, errors = listOf(it.message ?: "pull 抛异常")) }
        check("恢复：下载 1 个", outcome.downloaded == 1, "downloaded=${outcome.downloaded} errors=${outcome.errors}")
        check("恢复：没有失败", outcome.failed == 0, outcome.errors.joinToString())
        val restored = runCatching { dataBin.readBytes() }.getOrNull()
        check(
            "恢复：内容与云端一致",
            restored?.decodeToString() == "m4-v1",
            "bytes=${restored?.decodeToString()}",
        )
        check("恢复：整目录两个文件都回来了", fileCountRestored() == 2, "files=${fileCountRestored()}")

        val snap = db.localSnapshotQueries.selectByRoot(root.absolutePath).executeAsList()
            .firstOrNull { it.gameId == GAME }
        // 目录槽位的 checksum 是**整目录聚合**（SlotHasher.aggregate），不是单个文件的 sha256
        val dirChecksum = dev.savesync.mobile.fs.SlotHasher.directory(fs, slotDir.absolutePath)
        check(
            "恢复：快照 checksum = 目录聚合",
            snap != null && dirChecksum != null && snap.checksum == dirChecksum,
            "snap=${snap?.checksum?.take(8)} dir=${dirChecksum?.take(8)}",
        )
        check(
            "恢复：记下 base（save_version）",
            db.saveVersionQueries.selectLatest(GAME, SLOT).executeAsOneOrNull() != null,
        )
        check("恢复：清单已发布", outcome.manifestPublished)

        // ── ⑥ 再扫一次：本地与云端一致 → 不可选 ───────────────────────────────
        val plan2 = pullService.plan().getOrElse { PullPlan(emptyList(), 0L) }
        val item2 = plan2.items.firstOrNull { it.ref.gameId == GAME }
        check("复扫：判定为已一致", item2?.local == LocalPresence.SAME, "local=${item2?.local}")
        check("复扫：不预勾也不进建议集", plan2.defaultSelection.isEmpty() && plan2.suggestedSelection.isEmpty())

        // ── ⑦ 本地改过：默认也不勾（覆盖必须人主动选）──────────────────────────
        dataBin.writeBytes("m4-local-edit".encodeToByteArray())
        dataBin.setLastModified(System.currentTimeMillis() - 20_000)
        slotDir.setLastModified(System.currentTimeMillis() - 20_000)
        val plan3 = pullService.plan().getOrElse { PullPlan(emptyList(), 0L) }
        val item3 = plan3.items.firstOrNull { it.ref.gameId == GAME }
        check("有差异：判定为不同", item3?.local == LocalPresence.DIFFERENT, "local=${item3?.local}")
        check("有差异：允许覆盖但不预勾也不进建议集", item3?.selectable == true && plan3.defaultSelection.isEmpty() && item3.key !in plan3.suggestedSelection)

        // 收尾：清远端测试版本 + 清本机测试行（顺序要紧：先删版本，清单才会是空的）
        runCatching {
            var guard = 0
            while (guard++ < 50) {
                val list = backend.list(GAME, SLOT).getOrNull().orEmpty()
                if (list.isEmpty()) break
                list.forEach { backend.archive(it) }
            }
        }
        runCatching {
            db.rootBindingQueries.deleteByEmulator(EMU)
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            db.syncStateQueries.deleteByEmulator(EMU)
            db.syncStateQueries.deleteByEmulator("*")
        }
        val cleaned = manifest.publish()
        check("收尾：清单清空", cleaned && backend.enumerateSlots().getOrNull()?.none { it.gameId == GAME } == true)

        publicBase.deleteRecursively()
        http.close()

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val text = sb.toString()
        text.lineSequence().forEach { Log.i("SaveSync", "m4test| $it") }
        return text
    }
}
