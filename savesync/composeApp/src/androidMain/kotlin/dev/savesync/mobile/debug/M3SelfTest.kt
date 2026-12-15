package dev.savesync.mobile.debug

import android.content.Context
import android.util.Log
import dev.savesync.mobile.data.AndroidClock
import dev.savesync.mobile.data.SharedPrefsRebootDetector
import dev.savesync.mobile.data.SqlDelightRootBindingStore
import dev.savesync.mobile.data.SqlDelightSettingsStore
import dev.savesync.mobile.data.SqlDelightSyncStateStore
import dev.savesync.mobile.data.SyncEngineFactory
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.CloudConfig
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
import dev.savesync.mobile.spi.BackendCapabilities
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.EmulatorInstance
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.BindingRootResolver
import dev.savesync.mobile.sync.DavRemoteReconciler
import dev.savesync.mobile.sync.FileLocalScanner
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.sync.SyncTrigger
import dev.savesync.mobile.ui.HomeRepository
import dev.savesync.mobile.ui.RowState
import java.io.File

/**
 * M3 真机自检：**扫描确认写库 → 主页数据 → 手动同步**整条链路。
 *
 * 与 M2 的区别：M2 验的是"单个组件对真实文件/真实 WebDAV 是否工作"，
 * M3 验的是"用户点完主页按钮之后，四张表是否互相一致"。
 *
 * 用独立的 `emulatorId = m3test`，不碰用户真实的 PPSSPP/RetroArch 绑定；
 * 远端与本地都在隔离的沙箱里，跑完清理。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez m3test true`
 */
object M3SelfTest {

    private const val APACHE = "http://192.168.1.68:8080"
    private val dav = DavConfig(APACHE, "savesync", "SaveSync2026!")
    private const val EMU = "m3test"
    private const val ROOT_KEY = "memstick"
    private const val GAME = "psp:M3SELFTEST"
    private const val SLOT = "SAVEDATA/M3SELFTEST"

    suspend fun run(context: Context, db: SaveSyncDb): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0
        fun check(name: String, cond: Boolean, detail: String = "") {
            if (cond) pass++ else fail++
            sb.appendLine("${if (cond) "PASS" else "FAIL"}  $name${if (detail.isNotEmpty()) " — $detail" else ""}")
        }

