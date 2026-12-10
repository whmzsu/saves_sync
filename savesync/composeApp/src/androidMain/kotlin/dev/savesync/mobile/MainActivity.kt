package dev.savesync.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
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
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.spi.CredentialStore
import dev.savesync.mobile.sync.CloudPullService
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.ui.HomeRepository
import dev.savesync.mobile.ui.RestoreController
import dev.savesync.mobile.ui.ScanController
import dev.savesync.mobile.ui.SyncOutcome
import dev.savesync.mobile.sync.PullOutcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
                else -> App(container)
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
                )
            },
            setAutoSync = { settingsStore.setAutoSyncEnabled(it) },
            runSync = { scope -> runManualSync(database, http, configStore, credentials, settingsStore, scope) },
            newRestoreController = {
                RestoreController(
                    planner = {
                        val service = buildPullService(database, http, configStore, credentials)
                        if (service == null) {
                            Result.failure(IllegalStateException("请先连接云盘（或云盘密码已失效）"))
                        } else {
                            service.plan()
                        }
                    },
                    puller = { plan, selection ->
                        val service = buildPullService(database, http, configStore, credentials)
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
    private suspend fun runManualSync(
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
        scope: SyncScope,
    ): SyncOutcome {
        val cfg = configStore.load()
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)
        if (cfg == null) return SyncOutcome(ran = false, note = "请先连接云盘")
        if (password.isNullOrEmpty()) return SyncOutcome(ran = false, note = "密码已失效，请重新填写")

        val factory = SyncEngineFactory(this, database, http, DavConfig(cfg.baseUrl, cfg.username, password))
        val config = settingsStore.syncConfig(factory.deviceId())
        val coordinator = factory.create { config }
            ?: return SyncOutcome(ran = false, note = "请先连接云盘")

        val source = if (scope == SyncScope.All) TriggerSource.T4A_MANUAL_ALL else TriggerSource.T4B_MANUAL_SINGLE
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
    ): CloudPullService? {
        val cfg = configStore.load() ?: return null
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)?.takeIf { it.isNotEmpty() } ?: return null
        return SyncEngineFactory(this, database, http, DavConfig(cfg.baseUrl, cfg.username, password)).createPullService()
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

    private fun hasStoragePermission(): Boolean =
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}
