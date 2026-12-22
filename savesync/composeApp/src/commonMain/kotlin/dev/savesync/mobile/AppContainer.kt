package dev.savesync.mobile

import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.net.DavConfig
import dev.savesync.mobile.net.DavPreflight
import dev.savesync.mobile.net.PreflightReport
import dev.savesync.mobile.spi.CredentialStore
import dev.savesync.mobile.sync.BackupRestoreResult
import dev.savesync.mobile.sync.BackupRow
import dev.savesync.mobile.sync.BackupUsage
import dev.savesync.mobile.sync.BackupFile
import dev.savesync.mobile.sync.RestoreRefusal
import dev.savesync.mobile.ui.CloudConfigController
import dev.savesync.mobile.ui.FolderApp
import dev.savesync.mobile.ui.FolderApps
import dev.savesync.mobile.ui.FolderBlock
import dev.savesync.mobile.ui.OpenFolderResult
import dev.savesync.mobile.ui.HomeData
import dev.savesync.mobile.ui.PendingController
import dev.savesync.mobile.ui.RestoreController
import dev.savesync.mobile.ui.ScanController
import dev.savesync.mobile.ui.SyncOutcome
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullProgress
import dev.savesync.mobile.sync.RevalidateReport
import dev.savesync.mobile.sync.CancelSignal
import dev.savesync.mobile.sync.SyncProgress

/**
 * 应用层依赖容器（轻量手动 DI，不引 Koin）。
 *
 * 平台相关实现（HttpClient 引擎、Keystore、SQLDelight）在 androidMain 组装后传进来，
 * commonMain 只认端口与纯逻辑。这样 App / 配置页 / 扫描页 / 主页可以在 JVM 单测里
 * 用假依赖驱动。
 */
