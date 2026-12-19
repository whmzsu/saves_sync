package dev.savesync.mobile.data

import android.content.Context
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.emulator.DrasticAdapter
import dev.savesync.mobile.emulator.DuckStationAdapter
import dev.savesync.mobile.emulator.MelonDsAdapter
import dev.savesync.mobile.emulator.PpssppAdapter
import dev.savesync.mobile.emulator.Ps2Adapter
import dev.savesync.mobile.emulator.RetroArchAdapter
import dev.savesync.mobile.emulator.ThreeDsAdapter
import dev.savesync.mobile.emulator.WholeDirAdapter
import dev.savesync.mobile.emulator.Vita3KAdapter
import dev.savesync.mobile.fs.AndroidFileOps
import dev.savesync.mobile.fs.SaveBackup
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.WebDavBackend
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.spi.RemoteEnumerator
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.BindingRootResolver
import dev.savesync.mobile.sync.Clock
import dev.savesync.mobile.sync.CloudPullService
import dev.savesync.mobile.sync.FirstMeetService
import dev.savesync.mobile.sync.CloudVersionCounter
import dev.savesync.mobile.sync.CustomRootType
import dev.savesync.mobile.sync.DavRemoteReconciler
import dev.savesync.mobile.sync.FileLocalScanner
import dev.savesync.mobile.sync.ManifestPublisher
import dev.savesync.mobile.sync.PendingEntry
import dev.savesync.mobile.sync.PendingService
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.sync.SyncTrigger
import dev.savesync.mobile.sync.VersionRetention
import io.ktor.client.HttpClient

/**
 * M2 真实现的**唯一装配点**：把扫描 / 对账 / 解析 / 落库 / 传输拼成一个 [SyncCoordinator]。
 *
 * 之所以集中在一处：协调器依赖 7 个端口，散落装配必然出现"自检用一套、UI 用另一套"，
 * 最后自检全绿而线上行为不同。这里在 androidMain，因为要碰 `Context` / `HttpClient` /
 * `SQLDelight`；`commonMain` 那边仍是纯端口。
 */
