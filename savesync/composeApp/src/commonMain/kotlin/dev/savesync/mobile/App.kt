package dev.savesync.mobile

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.sync.BackupRestoreResult
import dev.savesync.mobile.sync.CancelSignal
import dev.savesync.mobile.sync.BackupRow
import dev.savesync.mobile.sync.BackupUsage
import dev.savesync.mobile.sync.FirstMeetItem
import dev.savesync.mobile.sync.FirstMeetReport
import dev.savesync.mobile.sync.PullProgress
import dev.savesync.mobile.sync.RestoreRefusal
import dev.savesync.mobile.sync.SyncPhase
import dev.savesync.mobile.sync.SyncProgress
import dev.savesync.mobile.ui.CloudConfigScreen
import dev.savesync.mobile.ui.CloudConfigController
import dev.savesync.mobile.ui.EditRootScreen
import dev.savesync.mobile.ui.FolderApp
import dev.savesync.mobile.ui.FolderBlock
import dev.savesync.mobile.ui.FolderNotice
import dev.savesync.mobile.ui.FolderPicker
import dev.savesync.mobile.ui.HomeData
import dev.savesync.mobile.ui.HomeScreen
import dev.savesync.mobile.ui.OpenFolderResult
import dev.savesync.mobile.ui.FirstMeetDialog
import dev.savesync.mobile.ui.FirstMeetWorking
import dev.savesync.mobile.ui.PendingScreen
import dev.savesync.mobile.ui.PeriodicSchedule
import dev.savesync.mobile.ui.ProgressText
import dev.savesync.mobile.ui.PlatformBackHandler
import dev.savesync.mobile.ui.RestoreScreen
import dev.savesync.mobile.ui.ResultScreen
import dev.savesync.mobile.ui.ScanScreen
import dev.savesync.mobile.ui.SettingsScreen
import dev.savesync.mobile.ui.SyncOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 应用导航（UI §3.1）：主页 ↔ 云盘配置 ↔ 扫描确认 ↔ 同步结果。
 *
 * 没有向导——启动即主页，用户想先做哪件事都行。主页数据每次回到前台/操作完成都重读事实表，
 * 不做跨页共享的可变状态（否则"配好了但主页还是灰的"这类不一致会很难查）。
 *
 * [startAt] 是排障/截图用的入口（`am start -e screen settings`）：国产 ROM 常禁掉 `input tap`
 * （MIUI 需要额外开"USB 调试(安全设置)"），没有这个参数就只能靠人手点，验收时截不到目标页。
 * 只认几个明确的名字，其余一律回主页——不猜、不因为拼错就停在空白页。
 */