class AppContainer(
    val credentialStore: CredentialStore,
    val loadConfig: suspend () -> CloudConfig?,
    val saveConfig: suspend (CloudConfig, String) -> Boolean,
    val nowMillis: () -> Long = { 0L },
    /** 预检工厂：每次测试新建 DavPreflight（它的能力探测结果是一次性的）。 */
    val probe: (DavConfig) -> suspend () -> PreflightReport,

    // ── M3：让主页真正可用 ──────────────────────────────────────────────────
    /** 主页快照（root_binding + sync_state + adapter.identify 的投影）。 */
    val loadHome: suspend () -> HomeData = { HomeData() },
    /** 每次进扫描页新建一个（扫描结果是一次性的，不该跨页复用状态）。 */
    val newScanController: () -> ScanController = {
        ScanController(
            scanner = { dev.savesync.mobile.sync.ScanReport(emptyList(), 0) },
            confirmer = { dev.savesync.mobile.sync.ConfirmOutcome() },
        )
    },
    val setAutoSync: suspend (Boolean) -> Unit = {},
    /** 设置页：检查周期（只有 关/5/10/30/60 合法，store 内部会归一）。 */
    val setPeriodMinutes: suspend (Int) -> Unit = {},
    /** 设置页：单个模拟器的自动同步开关（故障隔离用，默认全开）。 */
    val setEmulatorEnabled: suspend (String, Boolean) -> Unit = { _, _ -> },

    // ── v1.40：备份份数 / 占用 / 可见位置 ────────────────────────────────────
    /** 每个槽位保留几份覆盖前备份（1/2/3/5/10，没有 0）。 */
    val setBackupKeep: suspend (Int) -> Unit = {},
    /** 云端每个槽位保留几个版本（v1.49）；与本地份数分开存，用户可能想给不同的数。 */
    val loadCloudKeep: suspend () -> Int = { dev.savesync.mobile.sync.SettingsStore.DEFAULT_CLOUD_KEEP },
    val setCloudKeep: suspend (Int) -> Unit = {},
    /**
     * 走盘统计备份占用。进设置页时调一次，改完份数再调一次——
     * 界面上的字节数只能是刚量出来的，不能拿上次的数字顶着。
     *
     * 参数是"每量完一个根就回调一次"（v1.56）：整目录备份的一份就是整棵目录的副本，
     * 几万个小文件要好几秒。按根往外报，界面就能先看到已经量完的那几行，
     * 而不是盯着"统计中…"等到底。
     */
    val loadBackupUsage: suspend (suspend (BackupUsage) -> Unit) -> BackupUsage = { BackupUsage() },
    /**
     * 列出"能打开这个备份目录"的应用（v1.43）。
     *
     * 不再由应用替用户挑一个：安卓没有"打开目录"的标准 Intent，各文件管理器
     * 的响应千奇百怪，谁真的停到目录上只有点开才知道。把候选摆出来让人自己选，
     * 比应用猜一个然后说"已打开"诚实。
     */
    val listFolderApps: suspend (BackupRow) -> FolderApps = { FolderApps(blocked = FolderBlock.NONE) },
    /**
     * 用用户选中的那个应用打开备份目录。结果按 [OpenFolderResult] 分类，
     * 因为"没打开"有好几种原因，混成一句"失败"用户没法排查。
     */
    val openFolderWith: suspend (BackupRow, FolderApp) -> OpenFolderResult = { _, _ -> OpenFolderResult.NO_APP },
    /**
     * 用某一份本地备份覆盖当前存档（v1.44）。
     *
     * 覆盖前会先把当前存档再备份一份；备份失败就中止，目标一个字节不动。
     * 结果按 [BackupRestoreResult] 分类——"模拟器还开着"和"写了一半"要分开说。
     */
    val restoreLocalBackup: suspend (BackupRow, BackupFile) -> BackupRestoreResult = { _, _ ->
        BackupRestoreResult.Refused(RestoreRefusal.NO_BINDING)
    },
    /**
     * 主页「移除」（v1.37）：撤掉这个模拟器在本机的全部绑定。
     *
     * 只撤绑定：本地存档文件不删、云端版本不删。移除后主页不再出现这张卡片，
     * 自定义目录的名字也随之释放（名字的唯一性来自 ACTIVE 行）。
     */
    val removeEmulator: suspend (String) -> Unit = {},
    /** 设置页「本机」里的版本号；空串 = 未注入，界面显示 "—" 而不是编一个。 */
    val appVersion: String = "",
    /**
     * 手动同步（T4a/T4b）。未连云盘时返回 `ran=false`。
     *
     * 第二参是实时进度回调（v0.3.48，数量口径见 `SyncProgress`）：默认空实现 = 不看进度。
     * 第三参是阶段边界取消信号（v0.3.49）：默认 null = 不可取消（周期检查/单测）。
     */
    val runSync: suspend (SyncScope, suspend (SyncProgress) -> Unit, CancelSignal?) -> SyncOutcome =
        { _, _, _ -> SyncOutcome(ran = false, note = "尚未连接云盘") },
    /**
     * T2 周期检查（v1.23）。
     *
     * 与 [runSync] 分开是因为语义不同：周期检查**不跳结果页、不设 `syncing` 转圈**——
     * 它在用户看主页时悄悄跑，结果只通过节奏带与行状态体现（A 路线"自动知情"）。
     * 由 [dev.savesync.mobile.ui.PeriodicSchedule] 算出的时刻驱动。
     */
    val runPeriodicCheck: suspend () -> Unit = {},
    /** 换机恢复页：每次进入新建（云端清单是一次性的快照）。 */
    val newRestoreController: () -> RestoreController = {
        RestoreController(
            planner = { Result.failure(IllegalStateException("尚未连接云盘")) },
            puller = { _, _, _, _ -> PullOutcome() },
            deleter = null,
        )
    },
    /**
     * 待确认删除页（v1.67）：参数是那一行的 `emulatorId`，进页只看这个模拟器。
     *
     * 每次进入新建：列表来自事实表 + 云端版本数，"进来时读一次"才是准的；
     * 缓存一份到下次再进，会看见已经处理过的条目。
     */
    val newPendingController: (String?) -> PendingController = { _ ->
        PendingController(
            loader = { dev.savesync.mobile.sync.PendingReport() },
            clearer = { _ -> },
        )
    },
    /**
     * 首次相遇（v1.69）：同步之前先问一次"云端有历史、本机也不同"的槽位。
     *
     * 默认实现返回空报告 = 不问。生产侧在 `MainActivity` 接真实现；单测/预览不需要它时
     * 不会有任何额外的网络或磁盘动作。
     */
    val checkFirstMeet: suspend (String?) -> dev.savesync.mobile.sync.FirstMeetReport = {
        dev.savesync.mobile.sync.FirstMeetReport()
    },
    /**
     * 首次相遇选「用云端的」：只拉这几个槽位的最新版，返回拉取结果（失败要能说出来）。
     *
     * 第二参是实时恢复进度（v0.3.48），与恢复页同一条 `CloudPullService.pull` 回调。
     */
    val pullFirstMeet: suspend (List<dev.savesync.mobile.sync.FirstMeetItem>, suspend (PullProgress) -> Unit) -> PullOutcome =
        { _, _ -> PullOutcome() },
    /** 平台本地时间格式化（HH:mm / MM/dd HH:mm），commonMain 不做时区运算。 */
    val formatClock: (Long) -> String = { "" },
    /**
     * 带秒的本地时间（`HH:mm:ss` / `MM/dd HH:mm:ss`，v1.68）。
     *
     * 只给"同一存档有多份云端版本"的列表用：两次上传常常落在同一分钟里，
     * 短格式两行一模一样，用户没法判断哪一份更新。默认空串 = 未注入，
     * 界面会退回 [formatClock]。
     */
    val formatClockSeconds: (Long) -> String = { "" },
    /**
     * 平台本地时间，带年（`yyyy-MM-dd HH:mm`）。备份明细用：备份可能是一年前的，
     * 只显示 `MM/dd HH:mm` 会让人以为上周才覆盖过。
     */
    val formatDateTime: (Long) -> String = { "" },
    /**
     * 本地日历日序号（同一本地日相同，后一天更大）。
     *
     * 只用来判"今天/昨天"：`now - at < 24h` 不等于同一天——昨晚 22:17 的存档在第二天 13:22
     * 只隔 15 小时，真机上就被写成了"今天 22:17"。默认按 UTC 日切，仅作降级；
     * 生产由 androidMain 用 Calendar 注入。
     */
    val localDayIndex: (Long) -> Long = { it / 86_400_000L },
    /**
     * 本机完整 deviceId（`d`+8 hex，持久化于 app_setting）。UI 用它显示"本机 ID"，
     * 并在恢复页把本机上传的版本标出来。空串 = 未注入（单测/降级），界面不显示标记。
     */
    val deviceId: String = "",
    /**
     * 本机生效设备名（v0.3.39）：设置页自定义名（若有），否则系统机型名；已归一。
     * 用于恢复页顶部横幅，与写进设备清单的 `name` 同一个来源。空串 = 未注入（单测/降级），横幅用旧文案。
     */
    val deviceName: String = "",
    /** 系统机型名（`Build.MODEL`，已归一）；设置页提示「清空恢复默认」时显示它。 */
    val deviceModelName: String = "",
    /** 进设置页 / 启动时读一次生效设备名（要查 `app_setting`，所以是 suspend）。 */
    val loadDeviceName: suspend () -> String = { deviceName },
    /**
     * 设置页改设备名：传空串/纯空白 = 恢复系统机型名；返回改动后的**生效名**（已归一）。
     * 写库失败时抛异常，调用方据此不改界面。
     */
    val setDeviceName: suspend (String) -> String = { dev.savesync.mobile.domain.DeviceName.normalize(it) },
    /**
     * 改完设备名后立即重发本机设备清单（v0.3.40）：别的设备下次进恢复页就能看到新名字，
     * 不用等本机下一次同步。后台调用，不阻塞保存、不弹提示；未连云端 / 后端不支持 /
     * 发布失败一律返回 false（名字已存本地，下次同步或恢复会再带上）。
     */
    val publishDeviceManifest: suspend () -> Boolean = { false },

    // ── M5 收口（v1.21）：已确认的绑定也要重验 ──────────────────────────────
    /**
     * 启动时把 `ACTIVE` 绑定重探一遍，不可用的就地降级。
     *
     * 必须与 [loadHome] 分开：`loadHome` 每次刷新都跑（含回到前台），
     * 重验要写探针文件，不能每刷一次就写一遍用户存储。
     */
    val revalidateBindings: suspend () -> RevalidateReport = { RevalidateReport() },
) {
    fun newCloudConfigController(onSaved: (CloudConfig) -> Unit) = CloudConfigController(
        probe = { cfg -> probe(cfg)() },
        save = saveConfig,
        loadConfig = loadConfig,
        loadPassword = { credentialStore.load(CredentialStore.KEY_WEBDAV_PASSWORD) ?: "" },
        nowMillis = nowMillis,
        onSaved = onSaved,
    )
}