class SyncEngineFactory(
    private val context: Context,
    private val db: SaveSyncDb,
    private val http: HttpClient,
    /** WebDAV 连接（来自云盘配置页保存的地址/账号/密码）。未配置时为 null。 */
    private val dav: DavConfig?,
    private val deviceId: String = DeviceId.getOrCreate(db.appSettingQueries),
    private val clock: Clock = AndroidClock(),
    /** 每个槽位保留几份覆盖前备份（v1.40，来自设置页）。默认 3 = 老行为。 */
    private val backupKeep: Int = SaveBackup.KEEP,
    /** 云端每个槽位保留几个版本（v1.49，来自设置页）。默认 30。 */
    private val cloudKeep: Int = VersionRetention.DEFAULT_KEEP,
    /**
     * 设备名（v0.3.39）：写进设备清单的 `name` 行。空串 = 不写（老行为）。
     * 由调用方用 `DeviceName.resolve(设置页自定义, Build.MODEL)` 算出，与横幅同一个来源。
     */
    private val deviceName: String = "",
) {

    private val fs = AndroidFileOps()
    private val inventory = AndroidPackageInventory(context)
    private val reboot = SharedPrefsRebootDetector(db.appSettingQueries)
    /**
     * 离线游戏名库（v1.82）：进程级缓存（[AndroidGameNames]），首次真正用到才读盘解析，
     * 不再随每个工厂实例构造都重读 4.8MB；恢复页与待确认页共用同一判据。
     */
    private val gameNames by lazy { AndroidGameNames.load(context) }

    /** 加新模拟器只需 `adapters += XxxAdapter(...)`。 */
    private val adapters: List<EmulatorAdapter> = listOf(
        PpssppAdapter(fs, inventory),
        RetroArchAdapter(fs, inventory),
        // NDS（v1.58）：备份/即时两个子目录同根，骨架强；路径有三种说法，靠多候选探测
        DrasticAdapter(fs, inventory),
        // NDS（v1.60）：melonDS 的根就是 ROM 目录本身（.sav/.mlN 与 ROM 混放），
        // 只认"同名 ROM + .sav"配对；写回有扩展名白名单，绝不动 ROM
        MelonDsAdapter(fs, inventory),
        // 3DS（v1.78）：根 = <user folder>/sdmc/Nintendo 3DS/<id0>/<id1>，槽位 = 整个游戏目录。
        // 不新增 SlotKind、不改上传/下载/核对链——形态刚落在既有 DIRECTORY 能力里
        ThreeDsAdapter(fs, inventory),
        // PS2（v1.79）：只认 ARMSX2——它的「应用数据文件夹」存的是真实 POSIX 路径，
        // 记忆卡与即时存档是它下面的 memcards/ 与 sstates/ 两个平铺目录。
        // NetherSX2/AetherSX2 的存档固定写 Android/data，读不到，不给它们留位置
        Ps2Adapter(fs, inventory),
        // PS1（v1.80）：DuckStation 的 Android 版用户目录固定 /storage/emulated/0/duckstation，
        // 记忆卡（memcards/*.mcd）与即时存档（savestates/*.sav）都是单文件槽位
        DuckStationAdapter(fs, inventory),
        // PS Vita（v1.81）：Vita3K 首启向导可把数据目录选到共享存储，
        // 存档在 <数据目录>/ux0/user/00/savedata/<TITLE_ID>/，一个游戏一个整目录槽位（只认用户 00）
        Vita3KAdapter(fs, inventory),
        // 自定义目录（v1.35）：不参与扫描，只由用户手动添加；一个目录一个 emulatorId
        WholeDirAdapter(fs),
    )

    private val registry = object : AdapterRegistry {
        /**
         * 自定义目录的 `emulatorId` 是 `custom:<名字>`（用户随时会新增），不可能逐个注册，
         * 所以按前缀认领到同一个适配器。其余仍走 id 精确匹配。
         */
        override fun byEmulatorId(id: String): EmulatorAdapter? =
            adapters.firstOrNull { it.id == id }
                ?: adapters.firstOrNull { it.id == WholeDirAdapter.ID && WholeDirAdapter.isCustomEmulatorId(id) }

        override fun all(): List<EmulatorAdapter> = adapters

        /**
         * 手动指定目录（v1.24）。rootKey 必须与 `locate()` 产出一致，
         * 否则自定义路径会和扫描出来的那条并存成两个 ACTIVE 根，同一份存档被同步两遍。
         */
        override fun customRootType(adapterId: String): CustomRootType? = when (adapterId) {
            PpssppAdapter.ID -> CustomRootType(
                adapterId = PpssppAdapter.ID,
                label = "PPSSPP",
                rootKey = PpssppAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/PSP",
            )
            RetroArchAdapter.ID -> CustomRootType(
                adapterId = RetroArchAdapter.ID,
                label = "RetroArch",
                rootKey = RetroArchAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/RetroArch/saves",
            )
            // 整目录（v1.35）：rootKey 由路径派生，这里给的是"模板"，真正的值在
            // ScanService.probeCustomRoot 里用 WholeDirAdapter.rootKeyOf(path) 覆盖
            WholeDirAdapter.ID -> CustomRootType(
                adapterId = WholeDirAdapter.ID,
                label = "整个目录",
                rootKey = "dir",
                pathHint = "/storage/emulated/0/…",
            )
            // NDS 两家（v1.60 补齐）：DraStic 可能有 SD 卡/改名目录，melonDS 的 ROM 目录
            // 更没约定（用户自己用文件选择器挑的），自动探测常常一个都不中——
            // 没有"手动指定"这条路，用户就只能干看着扫描页说"没找到"
            DrasticAdapter.ID -> CustomRootType(
                adapterId = DrasticAdapter.ID,
                label = "DraStic",
                rootKey = DrasticAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/DraStic",
            )
            MelonDsAdapter.ID -> CustomRootType(
                adapterId = MelonDsAdapter.ID,
                label = "melonDS（ROM 旁 / 独立存档目录）",
                rootKey = MelonDsAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/Roms/NDS 或 /storage/emulated/0/MelonDS_Saves",
                // v1.89：两种配置各自填哪个目录，选目录前就得说清（只写类型名和占位符不够）
                explain = "melonDS 有两种存档位置，按它在设置里的样子选目录：\n" +
                    "· 开着「Save next to ROM file」（默认）→ 填 ROM 所在目录：只认同名的 .sav / .ml0-.ml8；\n" +
                    "· 关掉这个开关、且存档目录（sram_dir）指到共享存储里的某个目录 → " +
                    "填那个存档目录：里面没有 ROM，收全部 .sav / .ml0-.ml8。\n" +
                    "不用先选模式：SaveSync 按目录里有没有 ROM 自动判断，检查结果里会写明按哪种识别。",
            )
            // 3DS（v1.78）：用户填 user folder 或 id 目录都行，
            // 适配器会归一（见 ThreeDsAdapter.normalizeRootPath），rootKey 与 locate 一致
            ThreeDsAdapter.ID -> CustomRootType(
                adapterId = ThreeDsAdapter.ID,
                label = "3DS",
                rootKey = ThreeDsAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/Azahar",
            )
            // PS2（v1.79）：填「应用数据文件夹」那一层，指到 memcards/ 或 sstates/ 里
            // 也会被适配器上跳回来（见 Ps2Adapter.normalizeRootPath）
            Ps2Adapter.ID -> CustomRootType(
                adapterId = Ps2Adapter.ID,
                label = "PS2（ARMSX2）",
                rootKey = Ps2Adapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/ARMSX2",
            )
            // DuckStation（v1.80）：填用户目录那一层，指到 memcards/ 或 savestates/ 里
            // 也会被适配器上跳回来（见 DuckStationAdapter.normalizeRootPath）
            DuckStationAdapter.ID -> CustomRootType(
                adapterId = DuckStationAdapter.ID,
                label = "PS1（DuckStation）",
                rootKey = DuckStationAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/duckstation",
            )
            // Vita3K（v1.81）：填首启向导里选的数据目录（更深的层也会被适配器归一，
            // 见 Vita3KAdapter.normalizeRootPath），rootKey 与 locate 一致
            Vita3KAdapter.ID -> CustomRootType(
                adapterId = Vita3KAdapter.ID,
                label = "PS Vita（Vita3K）",
                rootKey = Vita3KAdapter.ROOT_KEY,
                pathHint = "/storage/emulated/0/Vita3K",
            )
            else -> null
        }
    }

    private val snapshots = SqlDelightLocalSnapshotStore(db)
    private val versions = SqlDelightSaveVersionStore(db)
    private val bindingStore = SqlDelightRootBindingStore(db)
    private val stateStore = SqlDelightSyncStateStore(db)

    /** 未配置云盘时返回 null——扫描照跑（本地巡检不需要云），对账不跑。 */
    private val backend: WebDavBackend? = dav?.let {
        // v1.45：即时存档上传时带架构/系统标签，profile 是唯一来源
        WebDavBackend(http, it, deviceId, fs, AndroidDeviceProfile.current()) { clock.nowMillis() }
    }

    /**
     * 删掉一个云端版本之后**立刻重数一遍**（v1.76）。
     *
     * 主页那条「N 个存档在云端有两份不同内容」读的是缓存（`CloudConfig.conflictSlots`）。
     * 缓存只在**同步链**里刷新（云端动过 / 超过 6 小时），而删除发生在**恢复链**——
     * 那条路不走 `SyncCoordinator`。不在这里补一次，用户删完回主页会看到一条
     * "点进去什么都没有"的提示：即便标着「上次同步时数的」，那也是在把人往空处引。
     *
     * 失败一律吞掉并返回 `false`：删除本身已经成功，这个数只是主页上的一行字，
     * 不能因此把删除报成失败。
     */
    suspend fun refreshRemoteCounts(now: Long): Boolean {
        val b = backend ?: return false
        return runCatching {
            AndroidRemoteCounts(b, SqlDelightCloudConfigStore(db.appSettingQueries)).refresh(now)
        }.getOrDefault(false)
    }

    /**
     * 改完设备名立即重发本机设备清单（v0.3.40）：不等下一次同步/恢复。
     *
     * 未连云端或后端不支持枚举时返回 false（不是错误）；发布失败也返回 false、不抛
     * ——名字已经存在本地，下次同步/恢复带的清单会再写上。
     */
    suspend fun publishManifestNow(): Boolean {
        val b = backend ?: return false
        return ManifestPublisher.republish(versions, b as? RemoteEnumerator, deviceId, deviceName)
    }

    fun create(
        configProvider: () -> dev.savesync.mobile.domain.SyncConfig,
        /** 巡检顺带修目录健康（v1.23）：由 `ScanService` 提供，不传则不同步期维护。 */
        rootHealth: dev.savesync.mobile.sync.RootHealthKeeper? = null,
    ): SyncCoordinator? {
        val b = backend ?: return null
        val reconciler = DavRemoteReconciler(
            adapters = registry,
            backend = b,
            fs = fs,
            snapshots = snapshots,
            versions = versions,
            clock = clock,
            deviceId = deviceId,
            tempDir = context.cacheDir.absolutePath + "/savesync-dl",
            manifest = ManifestPublisher(versions, b as? RemoteEnumerator, deviceId, deviceName),
            // 整目录自定义根的备份落点（v1.38）：必须在被同步目录之外，
            // 也不能用 cacheDir——系统随时会清，备份等于没备
            backupDir = context.filesDir.absolutePath + "/savesync-backup",
            backupKeep = backupKeep,
            cloudKeep = cloudKeep,
        )
        return SyncCoordinator(
            trigger = SyncTrigger(),
            stateStore = stateStore,
            resolver = BindingRootResolver(bindingStore),
            localScanner = FileLocalScanner(registry, fs, snapshots, versions, clock),
            reconciler = reconciler,
            clock = clock,
            reboot = reboot,
            configProvider = configProvider,
            rootHealth = rootHealth,
            // 云端存档数回写（v1.56）：整树计数 + 写回 app_setting，两件都是平台侧的事
            remoteCounts = AndroidRemoteCounts(b, SqlDelightCloudConfigStore(db.appSettingQueries)),
            // 回收站清扫（v1.57）：`_trash/` 里归档满 90 天的条目，一天最多扫一次
            trashSweeper = AndroidTrashSweeper(b, SqlDelightCloudConfigStore(db.appSettingQueries)),
        )
    }

    /**
     * 换机下拉（v1.19）。后端不支持枚举（`RemoteEnumerator`）时返回 null——
     * 那不是错误，只是这个后端只能做本地驱动的同步。
     */
    fun createPullService(): CloudPullService? {
        val b = backend ?: return null
        val enumerator = b as? RemoteEnumerator ?: return null
        return CloudPullService(
            backend = b,
            enumerator = enumerator,
            adapters = registry,
            bindings = bindingStore,
            snapshots = snapshots,
            versions = versions,
            fs = fs,
            clock = clock,
            tempDir = context.cacheDir.absolutePath + "/savesync-pull",
            manifest = ManifestPublisher(versions, enumerator, deviceId, deviceName),
            backupDir = context.filesDir.absolutePath + "/savesync-backup",
            backupKeep = backupKeep,
            // v1.45：恢复页默认只列与本机同架构/同系统的即时存档版本
            profile = AndroidDeviceProfile.current(),
            // v1.82：离线游戏名库（与待确认页共用同一实例）
            gameNames = gameNames,
        )
    }

    /**
     * 首次相遇（v1.69）。云盘没连时也返回实例：查不出云端版本的那些槽位会记进
     * `unknown`，界面据此不问——不能因为断了网就说"云端没有历史"。
     */
    fun createFirstMeetService(): FirstMeetService = FirstMeetService(
        bindings = bindingStore,
        adapters = registry,
        versions = versions,
        // 识别阶段不算 checksum（适配器为快），这里要自己算一次才能比"内容一样不一样"
        fs = fs,
        cloud = { gameId, slotPath ->
            backend?.list(gameId, slotPath) ?: Result.failure(IllegalStateException("未连接云盘"))
        },
    )

    fun deviceId(): String = deviceId
    fun fileOps() = fs
    fun adapterRegistry() = registry
    fun snapshots() = snapshots
    fun versions() = versions
    fun bindingStore() = bindingStore
    fun stateStore() = stateStore

    /**
     * 待确认删除（v1.67）。云盘没连时照样返回实例：页面要能列出"有哪些、在哪个目录"，
     * 只是版本数全是 -1，界面据此不给清理入口（见 `PendingEntry.cloudVersions`）。
     */
    fun createPendingService(): PendingService {
        val b = backend
        return PendingService(
            bindings = bindingStore,
            snapshots = snapshots,
            versions = versions,
            stateStore = stateStore,
            fs = fs,
            // 与对账同一口径：适配器认得出来的才算"还在"，不是"文件在不在"
            currentKeys = { binding ->
                registry.byEmulatorId(binding.emulatorId)
                    ?.identify(binding).orEmpty()
                    .map { PendingEntry.keyOf(it.game.gameId, it.relativePath) }
                    .toSet()
            },
            cloud = b?.let { backend ->
                CloudVersionCounter { gameId, slotPath ->
                    backend.list(gameId, slotPath).map { it.size }
                }
            },
            // v1.82：与恢复页共用同一份名称库判据
            gameNames = gameNames,
        )
    }
}