@Composable
fun App(container: AppContainer, startAt: String? = null) {
    var screen by remember { mutableStateOf<Screen>(initialScreen(startAt)) }
    var home by remember { mutableStateOf(HomeData(loading = true)) }
    var syncing by remember { mutableStateOf(false) }
    var syncingLabel by remember { mutableStateOf<String?>(null) }
    /** 同步实时进度（v0.3.48）：只在手动同步期间非空；结束后清空，由结果页接管。 */
    var syncProgress by remember { mutableStateOf<SyncProgress?>(null) }
    /** 阶段边界取消信号（v0.3.49）：只在手动同步期间非空，点在取消按钮上置位。 */
    var syncCancel by remember { mutableStateOf<CancelSignal?>(null) }
    var syncingStopping by remember { mutableStateOf(false) }
    /** 上一轮同步被用户停止后的节奏带文案；下次同步开始清空。 */
    var syncStoppedText by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<SyncOutcome?>(null) }
    /**
     * 请求打开「手动指定目录」弹窗（v1.24）。
     *
     * null = 没有请求；非 null 时进扫描页就弹窗。带上 adapterId/path 是为了主页行内「改」
     * 能预填当前路径——否则用户要从零手打一整条绝对路径。
     */
    var customRequest by remember { mutableStateOf(initialCustom(startAt)) }
    /**
     * 「修改存档目录」的目标（v1.26）。
     *
     * 与 [customRequest]（从零添加，走扫描页弹窗）分开：改目录要进**只针对这一个模拟器**的独立页，
     * 不跑全量扫描、不列其它模拟器。null = 没有进行中的改目录请求。
     */
    var editTarget by remember { mutableStateOf<EditTarget?>(null) }
    /**
     * 「待确认删除」要看哪个模拟器（v1.67）。null = 全部。
     *
     * 带 emulatorId 是为了让入口对得上：主页那一行写着"melonDS · 2 个待确认删除"，
     * 点进去却列出所有模拟器的待确认项，用户会以为别的模拟器也出了问题。
     */
    var pendingTarget by remember { mutableStateOf<String?>(null) }
    /**
     * 云盘配置页的返回目标（v1.28）。
     *
     * 这个页现在有两个入口：主页的"连接/改"，和设置页里的"修改"。从设置进去再返回主页，
     * 用户会以为自己被踢出了设置，所以记住来路，原路返回。
     */
    var cloudBackTo by remember { mutableStateOf<Screen>(Screen.Home) }
    val scope = rememberCoroutineScope()

    // 主页的"现在几点"（v1.23）。
    //
    // 节奏带写的是"每 10 分钟检查 · 下次 9 分 59 秒后"——这个"现在"以前只在其它状态变化时
    // 才重算一次，于是那句话会一直停在"9 分 59 秒后"不动：真机两张相隔 12 分钟的截图逐像素相同。
    // 倒计时不走，和根本没有倒计时是一回事，所以这里每秒推一次。
    var now by remember { mutableStateOf(container.nowMillis()) }
    /**
     * 本机生效设备名（v0.3.39）：恢复页横幅与设置页共用。启动/回前台时从 `app_setting` 读一次，
     * 设置页改完立刻用返回值刷新（与写进设备清单的名字同一个来源）。
     */
    var deviceName by remember { mutableStateOf(container.deviceName) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = container.nowMillis()
        }
    }

    suspend fun refresh() {
        home = runCatching { container.loadHome() }
            .getOrElse { HomeData(error = it.message ?: "读取本地状态失败") }
    }

    /**
     * 统一的"返回"（v1.32）：左上角返回按钮、系统返回键、结果页的"完成"都走这一条。
     *
     * 之前只有按钮有逻辑，返回键落在 Activity 默认行为上——在设置页/云盘页按一下就直接
     * 退出应用。更糟的是分成两套写法必然漂移：同一个位置，点按钮和按返回键结果不同，
     * 是最难向用户解释的一类 bug。
     */
    fun goBack() {
        val from = screen
        when (from) {
            Screen.Home -> return
            // 云盘页有两个入口（主页「连接/改」、设置里的「修改」），原路返回
            Screen.CloudConfig -> {
                screen = cloudBackTo
                cloudBackTo = Screen.Home
                scope.launch { refresh() }
            }
            Screen.Settings -> {
                screen = Screen.Home
                scope.launch { refresh() }
            }
            // 扫描/改目录都可能刚落库，回主页要重读事实表
            Screen.Scan -> screen = Screen.Home
            Screen.EditRoot -> {
                editTarget = null
                screen = Screen.Home
                scope.launch { refresh() }
            }
            Screen.Restore -> {
                screen = Screen.Home
                scope.launch { refresh() }
            }
            Screen.Pending -> {
                pendingTarget = null
                screen = Screen.Home
                // 清完记录后 pendingCount 变了，主页必须重读事实表——否则那个数字还挂在原处
                scope.launch { refresh() }
            }
            Screen.Result -> {
                outcome = null
                screen = Screen.Home
                scope.launch { refresh() }
            }
        }
    }


    // 先读一次主页（秒出），再重验已确认的根，再读一次。
    // 顺序不能反过来：重验要写探针文件，放在首屏前面会让冷启动多等一个 IO 往返；
    // 而"先显示旧事实、重验后自动更正"正是本项目一贯的取值方式（不做乐观显示，但也不空等）。
    LaunchedEffect(Unit) {
        deviceName = runCatching { container.loadDeviceName() }.getOrDefault(deviceName)
        refresh()
        runCatching { container.revalidateBindings() }
        refresh()
    }

    // T2 周期检查（v1.23）。
    //
    // 之前这里什么都没有：节奏带照着 `periodMinutes` 写着"每 10 分钟检查 · 下次 X 后"，
    // 而 `coordinator.run(T2_PERIODIC)` 在生产代码里一次都没被调用过——那句文案是假的。
    // 现在按 `PeriodicSchedule` 算出的时刻 `delay` 到点再跑，节奏带说的第一次是真的。
    //
    // 循环用**本地游标** `lastAttempt` 记"上次实际跑的时刻"，不用 `home.lastLocalCheckAt`：
    // 这一轮若被判定 SKIP（比如刚好被手动同步顶掉），库里那个时间不会变，用它会原地重算成
    // 5 秒后再跑，变成每 5 秒空转一次。游标只管"别太频繁"，到不到期仍由 `SyncTrigger` 判。
    LaunchedEffect(home.periodMinutes, home.cloudConfigured, home.autoSyncEnabled) {
        if (!home.cloudConfigured || !home.autoSyncEnabled) return@LaunchedEffect
        var lastAttempt = home.lastLocalCheckAt
        while (true) {
            val wait = PeriodicSchedule.delayUntilNextCheck(
                now = container.nowMillis(),
                lastLocalCheckAt = lastAttempt,
                periodMinutes = home.periodMinutes,
            ) ?: return@LaunchedEffect
            // 周期任务出问题只会表现为"什么也没发生"——一行日志是唯一的现场
            println("SAVESYNC_T2 wait=${wait}ms last=$lastAttempt period=${home.periodMinutes}")
            delay(wait)
            lastAttempt = container.nowMillis()
            println("SAVESYNC_T2 fire at $lastAttempt")
            container.runPeriodicCheck()
            refresh()
            // 库里记的是"这一轮真正跑完"的时刻，比上面的 firedAt 晚；不跟上它，
            // 下一轮又会早同样的零点几秒，配合 `elapsed >= period` 就永远判"还没到"
            home.lastLocalCheckAt?.let { if (it > lastAttempt) lastAttempt = it }
        }
    }

    /**
     * 首次相遇的待决定项（v1.69）。非空 → 弹窗，同步停在这里等用户选。
     *
     * 只存在内存里，不落库：它是"这一轮同步还差一步决定"，不是事实表里的一条状态。
     * 关掉 App 再进来，判据仍是"本机有没有这个槽位的版本记录"，会重新命中。
     */
    var firstMeet by remember { mutableStateOf<FirstMeetAsk?>(null) }
    /** 正在按用户的选择拉取/上传：盖一层不可取消的进度框，顺便防重入。 */
    var firstMeetBusy by remember { mutableStateOf<String?>(null) }
    /** 首次相遇「用云端的」拉取进度（v0.3.48）：只在 busy 期间非空，与恢复页同一口径。 */
    var firstMeetProgress by remember { mutableStateOf<PullProgress?>(null) }

    /**
     * 真正跑同步。
     *
     * @param extraDownloaded 同步之前已经拉下来的份数（首次相遇选「用云端的」）。
     *   不并进结果就会显示"本机已是最新"——用户刚选了用云端的，却看不到取回了几个，
     *   会以为选择没生效。
     */
    /** 请求在阶段边界停止同步：当前传输跑完才停，不中途掐断 HTTP 流或写盘。 */
    fun requestCancelSync() {
        val signal = syncCancel ?: return
        if (!syncing || syncingStopping) return
        signal.request()
        syncingStopping = true
    }

    suspend fun performSync(target: SyncScope, label: String, extraDownloaded: Int = 0) {
        syncing = true
        syncingStopping = false
        syncStoppedText = null
        // v0.3.48：同步中按钮固定「同步中…」，具体进度句由 syncProgress 接管（节奏带那一行）。
        // label 仍保留在签名里供调用方标注触发原因，但不再直接显示成静态标签。
        syncingLabel = null
        syncProgress = null
        val signal = CancelSignal()
        syncCancel = signal
        var lastTransfers = 0
        val result = runCatching {
            container.runSync(target, { p ->
                syncProgress = p
                if (p.phase == SyncPhase.UPLOAD || p.phase == SyncPhase.DOWNLOAD) {
                    lastTransfers = p.transferOrdinal
                }
            }, signal)
        }.getOrElse {
            SyncOutcome(ran = true, failed = 1, errorMessage = it.message ?: "同步失败")
        }
        syncCancel = null
        syncing = false
        syncingStopping = false
        syncingLabel = null
        syncProgress = null
        if (result.cancelled) {
            // v0.3.49：主动停止既不是失败也不是"同步完成"，留主页、节奏带说清已完成几次传输
            syncStoppedText = ProgressText.syncStopped(lastTransfers)
            refresh()
            return
        }
        syncStoppedText = null
        outcome = if (extraDownloaded > 0) {
            result.copy(downloaded = result.downloaded + extraDownloaded)
        } else {
            result
        }
        refresh()
        screen = Screen.Result
    }

    /**
     * 手动同步入口：**先问一次**再跑。
     *
     * 为什么放在这里而不是绑定那一刻：绑定之后用户可能先改别的设置、也可能一直靠自动同步，
     * 而"要不要用云端那份覆盖"只在真要同步时才有意义。放这里还有一条好处——
     * 自动同步走 `runPeriodicCheck`（另一个入口），不会绕过这个询问。
     */
    fun startSync(target: SyncScope, label: String) {
        if (syncing) return
        scope.launch {
            syncing = true
            syncingStopping = false
            syncStoppedText = null
            syncCancel = null
            syncProgress = null
            syncingLabel = "检查云端…"
            val meet = runCatching {
                container.checkFirstMeet((target as? SyncScope.Emulator)?.emulatorId)
            }.getOrNull() ?: FirstMeetReport()
            syncing = false
            syncingLabel = null
            syncProgress = null
            if (meet.items.isEmpty()) {
                performSync(target, label)
                return@launch
            }
            firstMeet = FirstMeetAsk(meet.items, target, label)
        }
    }

    // 系统返回键：不在主页时回上一层；在主页不拦，交给系统退出（v1.32）
    PlatformBackHandler(enabled = screen != Screen.Home) { goBack() }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            when (val s = screen) {
                Screen.Home -> HomeScreen(
                    state = home,
                    now = now,
                    formatClock = container.formatClock,
                    localDayIndex = container.localDayIndex,
                    deviceId = container.deviceId,
                    syncing = syncing,
                    syncingLabel = syncingLabel,
                    syncProgress = syncProgress,
                    syncingStopping = syncingStopping,
                    syncStoppedText = syncStoppedText,
                    onCancelSync = { requestCancelSync() },
                    onConnectCloud = {
                        cloudBackTo = Screen.Home
                        screen = Screen.CloudConfig
                    },
                    onSettings = { screen = Screen.Settings },
                    onScan = { screen = Screen.Scan },
                    onAddCustom = {
                        customRequest = CustomOpen()
                        screen = Screen.Scan
                    },
                    onEditRoot = { adapterId, path, name ->
                        editTarget = EditTarget(adapterId, path, name)
                        screen = Screen.EditRoot
                    },
                    // 移除不改页：撤完就地刷新，卡片消失本身就是反馈（不弹"已移除"的假成功页）
                    onRemove = { row ->
                        scope.launch {
                            container.removeEmulator(row.emulatorId)
                            refresh()
                        }
                    },
                    onRestore = { screen = Screen.Restore },
                    onPending = { emulatorId ->
                        pendingTarget = emulatorId
                        screen = Screen.Pending
                    },
                    onSyncAll = { startSync(SyncScope.All, "手动同步") },
                    onSyncOne = { id -> startSync(SyncScope.Emulator(id), "手动同步") },
                    onToggleAuto = { enabled ->
                        scope.launch {
                            container.setAutoSync(enabled)
                            refresh()
                        }
                    },
                )

                Screen.CloudConfig -> {
                    val controller: CloudConfigController = remember(s) {
                        container.newCloudConfigController(onSaved = { })
                    }
                    LaunchedEffect(Unit) { controller.loadExisting() }
                    CloudConfigScreen(
                        controller = controller,
                        onBack = { goBack() },
                    )
                }

                Screen.Settings -> {
                    // 地址/账号不是事实表字段，进页时向配置存储要一次（不进 HomeData：
                    // 主页不需要，塞进去等于每次刷新都多读一张表）
                    var cloud by remember(s) { mutableStateOf<CloudConfig?>(null) }
                    // 备份占用要真走盘（v1.40）。null = 还没量出来，界面写"统计中…"而不是 0
                    var backup by remember(s) { mutableStateOf<BackupUsage?>(null) }
                    var folderNotice by remember(s) { mutableStateOf<FolderNotice?>(null) }
                    // v1.43：点备份目录先问"这台手机上有谁能打开它"，多于一个就摆出来让人选
                    var folderPicker by remember(s) { mutableStateOf<FolderPicker?>(null) }
                    // v1.44：正在还原的那一份（按钮据此显示"还原中…"，同一时刻只还原一份）
                    var restoringPath by remember(s) { mutableStateOf<String?>(null) }
                    // v1.49：云端保留版本数。跟备份份数一样，界面上的 chip 必须来自存储，
                    // 不能是硬编码默认值——否则用户改了、下次进来又跳回 30
                    var cloudKeep by remember(s) {
                        mutableStateOf(dev.savesync.mobile.sync.SettingsStore.DEFAULT_CLOUD_KEEP)
                    }
                    val measureBackup: suspend () -> Unit = {
                        backup = runCatching {
                            // 中途结果直接盖上去（v1.56）：measuring=true 时界面把总数写成"统计中…"，
                            // 已经量完的那几行先给人看
                            container.loadBackupUsage { partial -> backup = partial }
                        }.getOrElse { BackupUsage(error = it.message ?: "统计备份占用失败") }
                    }
                    /**
                     * 交给用户选中的那个应用，并把结果翻成人话。
                     *
                     * 成功返回 null（安静开走）；失败必须说清是哪种失败——"没能打开"这一个词
                     * 会让人反复重试同一个选项，而真正的原因（应用被禁用 / 系统拒了这个 Intent）
                     * 各不相同，只有分开说才有下一步。
                     */
                    val openFolderWith: suspend (BackupRow, FolderApp) -> FolderNotice? = { row, app ->
                        when (container.openFolderWith(row, app)) {
                            OpenFolderResult.OPENED -> null
                            OpenFolderResult.FAILED -> FolderNotice(
                                title = "${app.label} 没能打开这个目录",
                                text = "系统拒绝了这个请求：它可能没有处理文件夹的能力，或者被系统限制了。" +
                                    "换一个应用试试，或者复制路径自己进去。",
                                path = row.path,
                            )
                            OpenFolderResult.NO_APP -> FolderNotice(
                                title = "没有能打开这个目录的应用",
                                text = "可以复制路径，从自己的文件管理器里进去。",
                                path = row.path,
                            )
                            OpenFolderResult.PRIVATE -> FolderNotice(
                                title = "这份备份在应用私有目录",
                                text = "系统文件管理器看不到（${row.path}），卸载应用时会一起删掉。",
                                path = null,
                            )
                            OpenFolderResult.MISSING -> FolderNotice(
                                title = "这个备份目录还不存在",
                                text = "${row.path}。第一次覆盖这个存档时才会生成。",
                                path = row.path,
                            )
                        }
                    }
                    LaunchedEffect(s) {
                        cloud = runCatching { container.loadConfig() }.getOrNull()
                        cloudKeep = runCatching { container.loadCloudKeep() }
                            .getOrDefault(dev.savesync.mobile.sync.SettingsStore.DEFAULT_CLOUD_KEEP)
                        measureBackup()
                    }
                    SettingsScreen(
                        state = home,
                        cloud = cloud,
                        deviceId = container.deviceId,
                        appVersion = container.appVersion,
                        deviceName = deviceName,
                        deviceModelName = container.deviceModelName,
                        onDeviceNameChange = { raw ->
                            scope.launch {
                                // 写库成功才更新界面（不做乐观显示）；清空会拿到回落后的系统机型名
                                val next = runCatching { container.setDeviceName(raw) }.getOrNull()
                                if (next != null) {
                                    deviceName = next
                                    // 改名成功后在后台立刻重发设备清单（v0.3.40）：界面不等网络，
                                    // 失败也不提示——名字已存本地，下次同步/恢复带的清单会再写上
                                    launch { runCatching { container.publishDeviceManifest() } }
                                }
                            }
                        },
                        onBack = { goBack() },
                        onOpenCloud = {
                            cloudBackTo = Screen.Settings
                            screen = Screen.CloudConfig
                        },
                        onToggleAuto = { enabled ->
                            scope.launch {
                                container.setAutoSync(enabled)
                                refresh()
                            }
                        },
                        onPickPeriod = { minutes ->
                            scope.launch {
                                container.setPeriodMinutes(minutes)
                                refresh()
                            }
                        },
                        onToggleEmulator = { id, enabled ->
                            scope.launch {
                                container.setEmulatorEnabled(id, enabled)
                                refresh()
                            }
                        },
                        backup = backup,
                        formatBackupTime = container.formatDateTime,
                        onPickBackupKeep = { keep ->
                            scope.launch {
                                container.setBackupKeep(keep)
                                // 份数变了要把新的值显示出来：库里的值和界面上的 chip 必须是同一个来源
                                measureBackup()
                            }
                        },
                        cloudKeep = cloudKeep,
                        onPickCloudKeep = { keep ->
                            scope.launch {
                                container.setCloudKeep(keep)
                                // 先写库再回填：写失败时不改界面，免得显示一个并没生效的数
                                cloudKeep = runCatching { container.loadCloudKeep() }.getOrDefault(cloudKeep)
                            }
                        },
                        onOpenBackupFolder = { row ->
                            scope.launch {
                                // v1.43：先问系统"这台手机上有谁能打开这个目录"，
                                // 让用户自己挑——应用替他选一个再说"已打开"就是假话
                                val found = container.listFolderApps(row)
                                when {
                                    found.blocked == FolderBlock.PRIVATE -> folderNotice = FolderNotice(
                                        title = "这份备份在应用私有目录",
                                        text = "系统文件管理器看不到（${row.path}），卸载应用时会一起删掉。",
                                        path = null,
                                    )
                                    found.blocked == FolderBlock.MISSING -> folderNotice = FolderNotice(
                                        title = "这个备份目录还不存在",
                                        text = "${row.path}。第一次覆盖这个存档时才会生成。",
                                        path = row.path,
                                    )
                                    found.apps.isEmpty() -> folderNotice = FolderNotice(
                                        title = "没有能打开这个目录的应用",
                                        text = "这台手机上没有应用声明能打开文件夹。可以复制路径，从浏览器或网盘里进去。",
                                        path = row.path,
                                    )
                                    // 只有一个候选时直接开：没有可选项的清单只会多一次点击
                                    found.apps.size == 1 -> folderNotice = openFolderWith(row, found.apps.first())
                                    else -> folderPicker = FolderPicker(row, found.apps)
                                }
                            }
                        },
                        folderPicker = folderPicker,
                        onPickFolderApp = { app ->
                            val picker = folderPicker ?: return@SettingsScreen
                            folderPicker = null
                            scope.launch { folderNotice = openFolderWith(picker.row, app) }
                        },
                        onDismissFolderPicker = { folderPicker = null },
                        folderNotice = folderNotice,
                        onDismissFolderNotice = { folderNotice = null },
                        restoringPath = restoringPath,
                        onRestoreLocal = { row, file ->
                            scope.launch {
                                restoringPath = file.path
                                val result = container.restoreLocalBackup(row, file)
                                restoringPath = null
                                folderNotice = when (result) {
                                    is BackupRestoreResult.Done -> FolderNotice(
                                        title = "已还原",
                                        text = buildString {
                                            append("已把 ${file.name} 写回 ${result.target}。")
                                            result.safetyBackup?.let {
                                                append("\n\n覆盖前的存档也留了一份：")
                                                append(it.substringAfterLast('/'))
                                                append("。")
                                            }
                                            append("\n\n下次同步会把它当成本地新版本上传到云端。")
                                        },
                                        path = null,
                                    )
                                    is BackupRestoreResult.Refused -> when (result.cause) {
                                        RestoreRefusal.RUNNING -> FolderNotice(
                                            title = "先退出 ${row.displayName}",
                                            text = "${row.displayName} 还开着。现在还原，它退出时会把刚写进去的" +
                                                "存档覆盖回去，等于白做。完全退出后再点一次。",
                                            path = null,
                                        )
                                        RestoreRefusal.NOT_FOUND -> FolderNotice(
                                            title = "这份备份已经不在了",
                                            text = "可能被清理掉或者手动删了。关掉这个弹窗再看一眼明细，还剩哪几份。",
                                            path = null,
                                        )
                                        RestoreRefusal.NO_BINDING -> FolderNotice(
                                            title = "找不到对应的存档目录",
                                            text = "这个模拟器可能已经移除，或者改过存档目录。去主页确认一下它还在不在。",
                                            path = null,
                                        )
                                        RestoreRefusal.UNSAFE -> FolderNotice(
                                            title = "这份备份的路径对不上，没有还原",
                                            text = "它不在这个模拟器的备份目录里，或者算出来的目标会跑到目录外面。" +
                                                "为了安全，这次什么都没做。",
                                            path = file.path,
                                        )
                                        RestoreRefusal.SAFETY_BACKUP_FAILED -> FolderNotice(
                                            title = "覆盖前的备份失败，已中止",
                                            text = "当前存档一个字节都没动。多半是磁盘满了或者目录写不进去，" +
                                                "腾点空间再试。",
                                            path = row.path,
                                        )
                                        RestoreRefusal.WRITE_FAILED -> FolderNotice(
                                            title = "还原没有写完",
                                            text = "写回时出错了，目标目录里可能只更新了一部分文件。" +
                                                "去文件管理器看一眼，必要时用刚才那份备份重来。",
                                            path = result.detail ?: row.path,
                                        )
                                    }
                                }
                                // 还原会产生一份新的"覆盖前备份"，占用数字必须重新量
                                measureBackup()
                            }
                        },
                    )
                }

                Screen.Scan -> {
                    val controller = remember(s) { container.newScanController() }
                    // 「添加自定义」只要弹窗，不要在背后扫一遍（v1.65）：进来时有没有这个请求
                    // 决定了要不要自动扫描。取一次快照——下面那个 effect 会立刻把请求置空。
                    val autoScan = remember(s) { customRequest == null }
                    // 在 effect 里开弹窗（不能在 composition 里改状态）；开完立刻复位，
                    // 否则从主页「扫描」再进来会又弹一次
                    LaunchedEffect(customRequest) {
                        val req = customRequest ?: return@LaunchedEffect
                        controller.openCustom(req.adapterId, req.path, req.name)
                        customRequest = null
                    }
                    ScanScreen(
                        controller = controller,
                        onBack = { goBack() },
                        onDone = {
                            screen = Screen.Home
                            scope.launch { refresh() }
                        },
                        autoScan = autoScan,
                        formatClock = container.formatClock,
                        localDayIndex = container.localDayIndex,
                    )
                }

                Screen.EditRoot -> {
                    val target = editTarget
                    if (target == null) {
                        // 没有目标就回首页（防御：正常不会到这）
                        LaunchedEffect(Unit) { screen = Screen.Home }
                    } else {
                        val controller = remember(s) { container.newScanController() }
                        EditRootScreen(
                            controller = controller,
                            emulatorName = target.name,
                            currentPath = target.path,
                            adapterId = target.adapterId,
                            onBack = { goBack() },
                            onDone = {
                                editTarget = null
                                screen = Screen.Home
                                scope.launch { refresh() }
                            },
                        )
                    }
                }

                Screen.Pending -> {
                    val controller = remember(s) { container.newPendingController(pendingTarget) }
                    PendingScreen(
                        controller = controller,
                        onBack = { goBack() },
                        // 云端有版本的那些走同一条恢复链路：那边默认已勾"本地没有"的项，
                        // 进来就是"把这几份拉回来"，不必在这里重写一套下载与校验
                        onRestoreCloud = { screen = Screen.Restore },
                        formatDateTime = container.formatDateTime,
                    )
                }

                Screen.Restore -> {
                    val controller = remember(s) { container.newRestoreController() }
                    RestoreScreen(
                        controller = controller,
                        onBack = { goBack() },
                        formatClock = container.formatClock,
                        deviceId = container.deviceId,
                        deviceName = deviceName,
                        formatClockExact = container.formatClockSeconds,
                    )
                }

                Screen.Result -> {
                    val o = outcome
                    if (o == null) {
                        LaunchedEffect(Unit) { screen = Screen.Home }
                    } else {
                        ResultScreen(
                            outcome = o,
                            // 与系统返回键同一条路径：不这么写，两个入口迟早给出不同结果
                            onDone = { goBack() },
                            onRetry = {
                                outcome = null
                                startSync(SyncScope.All, "重试")
                            },
                        )
                    }
                }
            }

            // 首次相遇（v1.69）：叠在任何页面之上——它只会在同步入口被唤起，
            // 与当前页面无关；放在 `when` 外面是为了不让每个分支都记着它
            val ask = firstMeet
            val busyText = firstMeetBusy
            if (busyText != null) {
                FirstMeetWorking(busyText, firstMeetProgress)
            } else if (ask != null) {
                FirstMeetDialog(
                    items = ask.items,
                    busy = false,
                    onUseCloud = {
                        firstMeet = null
                        scope.launch {
                            firstMeetBusy = "从云端取回 ${ask.items.size} 个存档"
                            firstMeetProgress = null
                            val pulled = runCatching {
                                container.pullFirstMeet(ask.items) { p -> firstMeetProgress = p }
                            }.getOrNull()
                            firstMeetBusy = null
                            firstMeetProgress = null
                            // 拉取失败（含抛异常）就把原因摆到结果页，绝不"失败也继续同步"——
                            // 那会把用户选的"用云端的"变成"用本地的"，正好反着
                            if (pulled == null || pulled.failed > 0 || pulled.errors.isNotEmpty()) {
                                outcome = SyncOutcome(
                                    ran = true,
                                    failed = pulled?.failed?.coerceAtLeast(1) ?: 1,
                                    errorMessage = pulled?.errors?.firstOrNull()
                                        ?: "从云端取回失败，本次没有同步",
                                )
                                screen = Screen.Result
                            } else {
                                performSync(
                                    ask.target,
                                    ask.label,
                                    extraDownloaded = pulled.downloaded,
                                )
                            }
                        }
                    },
                    onKeepBoth = {
                        firstMeet = null
                        scope.launch { performSync(ask.target, ask.label) }
                    },
                )
            }
        }
    }
}

