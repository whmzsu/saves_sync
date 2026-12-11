package dev.savesync.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.savesync.mobile.data.AndroidClock
import dev.savesync.mobile.data.AndroidCredentialStore
import dev.savesync.mobile.data.DatabaseFactory
import dev.savesync.mobile.data.SqlDelightCloudConfigStore
import dev.savesync.mobile.data.SqlDelightRootBindingStore
import dev.savesync.mobile.data.SqlDelightSettingsStore
import dev.savesync.mobile.data.SqlDelightSyncStateStore
import dev.savesync.mobile.data.SyncEngineFactory
import dev.savesync.mobile.data.localDayIndexOf
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.debug.AdapterTestScreen
import dev.savesync.mobile.debug.CloudConfigTestScreen
import dev.savesync.mobile.debug.DavTestScreen
import dev.savesync.mobile.debug.M2TestScreen
import dev.savesync.mobile.debug.M3TestScreen
import dev.savesync.mobile.debug.M4TestScreen
import dev.savesync.mobile.debug.GuardTestScreen
import dev.savesync.mobile.debug.SelfTestScreen
import dev.savesync.mobile.debug.SyncTestScreen
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.fs.TreeDocumentId
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.spi.CredentialStore
import dev.savesync.mobile.sync.BackupPlace
import dev.savesync.mobile.sync.BackupRow
import dev.savesync.mobile.sync.BackupUsageService
import dev.savesync.mobile.sync.CloudPullService
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.ui.HomeRepository
import dev.savesync.mobile.ui.RestoreController
import dev.savesync.mobile.ui.ScanController
import dev.savesync.mobile.ui.OpenFolderResult
import dev.savesync.mobile.ui.SyncOutcome
import dev.savesync.mobile.sync.PullOutcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    /** 建库一次，自检与正常流程共用（重建 = "从未同步"，见 §9.1.4）。 */
    private var db: SaveSyncDb? = null

    /** 存储权限拿到之前不跑任何扫描 / 校验：无权限时目录是"静默不可见"，跑出来的结论全是假的。 */
    private val storageReady = mutableStateOf(false)

    /** 应用容器只建一次；重组不能重建 HttpClient（连接泄漏）。 */
    private val container: AppContainer by lazy { buildContainer() }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            Log.i("SaveSync", "storage permission result=$granted")
            storageReady.value = true
        }

    /**
     * 系统目录选择器（v1.27）。SAF 只当"目录浏览器"用：拿到 tree URI 后解出绝对路径回传，
     * 真正的读写仍走 legacy 绝对路径（见 [TreeDocumentId]）。
     *
     * 廉价 ROM 上 DocumentsUI 被裁掉时 `launch` 会抛 ActivityNotFoundException / 直接无回调，
     * 两条降级都覆盖：前者 catch 后 complete(null)，后者用户可返回手填框自己输。
     */
    private var pendingDirPick: CompletableDeferred<String?>? = null

    private val dirPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val pending = pendingDirPick
            pendingDirPick = null
            if (pending == null) return@registerForActivityResult
            val path = if (uri == null) {
                null // 用户按返回取消
            } else {
                runCatching {
                    val docId = DocumentsContract.getTreeDocumentId(uri)
                    TreeDocumentId.toPath(docId, Environment.getExternalStorageDirectory().absolutePath)
                }.onFailure { Log.w("SaveSync", "tree uri -> path failed", it) }.getOrNull()
            }
            pending.complete(path)
        }

    /**
     * 「打开备份目录」用的文件浏览器（v1.40）。
     *
     * 复用了 `OpenDocumentTree` 这个契约并不是要选目录：它的 `createIntent` 会把 `input`
     * 塞进 `EXTRA_INITIAL_URI`，这是系统文件浏览器唯一受支持的"打开到某处"的方式。
     * 回传的 tree URI 一律丢弃——我们只借它给人看一眼文件在哪。
     */
    private val folderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { /* 只浏览，不接管结果 */ }

    /** 注入 [ScanController] 的端口：拉起选择器并挂起等待路径；不支持时返回 null。 */
    private suspend fun pickDirectory(): String? {
        val deferred = CompletableDeferred<String?>()
        pendingDirPick = deferred
        val launched = runCatching { dirPickerLauncher.launch(null) }.isSuccess
        if (!launched) {
            pendingDirPick = null
            return null
        }
        return deferred.await()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        runCatching {
            val database = DatabaseFactory.create(this)
            db = database
            val all = database.syncStateQueries.selectAll().executeAsList()
            Log.i("SaveSync", "schema ready, sync_state rows=${all.size}")
        }.onFailure {
            Log.e("SaveSync", "schema init failed", it)
        }

        if (hasStoragePermission()) {
            storageReady.value = true
        } else {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                ),
            )
        }

        val selfTest = intent?.getBooleanExtra("selftest", false) == true
        val davTest = intent?.getBooleanExtra("davtest", false) == true
        val syncTest = intent?.getBooleanExtra("synctest", false) == true
        val adapterTest = intent?.getBooleanExtra("adaptertest", false) == true
        val cloudTest = intent?.getBooleanExtra("cloudtest", false) == true
        val m2Test = intent?.getBooleanExtra("m2test", false) == true
        val m3Test = intent?.getBooleanExtra("m3test", false) == true
        val m4Test = intent?.getBooleanExtra("m4test", false) == true
        val m5Test = intent?.getBooleanExtra("m5test", false) == true
        setContent {
            when {
                !storageReady.value -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("等待存储权限…")
                }
                selfTest -> SelfTestScreen()
                davTest -> DavTestScreen()
                syncTest -> SyncTestScreen(db)
                adapterTest -> AdapterTestScreen(this)
                cloudTest -> CloudConfigTestScreen(this)
                m2Test -> M2TestScreen(this, db)
                m3Test -> M3TestScreen(this, db)
                m4Test -> M4TestScreen(this, db)
                m5Test -> GuardTestScreen(this, db)
                else -> App(container, startAt = intent?.getStringExtra("screen"))
            }
        }
    }

    /** 组装应用层依赖：平台实现（Keystore / SQLDelight / OkHttp）只在这一处出现。 */
    private fun buildContainer(): AppContainer {
        val database = db ?: throw IllegalStateException("数据库未初始化")
        val credentials = AndroidCredentialStore(this)
        val configStore = SqlDelightCloudConfigStore(database.appSettingQueries)
        val settingsStore = SqlDelightSettingsStore(database.appSettingQueries)
        val bindingStore = SqlDelightRootBindingStore(database)
        val stateStore = SqlDelightSyncStateStore(database)
        val http = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 10_000
            }
        }

        // 只读骨架（dav = null）：扫描 / 主页数据都不需要网络；真正同步时再建带 dav 的实例
        val base = SyncEngineFactory(this, database, http, dav = null)
        val clock = AndroidClock()
        val scanService = ScanService(
            adapters = base.adapterRegistry(),
            validator = RootValidator(base.fileOps(), AndroidPathPolicy()),
            store = bindingStore,
            writer = bindingStore,
            fs = base.fileOps(),
            clock = clock,
        )
        val homeRepo = HomeRepository(
            bindings = bindingStore,
            stateStore = stateStore,
            settings = settingsStore,
            adapters = base.adapterRegistry(),
            cloud = { configStore.load() },
            clock = clock,
        )

        val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dateFmt = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
        val fullFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

        return AppContainer(
            credentialStore = credentials,
            loadConfig = { configStore.load() },
            saveConfig = { config, password ->
                val stored = credentials.save(CredentialStore.KEY_WEBDAV_PASSWORD, password)
                if (stored) {
                    configStore.save(config)
                    true
                } else {
                    false
                }
            },
            nowMillis = { System.currentTimeMillis() },
            probe = { cfg: DavConfig ->
                {
                    withContext(Dispatchers.IO) {
                        DavPreflight(http, cfg).run()
                    }
                }
            },
            loadHome = { homeRepo.load() },
            newScanController = {
                ScanController(
                    scanner = { scanService.scan() },
                    confirmer = { scanService.confirm(it) },
                    customTypes = { base.adapterRegistry().customRootTypes() },
                    customProber = { id, path, name, allowDup ->
                        scanService.probeCustomRoot(id, path, name, allowDup)
                    },
                    pickDirectory = { pickDirectory() },
                    // 判重快照只取自定义根的名字：内置模拟器没有"名字"这回事
                    customNames = {
                        bindingStore.activeAll()
                            .filter { WholeDirAdapter.isCustomEmulatorId(it.emulatorId) }
                            .map { WholeDirAdapter.nameOf(it) }
                    },
                )
            },
            setAutoSync = { settingsStore.setAutoSyncEnabled(it) },
            setPeriodMinutes = { settingsStore.setPeriodMinutes(it) },
            setEmulatorEnabled = { id, enabled -> settingsStore.setEmulatorEnabled(id, enabled) },
            setBackupKeep = { settingsStore.setBackupKeep(it) },
            // 走盘统计：可能几百毫秒，必须离主线程；份数从同一个设置存储读，
            // 界面上的 chip 与实际清理规则不可能分叉
            loadBackupUsage = {
                withContext(Dispatchers.IO) {
                    val keep = settingsStore.backupKeep()
                    BackupUsageService(
                        bindings = bindingStore,
                        fs = base.fileOps(),
                        appBackupRoot = filesDir.absolutePath + "/savesync-backup",
                        clock = clock,
                    ).measure(keep)
                }
            },
            openBackupFolder = { row -> openBackupFolder(row) },
            // 移除只动绑定与同步状态：本地文件与云端版本都不碰（界面上那句确认文案是这么承诺的）
            removeEmulator = { id ->
                withContext(Dispatchers.IO) {
                    bindingStore.deactivate(id)
                    stateStore.forget(id)
                }
            },
            appVersion = appVersionName(),
            runSync = { scope -> runSyncWith(
                TriggerSource.T4A_MANUAL_ALL.takeIf { scope == SyncScope.All } ?: TriggerSource.T4B_MANUAL_SINGLE,
                scope, database, http, configStore, credentials, settingsStore, scanService,
            ) },
            // T2 周期检查：与手动同一个引擎，只是源不同（不跳结果页、不打转圈）
            runPeriodicCheck = {
                // 失败必须留痕：周期任务静默失败等于"这个功能从来没存在过"，
                // 而主页还在按 periodMinutes 承诺"每 N 分钟检查一次"
                runCatching {
                    runSyncWith(
                        TriggerSource.T2_PERIODIC, SyncScope.All,
                        database, http, configStore, credentials, settingsStore, scanService,
                    )
                }.onFailure { println("SAVESYNC_T2 failed: $it") }
                Unit
            },
            newRestoreController = {
                RestoreController(
                    planner = {
                        val service = buildPullService(database, http, configStore, credentials, settingsStore)
                        if (service == null) {
                            Result.failure(IllegalStateException("请先连接云盘（或云盘密码已失效）"))
                        } else {
                            service.plan()
                        }
                    },
                    puller = { plan, selection ->
                        val service = buildPullService(database, http, configStore, credentials, settingsStore)
                        service?.pull(plan, selection)
                            ?: PullOutcome(failed = 1, errors = listOf("请先连接云盘"))
                    },
                )
            },
            formatClock = { ts ->
                val age = System.currentTimeMillis() - ts
                val f = if (age in 0 until 86_400_000L) clockFmt else dateFmt
                synchronized(f) { f.format(Date(ts)) }
            },
            formatDateTime = { ts -> synchronized(fullFmt) { fullFmt.format(Date(ts)) } },
            deviceId = base.deviceId(),
            localDayIndex = { ts -> localDayIndexOf(ts) },
            // 探针要写文件，明确切 IO——别占 Compose 的 main dispatcher
            revalidateBindings = { withContext(Dispatchers.IO) { scanService.revalidateAll() } },
        )
    }

    /**
     * 手动同步（T4a / T4b）。
     *
     * 每次都新建 [SyncEngineFactory]：它要求构造时就拿到 `DavConfig`（含密码），
     * 而密码在 Keystore 里只能 suspend 读。同步是低频操作，不为此把工厂改成可变状态。
     */
    /**
     * 跑一次同步（T2 周期 / T4 手动共用）。
     *
     * 每次都新建 [SyncEngineFactory]：它要求构造时就拿到 `DavConfig`（含密码），
     * 而密码在 Keystore 里只能 suspend 读。同步是低频操作，不为此把工厂改成可变状态。
     *
     * [source] 由调用方给：调度判定（周期是否到期、AUTO_OFF 是否放行传输）全在
     * `SyncTrigger` 里按源区分，这里绝不能"猜"一个源。
     */
    private suspend fun runSyncWith(
        source: TriggerSource,
        scope: SyncScope,
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
        scanService: ScanService,
    ): SyncOutcome {
        val cfg = configStore.load()
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)
        if (cfg == null) return SyncOutcome(ran = false, note = "请先连接云盘")
        if (password.isNullOrEmpty()) return SyncOutcome(ran = false, note = "密码已失效，请重新填写")

        val factory = SyncEngineFactory(
            this, database, http, DavConfig(cfg.baseUrl, cfg.username, password),
            backupKeep = settingsStore.backupKeep(),
        )
        val config = settingsStore.syncConfig(factory.deviceId())
        // 巡检顺带修目录健康（v1.23）：坏掉的根就地降级、回来的根重探恢复。
        // 复用同一个 scanService，探针写法（`activate` vs `updateProbe`）只有一处实现。
        val coordinator = factory.create({ config }, rootHealth = scanService)
            ?: return SyncOutcome(ran = false, note = "请先连接云盘")

        return toOutcome(coordinator.run(source, scope))
    }

    /**
     * 换机下拉的服务实例（v1.19）。
     *
     * 每次进入恢复页新建：`SyncEngineFactory` 构造时就要 `DavConfig`（含密码），而密码在 Keystore
     * 里只能 suspend 读。恢复是低频操作，不为此把工厂改成可变状态。
     */
    private suspend fun buildPullService(
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
    ): CloudPullService? {
        val cfg = configStore.load() ?: return null
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)?.takeIf { it.isNotEmpty() } ?: return null
        return SyncEngineFactory(
            this, database, http, DavConfig(cfg.baseUrl, cfg.username, password),
            // 恢复也是"覆盖本地"，份数与自动同步共用同一个设置（v1.40）
            backupKeep = settingsStore.backupKeep(),
        ).createPullService()
    }

    private fun toOutcome(r: SyncCoordinator.RunResult?): SyncOutcome {
        if (r == null) return SyncOutcome(ran = false, note = "请先连接云盘")
        val c = r.reconcile
        return SyncOutcome(
            ran = r.decision.shouldRun,
            uploaded = c?.uploaded ?: 0,
            downloaded = c?.downloaded ?: 0,
            keptBoth = c?.keptBoth ?: 0,
            deferred = c?.deferred ?: 0,
            pendingDelete = c?.pendingDelete ?: 0,
            failed = c?.failed ?: 0,
            blocked = c?.blocked ?: 0,
            blockedReason = c?.blockedReason,
            scannedRoots = r.scannedRoots,
            uncheckedRoots = r.uncheckedRoots,
            uncheckedReason = r.uncheckedReason,
            note = r.note,
            errorMessage = c?.errorMessage,
        )
    }

    /**
     * 打开备份目录（v1.40，v1.41 起能真正停在备份目录上）。
     *
     * 走过的三条路，前两条在真机上都失败了，记在这里免得下次再试一遍：
     * ① `ACTION_VIEW` + `file://`：安卓 7 起直接抛 `FileUriExposedException`。
     * ② `ACTION_VIEW` + `content://com.android.externalstorage.documents/...`：
     *    HyperOS 上有 **7 个**应用认领（阿里云盘、百度网盘、网易云音乐、夸克…），
     *    弹出来的是这种选择框；点名 ES 文件浏览器则卡在"本地"一直转圈。
     * ③ 现在这条：`OPEN_DOCUMENT_TREE` + `EXTRA_INITIAL_URI`，即系统文件浏览器（DocumentsUI）
     *    并指定起始位置。实测能停在目标目录上，稳定、不依赖第三方 App。
     *
     * 目录名从 `.savesync-bak` 改成 `savesync-bak` 之后，DocumentsUI 可以直接进去——
     * 隐藏目录它是不会显示的，那正是老版本只能打开父目录的原因。
     * 唯一还回落到父级的情况是安卓 7.x：`EXTRA_INITIAL_URI` 是 API 26 才有的，
     * 老系统会忽略它、开到自己的默认位置，所以那时不能声称"已打开备份目录"。
     */
    private fun openBackupFolder(row: BackupRow): OpenFolderResult {
        if (row.place == BackupPlace.APP_PRIVATE) return OpenFolderResult.PRIVATE
        if (!File(row.path).isDirectory) return OpenFolderResult.MISSING
        val initial = documentUriFor(row.path) ?: return OpenFolderResult.MISSING
        if (!runCatching { folderLauncher.launch(initial) }.isSuccess) return OpenFolderResult.NO_APP
        // 安卓 8.0 起 DocumentsUI 才认 EXTRA_INITIAL_URI
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            OpenFolderResult.OPENED
        } else {
            OpenFolderResult.OPENED_AT_PARENT
        }
    }

    /** `/storage/emulated/0/a/b` → `content://com.android.externalstorage.documents/document/primary%3Aa%2Fb`。 */
    private fun documentUriFor(path: String): Uri? = runCatching {
        val primary = Environment.getExternalStorageDirectory().absolutePath
        if (!path.startsWith("$primary/")) return@runCatching null
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:" + path.removePrefix("$primary/"),
        )
    }.getOrNull()

    /** 设置页「本机」显示的版本号：从包管理器读，读不到就留空（界面显示 "—"，不编一个）。 */    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun hasStoragePermission(): Boolean =
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED


}