        sb.appendLine("M3 真机自检（扫描确认 + 主页数据 + 手动同步）")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT}")
        sb.appendLine()

        // 沙箱必须放在**公共 Documents/** 下：应用私有目录会被 PathPolicy 判为"不持久"而拒绝
        // （那条判据是对的——卸载 App 会连存档一起删）。Documents 在 MediaProvider 白名单内。
        val publicBase = File(
            android.os.Environment.getExternalStorageDirectory(),
            "Documents/savesync-m3test",
        ).apply { deleteRecursively(); mkdirs() }
        val root = File(publicBase, "saves").apply { mkdirs() }
        val slotDir = File(root, SLOT).apply { mkdirs() }
        val dataBin = File(slotDir, "DATA.BIN").apply { writeBytes("m3-v1".encodeToByteArray()) }
        File(slotDir, "PARAM.SFO").writeBytes("sfo".encodeToByteArray())
        // 把 mtime 往前挪：巡检的 stable 判定是"文件安静了若干秒"，
        // 刚写出来的存档会被判"写入中"而延后一轮——那是正确行为，不是 bug。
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
        val bindingStore = SqlDelightRootBindingStore(db)
        val stateStore = SqlDelightSyncStateStore(db)
        val settingsStore = SqlDelightSettingsStore(db.appSettingQueries)
        val backend = WebDavBackend(http, dav, factory.deviceId(), fs) { System.currentTimeMillis() }

        // 干净起点：清本机的测试行 + 远端的测试版本
        runCatching {
            db.rootBindingQueries.deleteByEmulator(EMU)
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            db.syncStateQueries.deleteByEmulator(EMU)
        }
        runCatching {
            var guard = 0
            while (guard++ < 50) {
                val list = backend.list(GAME, SLOT).getOrNull().orEmpty()
                if (list.isEmpty()) break
                list.forEach { backend.archive(it) }
            }
        }

        // 假适配器：只认这个沙箱根，避免依赖盒子上真的装了 PPSSPP
        val adapter = object : EmulatorAdapter {
            override val id = EMU
            override val packageNames = listOf("fake.m3test")
            override suspend fun discover(): List<EmulatorInstance> = listOf(
                EmulatorInstance(adapterId = EMU, packageName = packageNames.first(), displayName = "M3 测试模拟器")
            )

            override suspend fun locate(instance: EmulatorInstance): List<RootBinding> = listOf(
                RootBinding(
                    emulatorId = EMU, rootKey = ROOT_KEY, path = root.absolutePath,
                    displayPath = "m3test/saves", source = RootSource.USER_SELECTED,
                    capability = RootCapability.UNKNOWN,
                )
            )

            override suspend fun identify(binding: RootBinding): List<SaveSlot> {
                if (binding.path != root.absolutePath) return emptyList()
                if (!dataBin.exists()) return emptyList()
                val bytes = dataBin.readBytes()
                return listOf(
                    SaveSlot(
                        game = GameIdentity("psp", GAME, displayName = "M3", sourceEmulator = EMU),
                        kind = SlotKind.DIRECTORY,
                        relativePath = SLOT,
                        checksum = "",
                        sizeBytes = bytes.size.toLong(),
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
        }

        // ── ① 扫描：真探针 → 候选可用 + 证据 ─────────────────────────────────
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
        check("扫描：发现 1 个模拟器", report.emulators.size == 1, "count=${report.emulators.size}")
        check("扫描：候选根可写", candidate?.usable == true, candidate?.validationMessage ?: "")
        check("扫描：数出 1 个存档", candidate?.evidence?.saveCount == 1, "saveCount=${candidate?.evidence?.saveCount}")

        // ── ② 确认：写 root_binding（ACTIVE + READ_WRITE + 校验时间）───────────
        val written = scanService.confirm(listOfNotNull(candidate?.binding))
        check("确认：写入 1 条绑定", written.saved == 1, "written=${written.saved} ${written.refused.map { it.reason }}")
        val active = bindingStore.activeByEmulator(EMU)
        check("确认：root_binding 有 ACTIVE 行", active.size == 1, "size=${active.size}")
        check("确认：capability=READ_WRITE", active.singleOrNull()?.capability == RootCapability.READ_WRITE)
        check("确认：记录了校验时间", (active.singleOrNull()?.validatedAt ?: 0) > 0)

        val rescan = scanService.scan()
        check("重扫：识别为已启用", rescan.emulators.firstOrNull()?.roots?.firstOrNull()?.alreadyActive == true)
        check("重扫：不自动确认", rescan.autoConfirm == null)

        // ── ③ 主页数据：真实四张表 → 一行，未同步为灰 ─────────────────────────
        val cloud = CloudConfig(
            presetId = "other", baseUrl = APACHE, username = "savesync",
            capabilities = BackendCapabilities(), conditionalWrite = false,
            remoteCount = -1, connectedAt = clock.nowMillis(),
        )
        val homeRepo = HomeRepository(
            bindingStore, stateStore, settingsStore, registry,
            factory.snapshots(), { cloud }, clock,
        )
        val home1 = homeRepo.load()
        check("主页：有 1 行", home1.rows.size == 1, "rows=${home1.rows.size}")
        check("主页：已就绪（云盘 + 目录）", home1.ready)
        check("主页：数出 1 个存档", home1.rows.firstOrNull()?.saveCount == 1)
        check("主页：未同步为灰", home1.rows.firstOrNull()?.state == RowState.NOT_SYNCED)
        check("主页：节奏带未同步", home1.rhythm(clock.nowMillis()).contains("尚未同步"))

        // ── ④ 手动同步（T4B）：真实上传 + base 落库 ───────────────────────────
        val config = SyncConfig(autoSyncEnabled = true, deviceId = factory.deviceId())
        fun newCoordinator(cfg: SyncConfig) = SyncCoordinator(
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
                deviceId = factory.deviceId(),
                tempDir = context.cacheDir.absolutePath + "/m3test-dl",
            ),
            clock = clock,
            reboot = SharedPrefsRebootDetector(db.appSettingQueries),
            configProvider = { cfg },
        )

        val r1 = newCoordinator(config).run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator(EMU))
        check("同步：手动源立即执行", r1.decision.shouldRun, r1.decision.reason)
        check(
            "同步：上传 1 个",
            r1.reconcile?.uploaded == 1,
            "uploaded=${r1.reconcile?.uploaded} failed=${r1.reconcile?.failed} err=${r1.reconcile?.errorMessage}",
        )
        check("同步：save_version 记了 base", db.saveVersionQueries.selectLatest(GAME, SLOT).executeAsOneOrNull() != null)

        val r2 = newCoordinator(config).run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator(EMU))
        check("同步：第二轮不重传", (r2.reconcile?.uploaded ?: 0) == 0, "uploaded=${r2.reconcile?.uploaded}")

        // ── ⑤ 主页数据：同步后为绿 + 节奏带正常 ───────────────────────────────
        val home2 = homeRepo.load()
        check("主页：同步后为已同步", home2.rows.firstOrNull()?.state == RowState.SYNCED, "state=${home2.rows.firstOrNull()?.state}")
        check("主页：节奏带有上次同步", home2.rhythm(clock.nowMillis()).contains("已同步"), home2.rhythm(clock.nowMillis()))

        // ── ⑥ 总闸关闭：手动仍能传 ────────────────────────────────────────────
        dataBin.writeBytes("m3-v2".encodeToByteArray())
        dataBin.setLastModified(System.currentTimeMillis() - 20_000)
        // 目录 mtime 也会因写文件而刷新，一起往前挪，避免又判"写入中"
        slotDir.setLastModified(System.currentTimeMillis() - 20_000)
        val r3 = newCoordinator(config.copy(autoSyncEnabled = false))
            .run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator(EMU))
        check("总闸关闭：手动源仍执行", r3.decision.shouldRun, r3.decision.reason)
        check("总闸关闭：仍完成上传", (r3.reconcile?.uploaded ?: 0) == 1, "uploaded=${r3.reconcile?.uploaded}")

        // 清理：恢复设备到干净状态（含 '*' 行，避免节奏带显示刚同步过）
        runCatching {
            db.rootBindingQueries.deleteByEmulator(EMU)
            db.localSnapshotQueries.deleteSlot(GAME, SLOT)
            db.saveVersionQueries.deleteByGame(GAME)
            db.syncStateQueries.deleteByEmulator(EMU)
            db.syncStateQueries.deleteByEmulator("*")
            publicBase.deleteRecursively()
        }
        runCatching {
            var guard = 0
            while (guard++ < 50) {
                val list = backend.list(GAME, SLOT).getOrNull().orEmpty()
                if (list.isEmpty()) break
                list.forEach { backend.archive(it) }
            }
        }
        http.close()

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val text = sb.toString()
        text.lineSequence().forEach { Log.i("SaveSync", "m3test| $it") }
        return text
    }
}