private sealed interface Screen {
    data object Home : Screen
    data object CloudConfig : Screen
    data object Settings : Screen
    data object Scan : Screen
    data object EditRoot : Screen
    data object Restore : Screen
    data object Pending : Screen
    data object Result : Screen
}

/**
 * `-e screen <name>` 的映射。只认这几个名字，其余（含 null / 拼错）一律回主页：
 * 宁可停在主页，也不要因为排障参数拼错而落进一个空白页，然后在验收记录里写"白屏"。
 *
 * `addCustom:<名字>`（含裸 `addCustom`）进扫描页并**直接打开添加弹窗**（v1.36）：国产 ROM
 * 常禁掉 `input tap`，没有这个入口就截不到弹窗里的重名红字。名字走前缀，不额外传参。
 */
private fun initialScreen(name: String?): Screen = when {
    name == null -> Screen.Home
    name.startsWith("addCustom") -> Screen.Scan
    name == "settings" -> Screen.Settings
    name == "cloud" -> Screen.CloudConfig
    name == "scan" -> Screen.Scan
    name == "restore" -> Screen.Restore
    name == "pending" -> Screen.Pending
    else -> Screen.Home
}

/**
 * `addCustom[:名字[@路径]]` 的解析；不是这个入口就返回 null。
 *
 * 路径用 `@` 分隔：国产 ROM 上 `input text` 会被输入法吞字（实测开头几个字符必丢），
 * 想截一张"路径重叠被拒"的图，就得让入口自己把路径带进去。
 */
private fun initialCustom(name: String?): CustomOpen? {
    if (name?.startsWith("addCustom") != true) return null
    val rest = name.substringAfter(':', "")
    return CustomOpen(
        name = rest.substringBefore('@').ifBlank { null },
        path = rest.substringAfter('@', "").ifBlank { null },
    )
}

/** 「打开手动指定目录弹窗」的一次请求；字段全空 = 从零开始添加。 */
private data class CustomOpen(
    val adapterId: String? = null,
    val path: String? = null,
    /** 预填名字（只给排障入口用）。 */
    val name: String? = null,
)

/** 「修改存档目录」的目标：只针对这一个模拟器，进独立页而不是扫描页。 */
private data class EditTarget(val adapterId: String, val path: String, val name: String)

/**
 * 「首次相遇」待用户决定的一组槽位（v1.69）。
 *
 * 带上 `target` / `label`：决定之后要接着跑这次同步，而不是只把弹窗关掉——
 * 用户点的是"同步存档"，他期待的结果是同步完成，不是回到主页自己再点一次。
 */
private data class FirstMeetAsk(
    val items: List<FirstMeetItem>,
    val target: SyncScope,
    val label: String,
)

