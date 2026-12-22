package dev.savesync.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import dev.savesync.mobile.data.AndroidDeviceProfile
import dev.savesync.mobile.data.AndroidProcessProbe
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
import dev.savesync.mobile.domain.DeviceName
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.fs.TreeDocumentId
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.spi.CredentialStore
import dev.savesync.mobile.sync.BackupPlace
import dev.savesync.mobile.sync.BackupRestoreService
import dev.savesync.mobile.sync.BackupRow
import dev.savesync.mobile.sync.BackupUsageService
import dev.savesync.mobile.sync.CancelSignal
import dev.savesync.mobile.sync.CloudPullService
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import dev.savesync.mobile.sync.FirstMeetReport
import dev.savesync.mobile.sync.PendingService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.sync.SyncProgress
import dev.savesync.mobile.ui.HomeRepository
import dev.savesync.mobile.ui.RestoreController
import dev.savesync.mobile.ui.ScanController
import dev.savesync.mobile.ui.FolderApp
import dev.savesync.mobile.ui.FolderApps
import dev.savesync.mobile.ui.FolderBlock
import dev.savesync.mobile.ui.FolderUriKind
import dev.savesync.mobile.ui.InstalledApp
import dev.savesync.mobile.ui.OpenFolderResult
import dev.savesync.mobile.ui.PendingController
import dev.savesync.mobile.ui.dedupeFolderApps
import dev.savesync.mobile.ui.SyncOutcome
import dev.savesync.mobile.sync.PullOutcome
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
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
            requestInstalledAppsIfNeeded()
        }

    /**
     * ColorOS 私有运行时权限 `com.android.permission.GET_INSTALLED_APPS`（v1.79）。
     *
     * 没这个权限时 `getInstalledPackages()` 被裁成只返回自己，扫描页对已装的模拟器一律
     * 报"没有找到"。它 `prot=dangerous`，用户点"允许"就恢复全量——不是 signature 权限。
     *
     * 只在真有这个权限的机型上请求：`getPermissionInfo` 抛 NameNotFoundException 说明是
     * AOSP 系（权限不存在，request 也是立即 denied），直接跳过，避免无谓的调用。
     * 用户拒绝也不影响功能，[dev.savesync.mobile.data.AndroidPackageInventory] 会退回
     * 按 KnownPackages 逐个查。
     */
    private val installedAppsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i("SaveSync", "GET_INSTALLED_APPS result=$granted")
        }

    private fun requestInstalledAppsIfNeeded() {
        val declared = runCatching { packageManager.getPermissionInfo(INSTALLED_APPS_PERM, 0) }
            .getOrNull() ?: return
        Log.i("SaveSync", "GET_INSTALLED_APPS declared, prot=${declared.protection}")
        if (checkSelfPermission(INSTALLED_APPS_PERM) == PackageManager.PERMISSION_GRANTED) return
        runCatching { installedAppsLauncher.launch(INSTALLED_APPS_PERM) }.onFailure {
            Log.w("SaveSync", "request GET_INSTALLED_APPS failed", it)
        }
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
            requestInstalledAppsIfNeeded()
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
                // v1.53：**不能给整个请求设上限**。原来 requestTimeoutMillis = 10s，
                // 意味着"任何一次上传/下载只要超过 10 秒就失败"——一个 400MB 的存档目录
                // 在局域网上也传不完（实测就是这么炸的），而慢速移动网络下 10MB 的即时存档
                // 同样传不完。这条限制会让流式化失去意义：能传了，但传不完。
                // Ktor 不接受 0：无限要写成 INFINITE_TIMEOUT_MS（写成 0 会当场抛，App 起不来）
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = 8_000
                // 空闲 30 秒没有任何字节往来才算断线：足够容忍慢速链路，也不会让卡死的连接挂一整天
                socketTimeoutMillis = 30_000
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
            snapshots = base.snapshots(),
            cloud = { configStore.load() },
            clock = clock,
        )

        val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val secFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val dateFmt = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
        val dateSecFmt = SimpleDateFormat("MM/dd HH:mm:ss", Locale.getDefault())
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
                    // 名称候选（v1.66）：桌面上有图标、且**不是系统内置**的应用。
                    // 系统应用（设置/电话/日历）永远不会是"一个游戏目录"，列进来只是噪音。
                    installedApps = {
                        withContext(Dispatchers.IO) { launchableThirdPartyApps() }
                    },
                )
            },
            setAutoSync = { settingsStore.setAutoSyncEnabled(it) },
            setPeriodMinutes = { settingsStore.setPeriodMinutes(it) },
            setEmulatorEnabled = { id, enabled -> settingsStore.setEmulatorEnabled(id, enabled) },
            setBackupKeep = { settingsStore.setBackupKeep(it) },
            loadCloudKeep = { settingsStore.cloudKeep() },
            setCloudKeep = { settingsStore.setCloudKeep(it) },
            // 走盘统计：可能几百毫秒到几秒，必须离主线程；份数从同一个设置存储读，
            // 界面上的 chip 与实际清理规则不可能分叉。
            // 每量完一个根回主线程推一次（v1.56）：大目录下先看到数字，比"统计中…"干等着好
            loadBackupUsage = { onPartial ->
                withContext(Dispatchers.IO) {
                    val keep = settingsStore.backupKeep()
                    BackupUsageService(
                        bindings = bindingStore,
                        fs = base.fileOps(),
                        appBackupRoot = filesDir.absolutePath + "/savesync-backup",
                        clock = clock,
                    ).measure(keep) { partial ->
                        withContext(Dispatchers.Main) { onPartial(partial) }
                    }
                }
            },
            listFolderApps = { row ->
                withContext(Dispatchers.IO) { listFolderApps(row) }
            },
            openFolderWith = { row, app -> openFolderWith(row, app) },
            // 本地还原：先用选中那份覆盖当前存档，覆盖前照例再备份一份（失败即中止）
            restoreLocalBackup = { row, file ->
                withContext(Dispatchers.IO) {
                    BackupRestoreService(
                        bindings = bindingStore,
                        fs = base.fileOps(),
                        appBackupRoot = filesDir.absolutePath + "/savesync-backup",
                        clock = clock,
                        adapters = base.adapterRegistry(),
                        running = { pkg -> AndroidProcessProbe.isRunning(this@MainActivity, pkg) },
                    ).restore(row.emulatorId, backupPath = file.path, keep = settingsStore.backupKeep())
                }
            },
            // 移除只动绑定与同步状态：本地文件与云端版本都不碰（界面上那句确认文案是这么承诺的）
            removeEmulator = { id ->
                withContext(Dispatchers.IO) {
                    bindingStore.deactivate(id)
                    stateStore.forget(id)
                }
            },
            appVersion = appVersionName(),
            runSync = { scope, onProgress, cancel -> runSyncWith(
                TriggerSource.T4A_MANUAL_ALL.takeIf { scope == SyncScope.All } ?: TriggerSource.T4B_MANUAL_SINGLE,
                scope, database, http, configStore, credentials, settingsStore, scanService,
                onProgress = onProgress, cancel = cancel,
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
            // 首次相遇（v1.69）：手动同步前先判一次"云端有历史、本机也不同"的槽位。
            // 云盘没连 / 密码失效 / 断网时一律返回空报告——查不出云端版本就没有
            // "云端有历史"这个前提，此时不该拦下同步，同步会照旧走 KEEP_BOTH（数据安全）
            checkFirstMeet = { emulatorId ->
                withContext(Dispatchers.IO) {
                    runCatching {
                        buildFactory(database, http, configStore, credentials, settingsStore)
                            ?.createFirstMeetService()?.check(emulatorId)
                            ?: FirstMeetReport()
                    }.getOrElse { FirstMeetReport() }
                }
            },
            // 「用云端的」：只拉这一批槽位的最新版。走恢复页同一条链路（原子替换 + .bak 备份 +
            // 写回后校验），不另写一套下载——两套下载迟早会有一套忘了备份
            pullFirstMeet = { items, onProgress ->
                withContext(Dispatchers.IO) {
                    val service = buildPullService(database, http, configStore, credentials, settingsStore)
                    if (service == null) {
                        PullOutcome(failed = 1, errors = listOf("请先连接云盘（或云盘密码已失效）"))
                    } else {
                        val plan = service.plan().getOrElse {
                            return@withContext PullOutcome(
                                failed = 1,
                                errors = listOf(it.message ?: "读取云端清单失败"),
                            )
                        }
                        val wanted = items.map { it.key }.toSet()
                        val keys = plan.items
                            .filter { it.ref.gameId + "\n" + it.ref.slotPath in wanted }
                            .mapNotNull { it.versions.firstOrNull()?.versionKey }
                            .toSet()
                        if (keys.isEmpty()) {
                            PullOutcome(
                                failed = 1,
                                errors = listOf("云端清单里没找到这些槽位，请到「从云端恢复」页手动挑"),
                            )
                        } else {
                            // v0.3.48：进度回调从 IO 切回主线程再交给界面（同 loadBackupUsage 的做法）
                            service.pull(plan, keys) { p ->
                                withContext(Dispatchers.Main) { onProgress(p) }
                            }
                        }
                    }
                }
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
                    puller = { plan, selection, onProgress, cancel ->
                        val service = buildPullService(database, http, configStore, credentials, settingsStore)
                        service?.pull(plan, selection, cancel, onProgress)
                            ?: PullOutcome(failed = 1, errors = listOf("请先连接云盘"))
                    },
                    deleter = { ref, versionKey ->
                        val service = buildPullService(database, http, configStore, credentials, settingsStore)
                        val result = service?.deleteVersion(ref, versionKey)
                            ?: Result.failure(IllegalStateException("请先连接云盘（或云盘密码已失效）"))
                        // 删成功后立刻重数（v1.76）：主页那条"有 N 个存档在云端有两份不同内容"
                        // 读的是缓存，而删除发生在恢复链、不会被同步链的刷新策略看见。
                        // 不补这一下，用户删完回主页会被一条点进去什么都没有的提示引走。
                        if (result.isSuccess) {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    val cfg = configStore.load()
                                    val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)
                                        ?.takeIf { it.isNotEmpty() }
                                    if (cfg != null && password != null) {
                                        SyncEngineFactory(
                                            this@MainActivity, database, http,
                                            DavConfig(cfg.baseUrl, cfg.username, password),
                                            backupKeep = settingsStore.backupKeep(),
                                        ).refreshRemoteCounts(System.currentTimeMillis())
                                    }
                                }
                            }
                        }
                        result
                    },
                )
            },
            // 待确认删除（v1.67）：列表与清理都碰磁盘与网络，明确切 IO；
            // 每次调用重建 service——进页读一次、清完再读一次，两次之间用户可能刚连上云盘
            newPendingController = { emulatorId ->
                PendingController(
                    loader = {
                        withContext(Dispatchers.IO) {
                            buildPendingService(database, http, configStore, credentials, settingsStore)
                                .load(emulatorId)
                        }
                    },
                    clearer = { entries ->
                        withContext(Dispatchers.IO) {
                            buildPendingService(database, http, configStore, credentials, settingsStore)
                                .clearAll(entries, System.currentTimeMillis())
                        }
                    },
                )
            },
            formatClock = { ts ->
                val age = System.currentTimeMillis() - ts
                val f = if (age in 0 until 86_400_000L) clockFmt else dateFmt
                synchronized(f) { f.format(Date(ts)) }
            },
            // 多版本列表用：同分钟两次上传靠秒区分
            formatClockSeconds = { ts ->
                val age = System.currentTimeMillis() - ts
                val f = if (age in 0 until 86_400_000L) secFmt else dateSecFmt
                synchronized(f) { f.format(Date(ts)) }
            },
            formatDateTime = { ts -> synchronized(fullFmt) { fullFmt.format(Date(ts)) } },
            deviceId = base.deviceId(),
            // 设备名（v0.3.39）：系统机型名是默认值；设置页自定义存 app_setting，两者都先归一
            deviceModelName = AndroidDeviceProfile.modelName(),
            loadDeviceName = {
                withContext(Dispatchers.IO) {
                    DeviceName.resolve(settingsStore.deviceName(), AndroidDeviceProfile.modelName())
                }
            },
            setDeviceName = { raw ->
                withContext(Dispatchers.IO) {
                    settingsStore.setDeviceName(raw)
                    // 回读生效值：清空/纯空白时这里会变回系统机型名，界面显示的就是真实生效的那个
                    DeviceName.resolve(settingsStore.deviceName(), AndroidDeviceProfile.modelName())
                }
            },
            // 改名成功后立即重发设备清单（v0.3.40）：用 buildFactory 与同步/恢复同一套参数（同一个生效名）。
            // 未连云盘时 buildFactory 返回 null → false；失败吞掉——名字已存本地，下次同步/恢复会再带
            publishDeviceManifest = {
                withContext(Dispatchers.IO) {
                    runCatching {
                        buildFactory(database, http, configStore, credentials, settingsStore)
                            ?.publishManifestNow() ?: false
                    }.getOrDefault(false)
                }
            },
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
        /** 实时进度（v0.3.48）；null = 不看（周期自动检查保持静默）。 */
        onProgress: (suspend (SyncProgress) -> Unit)? = null,
        /** 阶段边界取消信号（v0.3.49）；null = 不可取消（周期自动检查）。 */
        cancel: CancelSignal? = null,
    ): SyncOutcome {
        val cfg = configStore.load()
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)
        if (cfg == null) return SyncOutcome(ran = false, note = "请先连接云盘")
        if (password.isNullOrEmpty()) return SyncOutcome(ran = false, note = "密码已失效，请重新填写")

        val factory = SyncEngineFactory(
            this, database, http, DavConfig(cfg.baseUrl, cfg.username, password),
            backupKeep = settingsStore.backupKeep(),
            // 云端保留版本数（v1.49）：只在"这次真的传了东西"时用得上
            cloudKeep = settingsStore.cloudKeep(),
            // 设备名（v0.3.39）：与横幅同源（设置页自定义 → 否则 Build.MODEL），写进设备清单
            deviceName = DeviceName.resolve(settingsStore.deviceName(), AndroidDeviceProfile.modelName()),
        )
        val config = settingsStore.syncConfig(factory.deviceId())
        // 巡检顺带修目录健康（v1.23）：坏掉的根就地降级、回来的根重探恢复。
        // 复用同一个 scanService，探针写法（`activate` vs `updateProbe`）只有一处实现。
        val coordinator = factory.create({ config }, rootHealth = scanService)
            ?: return SyncOutcome(ran = false, note = "请先连接云盘")

        // 进度从引擎线程切回主线程再交给界面；周期检查不传回调 → 什么都不做
        val relay: suspend (SyncProgress) -> Unit = { p ->
            onProgress?.let { withContext(Dispatchers.Main) { it(p) } }
        }
        return toOutcome(coordinator.run(source, scope, cancel, relay))
    }

    /**
     * 换机下拉的服务实例（v1.19）。
     *
     * 每次进入恢复页新建：`SyncEngineFactory` 构造时就要 `DavConfig`（含密码），而密码在 Keystore
     * 里只能 suspend 读。恢复是低频操作，不为此把工厂改成可变状态。
     */

    /**
     * 按当前设置构造引擎工厂；云盘没连或密码失效时返回 null。
     *
     * 抽出来是为了让"同步"与"首次相遇"用**同一套参数**（备份份数、云端保留数）。
     * 各写一份的后果是：询问阶段看到的云端状态与真正同步时的不一致。
     */
    private suspend fun buildFactory(
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
    ): SyncEngineFactory? {
        val cfg = configStore.load() ?: return null
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)?.takeIf { it.isNotEmpty() }
            ?: return null
        return SyncEngineFactory(
            this, database, http, DavConfig(cfg.baseUrl, cfg.username, password),
            backupKeep = settingsStore.backupKeep(),
            cloudKeep = settingsStore.cloudKeep(),
            deviceName = DeviceName.resolve(settingsStore.deviceName(), AndroidDeviceProfile.modelName()),
        )
    }

    private suspend fun buildPullService(
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
    ): CloudPullService? = withContext(Dispatchers.IO) {
        val cfg = configStore.load() ?: return@withContext null
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)?.takeIf { it.isNotEmpty() }
            ?: return@withContext null
        SyncEngineFactory(
            this@MainActivity, database, http, DavConfig(cfg.baseUrl, cfg.username, password),
            // 恢复也是"覆盖本地"，份数与自动同步共用同一个设置（v1.40）
            backupKeep = settingsStore.backupKeep(),
            // 恢复完成也会发布本机清单（ManifestPublisher），名字要跟着带上
            deviceName = DeviceName.resolve(settingsStore.deviceName(), AndroidDeviceProfile.modelName()),
        ).createPullService()
    }

    /**
     * 待确认删除的服务实例（v1.67）。
     *
     * 与恢复页的区别：**云盘没配也要能建**——那一页要在离线时照样列出"本机记着哪些槽位、
     * 分别在哪个目录"，只是版本数给 -1、不给清理入口。所以这里的 `dav` 可能是 null。
     */
    private suspend fun buildPendingService(
        database: SaveSyncDb,
        http: HttpClient,
        configStore: SqlDelightCloudConfigStore,
        credentials: AndroidCredentialStore,
        settingsStore: SqlDelightSettingsStore,
    ): PendingService = withContext(Dispatchers.IO) {
        val cfg = configStore.load()
        val password = credentials.load(CredentialStore.KEY_WEBDAV_PASSWORD)?.takeIf { it.isNotEmpty() }
        val dav = if (cfg != null && password != null) {
            DavConfig(cfg.baseUrl, cfg.username, password)
        } else {
            null
        }
        SyncEngineFactory(
            this@MainActivity, database, http, dav,
            backupKeep = settingsStore.backupKeep(),
            cloudKeep = settingsStore.cloudKeep(),
        ).createPendingService()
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
            quarantined = c?.quarantined ?: 0,
            converged = c?.converged ?: 0,
            uncheckedRoots = r.uncheckedRoots,
            uncheckedReason = r.uncheckedReason,
            note = r.note,
            errorMessage = c?.errorMessage,
            cancelled = r.cancelled,
        )
    }

    /**
     * 列出能打开这个备份目录的应用（v1.43，v1.44 起纯通用查询）。
     *
     * 安卓没有"打开某个目录"的标准 Intent：`ACTION_VIEW` + 目录 MIME 谁都能声明接收，
     * 但收到之后干什么各家自便——有的定点到位，有的只认 `content://` 目录 URI，
     * 有的纯粹是"能收文件夹"就顺手注册了。硬替用户挑一个然后声称"已打开"，
     * 就是这个项目一直在防的那种假话，所以**把系统查出来的候选摆出来让人自己选**。
     *
     * 这里**不维护任何包名白名单**：白名单得跟着每台手机、每个应用版本手工改，
     * 改不动的那天它就成了假话的来源。查询到谁就是谁，打开后停在哪由那个应用决定，
     * 界面也照实这么说。
     */
    private fun listFolderApps(row: BackupRow): FolderApps {
        if (row.place == BackupPlace.APP_PRIVATE) return FolderApps(blocked = FolderBlock.PRIVATE)
        if (!File(row.path).isDirectory) return FolderApps(blocked = FolderBlock.MISSING)

        // 一个应用只留一条：ES 声明了两个 Activity（文件浏览 / 传输站），
        // 全列出来会变成同名两条，看着像 bug。先到先得——`file://` 那条排在前面，
        // 通常才是能定点到位的那条。
        val collected = ArrayList<FolderApp>()
        for ((intent, kind) in folderQueryIntents(row.path)) {
            val resolved = runCatching { packageManager.queryIntentActivities(intent, 0) }
                .getOrDefault(emptyList())
            for (info in resolved) {
                val pkg = info.activityInfo.packageName
                if (pkg == packageName) continue // 自己
                collected += FolderApp(
                    // 用**应用名**而不是 activity 的 label：网盘类应用的 activity label 常写成
                    // "保存到夸克网盘""使用百度网盘在线查看"这种动作文案，和"文件"摆在一起时，
                    // 用户会以为清单里混了两类东西
                    label = appLabel(pkg),
                    packageName = pkg,
                    activityName = info.activityInfo.name,
                    kind = kind,
                    icon = runCatching {
                        info.loadIcon(packageManager).toBitmap(96, 96).asImageBitmap()
                    }.getOrNull(),
                )
            }
        }
        return FolderApps(apps = dedupeFolderApps(collected).sortedBy { it.label })
    }

    /**
     * 两种能"打开目录"的写法，各自带上它的 URI 类型。
     *
     * 为什么两种都要查：ES 只认 `file://`（给 `content://` 会停在"本地"根目录，v1.40 实测），
     * 系统文件浏览器只认 `content://…/document/…` 目录 URI。只查一种就会漏掉另一半。
     */
    private fun folderQueryIntents(path: String): List<Pair<Intent, FolderUriKind>> = buildList {
        add(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file://$path"), "resource/folder")
                to FolderUriKind.FILE,
        )
        documentUriFor(path)?.let { doc ->
            add(
                Intent(Intent.ACTION_VIEW).setDataAndType(doc, "vnd.android.document/directory")
                    to FolderUriKind.DOCUMENT,
            )
        }
    }

    /**
     * 用用户选中的那个应用打开目录。
     *
     * `file://` 外发在 targetSdk ≥ 24 时会被 `StrictMode` 拦下，见 [startIgnoringFileUriPolicy]；
     * `content://` 不受这个限制。
     */
    private fun openFolderWith(row: BackupRow, app: FolderApp): OpenFolderResult {
        val uri = when (app.kind) {
            FolderUriKind.FILE -> Uri.parse("file://${row.path}")
            FolderUriKind.DOCUMENT -> documentUriFor(row.path) ?: return OpenFolderResult.FAILED
        }
        val mime = when (app.kind) {
            FolderUriKind.FILE -> "resource/folder"
            FolderUriKind.DOCUMENT -> "vnd.android.document/directory"
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setClassName(app.packageName, app.activityName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = when (app.kind) {
            FolderUriKind.FILE -> startIgnoringFileUriPolicy(intent)
            FolderUriKind.DOCUMENT -> runCatching { startActivity(intent) }.isSuccess
        }
        return if (ok) OpenFolderResult.OPENED else OpenFolderResult.FAILED
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /**
     * 「从应用列表选名称」的候选（v1.66）。
     *
     * 三条过滤，各自解决一件事：
     * 1. **只取有启动图标的**（`ACTION_MAIN` + `CATEGORY_LAUNCHER`）：装了但没有入口的组件、
     *    后台服务、输入法等，用户从来没把它当"一个应用"看过，列出来只会让他怀疑列表是乱的。
     * 2. **跳过自己**：拿自己的名字给一个存档目录起名，没有任何意义。
     * 3. **跳过系统内置**（`FLAG_SYSTEM`）：这是用户明确要求的。副作用是某些 ROM 把第三方
     *    预装标成了系统应用、这里会漏掉——所以界面上留着手输，不是"只能选"。
     *
     * 同一个包只留一条：一个应用声明多个 launcher Activity 时（如浏览器的主入口/无痕入口），
     * 不去重会出现同名两行，看着像 bug。
     */
    private fun launchableThirdPartyApps(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { packageManager.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
        val seen = HashSet<String>()
        val out = ArrayList<InstalledApp>()
        for (info in resolved) {
            val pkg = info.activityInfo.packageName
            if (pkg == packageName) continue
            if (!seen.add(pkg)) continue
            val isSystem = runCatching {
                (info.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            }.getOrDefault(false)
            if (isSystem) continue
            out += InstalledApp(label = appLabel(pkg), packageName = pkg)
        }
        return out
    }

    /**
     * 发一个带 `file://` 的 Intent，绕过 `FileUriExposedException`。
     *
     * targetSdk ≥ 24 时，把 `file://` 交给别的应用会在 `startActivity` 里抛这个异常。
     * 拦人的是 `StrictMode` 的 `VmPolicy`，而 `VmPolicy.Builder` 没有"只关这一项"的开关，
     * 只能整体换成空策略。所以这里**只在这一瞬间**换、发完立刻换回去（检查是同步做的，
     * 换回来不会让已经发出去的 Intent 失效）——本应用其他地方从不外发 `file://`，
     * 全仓只有这一处，不存在被连带放行的风险。
     */
    private fun startIgnoringFileUriPolicy(intent: Intent): Boolean {
        val saved = StrictMode.getVmPolicy()
        return try {
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
            runCatching { startActivity(intent) }.isSuccess
        } finally {
            StrictMode.setVmPolicy(saved)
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

    /** 设置页「本机」显示的版本号：从包管理器读，读不到就留空（界面显示 "—"，不编一个）。 */
    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun hasStoragePermission(): Boolean =
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private companion object {
        /** OPPO/ColorOS 私有运行时权限，只在 OPPO 系机型上存在（见 [requestInstalledAppsIfNeeded]）。 */
        const val INSTALLED_APPS_PERM = "com.android.permission.GET_INSTALLED_APPS"
    }
}
