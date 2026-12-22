package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 同步引擎（架构 §5.1 / §5.1.6）。**全系统唯一的同步入口是 [run]**。
 *
 * 职责：调度（五源仲裁 + 单飞 + 抢占）、两段成本模型、状态落库。
 * 真正的合并/传输交给 [RemoteReconciler]；协调器**不实现**合并，也不为单个 scope
 * 写简化路径——`run(scope)` 只收窄"扫哪些 root"，从巡检之后完全一致（§16.2 第 10 条）。
 *
 * 并发模型：一把 [Mutex] 只保护"入队/出队/busy 标志"这几个**临界区**，
 * 绝不在锁内 `await` 或跑同步——否则等待手动请求完成时会把当前持有者挡在锁外（死锁）。
 * 第一个入队者成为 drainer，在锁外串行消费队列；其余入队者各自等自己的 deferred。
 */
class SyncCoordinator(
    private val trigger: SyncTrigger,
    private val stateStore: SyncStateStore,
    private val resolver: RootResolver,
    private val localScanner: LocalScanner,
    private val reconciler: RemoteReconciler,
    private val clock: Clock,
    private val reboot: RebootDetector,
    private val configProvider: () -> SyncConfig,
    /** T3 双条件的平台侧判定（Activity STOP + checksum 稳定），默认未就绪。 */
    private val sessionEndReady: () -> Boolean = { false },
    /**
     * 巡检顺带修目录健康（v1.23）。默认 null = 不修（纯引擎，单测与自检不必造这个端口）。
     *
     * 不加这个端口的话，运行期目录坏掉要等下次**重启**才会被启动重验发现：
     * `root_binding` 仍是 `READ_WRITE`，主页给一个读不到的目录显示"已同步"绿点。
     */
    private val rootHealth: RootHealthKeeper? = null,
    /**
     * 云端存档数回写（v1.56）。默认 null = 不回写（纯引擎 / 单测不必造这个端口）。
     *
     * 只有**全量、且云端确实答话了**的一轮才敢写：半轮（单模拟器）或部分根没读到时不写，
     * 因为总数会偏小——偏小的数字比"上次测到"更糟，它看起来像现在时。
     */
    private val remoteCounts: RemoteCounts? = null,
    /**
     * 云端回收站清扫（v1.57）。默认 null = 不清扫。
     *
     * 以前 `_trash/` 只进不出，「90 天可回滚」是句空话：超出版本数的旧版只是换了个目录
     * 蹲着，云端空间一点没省。这里一天扫一次，删掉归档满 90 天的条目。
     */
    private val trashSweeper: TrashSweeper? = null,
) {

    data class RunResult(
        val source: TriggerSource,
        val scope: SyncScope,
        val decision: SyncTrigger.Decision,
        val scannedRoots: Int = 0,
        val changedRoots: Int = 0,
        val remoteChecked: Boolean = false,
        val reconcile: ReconcileResult? = null,
        /** 这一轮**没读到内容**的根数（不可达 / 不可写 / 未知适配器）。 */
        val uncheckedRoots: Int = 0,
        /** 第一条"没读到内容"的原因，供结果页原样展示，不改写。 */
        val uncheckedReason: String? = null,
        /** 自动被手动抢占 / AUTO_OFF 下检出变化——UI 据此画横幅。 */
        val note: String? = null,
        /** 用户在阶段边界请求了停止（v0.3.49）：不是失败，也不写成功状态。 */
        val cancelled: Boolean = false,
    ) {
        /**
         * 一个根都没能检查。
         *
         * 此时 `reconcile` 是空的、各项计数都是 0，**跟"检查过且没有变化"长得一模一样**。
         * UI 必须靠这个标志区分，否则会说"已是最新"（§4.4 第五态的反面）。
         */
        val checkedNothing: Boolean
            get() = scannedRoots > 0 && uncheckedRoots >= scannedRoots
    }

    private data class Queued(
        val source: TriggerSource,
        val scope: SyncScope,
        val deferred: CompletableDeferred<RunResult>,
        /** 本次请求的进度回调（v0.3.48）；随请求排进队列，由 drainer 执行时用。 */
        val onProgress: suspend (SyncProgress) -> Unit = {},
        /** 手动同步的阶段边界取消信号（v0.3.49）；周期检查为 null。 */
        val cancel: CancelSignal? = null,
    )

    private val mutex = Mutex()
    private var busy = false
    private val queue = ArrayDeque<Queued>()
    /** 正在执行的项——判断 T4b 是否已被进行中的全量覆盖时要看它。 */
    private var active: Queued? = null

    /**
     * @param onProgress 实时进度（v0.3.48，只报确定为真的数）：
     *   - 每个根巡检前报 `SCAN`（第 k/R 个根 + 名字，R 是 `resolve(scope)` 过滤禁用后的根数）；
     *   - 每次进入对账前报 `RECONCILE`（同一套 k/R）；
     *   - 对账器（[ProgressAwareReconciler]）每发起一次上传/下载时报 `UPLOAD` / `DOWNLOAD`，
     *     这里的 `transferOrdinal` 是**本轮累计第几次传输**（上传下载合并、失败也计入），不声称总数。
     *   默认空实现：周期自动检查与单测不需要进度，行为不变。
     */
    suspend fun run(
        source: TriggerSource,
        scope: SyncScope,
        /** 阶段边界取消信号（v0.3.49）；周期检查为 null。放在进度回调之前，
         *  保证既有 `run(source, scope) { ... }` 的尾随 lambda 仍绑在回调上。 */
        cancel: CancelSignal? = null,
        onProgress: suspend (SyncProgress) -> Unit = {},
    ): RunResult {
        val request = Queued(source, scope, CompletableDeferred(), onProgress, cancel)
        val becomeDrainer = mutex.withLock {
            enqueue(request)
            if (!busy && !request.deferred.isCompleted) {
                busy = true
                true
            } else {
                false
            }
        }
        if (becomeDrainer) {
            try {
                drainLoop()
            } finally {
                // 极端情况下（端口抛异常）也要放开单飞，否则整个同步永久卡死
                mutex.withLock { busy = false; active = null }
            }
        }
        return request.deferred.await()
    }

    /** 入队合并规则（§5.1.1）。被并入的项必须 immediate complete，否则其调用方永远等。 */
    private fun enqueue(request: Queued) {
        when (request.source) {
            TriggerSource.T4A_MANUAL_ALL -> {
                // T4a 覆盖所有尚未开始的 T4b（"已包含在全量同步中"）
                val absorbed = queue.filter { it.source == TriggerSource.T4B_MANUAL_SINGLE }
                queue.removeAll { it.source == TriggerSource.T4B_MANUAL_SINGLE }
                absorbed.forEach {
                    it.deferred.complete(
                        RunResult(
                            it.source, it.scope,
                            SyncTrigger.Decision(SyncTrigger.Outcome.SKIP, "included-in-full-sync"),
                        )
                    )
                }
                queue.addLast(request)
            }
            TriggerSource.T4B_MANUAL_SINGLE -> {
                val fullCovers = active?.source == TriggerSource.T4A_MANUAL_ALL ||
                    queue.any { it.source == TriggerSource.T4A_MANUAL_ALL }
                if (fullCovers) {
                    request.deferred.complete(
                        RunResult(
                            request.source, request.scope,
                            SyncTrigger.Decision(SyncTrigger.Outcome.SKIP, "included-in-full-sync"),
                        )
                    )
                } else {
                    queue.addLast(request)
                }
            }
            else -> queue.addLast(request)
        }
    }

    /**
     * drainer 串行消费队列。取空与 [busy] 复位放在同一临界区，杜绝
     * "取空后、复位前新请求入队却没人驱动"的竞态窗口。
     */
    private suspend fun drainLoop() {
        while (true) {
            val next = mutex.withLock {
                if (queue.isEmpty()) {
                    busy = false
                    active = null
                    null
                } else {
                    val item = queue.removeFirst()
                    active = item
                    item
                }
            } ?: return

            if (next.deferred.isCompleted) continue // 入队时已被并入全量
            val result = try {
                execute(next.source, next.scope, next.onProgress, next.cancel)
            } catch (t: SyncCancelledException) {
                throw t // 受控中止绝不能被记成 COORDINATOR_ERROR
            } catch (t: Throwable) {
                val at = clock.nowMillis()
                stateStore.markFailure(SYNC_ALL, at, "COORDINATOR_ERROR", t.message ?: "", at)
                RunResult(
                    next.source, next.scope,
                    SyncTrigger.Decision(SyncTrigger.Outcome.SKIP, "coordinator-error"),
                    note = t.message,
                )
            }
            next.deferred.complete(result)
        }
    }

    private suspend fun execute(
        source: TriggerSource,
        scope: SyncScope,
        onProgress: suspend (SyncProgress) -> Unit,
        cancel: CancelSignal?,
    ): RunResult {
        val config = configProvider()
        val now = clock.nowMillis()
        val state = stateStore.get(SYNC_ALL)
        val decision = trigger.shouldCheck(
            SyncTrigger.Input(
                source = source,
                now = now,
                state = state,
                config = config,
                rebooted = reboot.wasReboot(clock.uptimeMillis()),
                sessionEndReady = sessionEndReady(),
            )
        )

        if (!decision.shouldRun) return RunResult(source, scope, decision, note = decision.reason)
        if (decision.clockSkew) stateStore.markClockSkew(now, "CLOCK_SKEW")

        val roots = resolver.resolve(scope).filter { it.emulatorId !in config.disabledEmulatorIds }
        val rootTotal = roots.size
        var transfers = 0
        var scanned = 0
        var changed = 0
        var uncheckedRoots = 0
        var uncheckedReason: String? = null
        var remoteChecked = false
        var aggregate = ReconcileResult()
        /** 真正读到内容的根——落状态时只认这批，没检查过的不许替它记账。 */
        val checked = ArrayList<RootBinding>(roots.size)
        /** 每个模拟器自己的待确认删除数（一个模拟器可能有多个根，按 emulatorId 求和）。 */
        val pendingByEmulator = HashMap<String, Int>()

        // v0.3.49：停止既不是失败也不算"这一轮全量成功"——已完成传输自己落了 base/snapshot，
        // 但没跑过的根不能被 markSuccess 说成已同步；markRemoteCheck 照实记（确实连过云端）。
        suspend fun stopped(): RunResult {
            if (remoteChecked) stateStore.markRemoteCheck(clock.nowMillis())
            return RunResult(
                source = source,
                scope = scope,
                decision = decision,
                scannedRoots = scanned,
                changedRoots = changed,
                remoteChecked = remoteChecked,
                reconcile = aggregate,
                note = "cancelled-by-user",
                cancelled = true,
            )
        }

        for ((i, original) in roots.withIndex()) {
            if (cancel?.isRequested == true) return stopped()
            val rootNo = i + 1
            // 手动请求在队列里 → 自动源在 root 边界让位（不打断单次写盘）
            val manualPending = mutex.withLock { queue.any { it.source.isManual && !it.deferred.isCompleted } }
            if (!source.isManual && manualPending && scanned > 0) {
                stateStore.markSkipped(clock.nowMillis())
                return RunResult(source, scope, decision, scanned, changed, remoteChecked, note = "preempted-by-manual")
            }

            // 已降级的根：目录若回来了，本轮就重跑完整探针把它救回来（v1.23）。
            // 不这么做只能等下次重启——`FileLocalScanner` 首行按 capability 早退，
            // 库里的 INVALID 永远不会自己变回 READ_WRITE。
            val binding = if (original.capability == RootCapability.READ_WRITE) {
                original
            } else {
                rootHealth?.let { runCatching { it.tryRecover(original) }.getOrNull() } ?: original
            }

            // v0.3.48：巡检这个根之前先报阶段句（名字与主页卡片同源）
            onProgress(
                SyncProgress(
                    phase = SyncPhase.SCAN,
                    rootIndex = rootNo,
                    rootTotal = rootTotal,
                    emulatorName = EmulatorNames.of(binding),
                )
            )
            val scan = localScanner.scan(binding)
            scanned++
            if (scan.changed) changed++
            // 本地巡检无论 AUTO_OFF 与否都记——"关的是自动传输，不是自动知情"
            stateStore.markLocalCheck(binding.emulatorId, clock.nowMillis())
            stateStore.markLocalCheck(SYNC_ALL, clock.nowMillis())

            // 目录读不到 → 这一轮**没有检查过它**。继续往下走会被当成"本地全删了"：
            // 三向合并看到"本地 0 个槽位"就可能生成墓碑或下载覆盖，都是凭空的结论。
            if (scan.unchecked) {
                uncheckedRoots++
                if (uncheckedReason == null) uncheckedReason = scan.uncheckedReason
                // 只有"目录真的不见了"才降级：不可写说明库里早就降过，无适配器是配置问题。
                // 降级 = 只写 capability 一列（`updateProbe`），不写探针文件，所以每轮都能做。
                if (scan.cause == UncheckedCause.UNREACHABLE) {
                    val why = scan.uncheckedReason ?: "目录不存在或无法访问"
                    runCatching { rootHealth?.markUnreachable(binding, why) }
                }
                continue
            }
            checked += binding

            val transferAllowed = trigger.transferAllowed(source, config, binding.emulatorId)
            val needReconcile = trigger.needRemoteReconcile(
                localChanged = scan.changed,
                now = clock.nowMillis(),
                lastRemoteCheckAt = state.lastRemoteCheckAt,
                config = config,
            )

            if (!transferAllowed) continue // AUTO_OFF / 单模拟器禁用：只巡检
            if (!needReconcile) continue    // 无变化且未到 30 分钟兜底 → 不联网
            if (!scan.stable) {
                aggregate = aggregate.copy(deferred = aggregate.deferred + 1)
                continue
            }

            // 进入对账先报一句（无传输时用户也看得到卡在哪个根）
            onProgress(
                SyncProgress(
                    phase = SyncPhase.RECONCILE,
                    rootIndex = rootNo,
                    rootTotal = rootTotal,
                    emulatorName = EmulatorNames.of(binding),
                )
            )
            val transferSink: suspend (TransferEvent) -> Unit = { ev ->
                // v0.3.49：真正发起上传/下载**之前**检查停止信号。抛受控中止，
                // 由 DavRemoteReconciler 重抛、execute 捕获；当前这一份不受影响，
                // 决不中途掐断 HTTP 流或写盘。
                if (cancel?.isRequested == true) throw SyncCancelledException()
                transfers++
                onProgress(
                    SyncProgress(
                        phase = ev.phase,
                        transferOrdinal = transfers,
                        slotName = ev.slotName,
                    )
                )
            }
            val r = try {
                if (reconciler is ProgressAwareReconciler) {
                    reconciler.reconcile(binding, transferSink)
                } else {
                    reconciler.reconcile(binding)
                }
            } catch (cancelled: SyncCancelledException) {
                return stopped()
            }
            // 待确认删除要**按模拟器分开记**：直接把 aggregate 总值写给每一行（v1.64 之前）
            // 会让三个模拟器都显示别人的数——主页三张卡各挂一个不属于自己的待办。
            pendingByEmulator[binding.emulatorId] =
                (pendingByEmulator[binding.emulatorId] ?: 0) + r.pendingDelete
            aggregate = aggregate.copy(
                uploaded = aggregate.uploaded + r.uploaded,
                downloaded = aggregate.downloaded + r.downloaded,
                keptBoth = aggregate.keptBoth + r.keptBoth,
                deferred = aggregate.deferred + r.deferred,
                pendingDelete = aggregate.pendingDelete + r.pendingDelete,
                failed = aggregate.failed + r.failed,
                errorMessage = r.errorMessage ?: aggregate.errorMessage,
                blocked = aggregate.blocked + r.blocked,
                blockedReason = r.blockedReason ?: aggregate.blockedReason,
                pruned = aggregate.pruned + r.pruned,
                quarantined = aggregate.quarantined + r.quarantined,
                converged = aggregate.converged + r.converged,
            )
            remoteChecked = true
        }

        if (remoteChecked) stateStore.markRemoteCheck(clock.nowMillis())

        val attemptAt = now
        val finishedAt = clock.nowMillis()
        // §9.1.1 写入规则：'*' 行只代表全量。单模拟器成功绝不能写它，
        // 否则"单模拟器同步后全局显示已同步"——节奏带会谎报全机已同步。
        val fullScope = scope == SyncScope.All
        // '*' 是"全量"的意思：只要还有根没读到，这轮就不是全量成功。
        // per-emulator 行只写给 [checked]——没检查过的根不许替它记成功/失败，
        // 否则主页会给一个打不开的目录显示"已同步"（真机实测踩到过）。
        val fullCovered = fullScope && uncheckedRoots == 0
        when {
            aggregate.failed > 0 -> {
                // 失败两种 scope 一样：'*' 行 + 实际检查过的项都写
                stateStore.markFailure(SYNC_ALL, attemptAt, "RECONCILE_FAILED", aggregate.errorMessage ?: "", finishedAt)
                for (b in checked) {
                    stateStore.markFailure(b.emulatorId, attemptAt, "RECONCILE_FAILED", aggregate.errorMessage ?: "", finishedAt)
                }
            }
            aggregate.pendingDelete > 0 -> {
                if (fullCovered) stateStore.markSuccess(SYNC_ALL, finishedAt, attemptAt)
                for (b in checked) {
                    stateStore.markSuccess(b.emulatorId, finishedAt, attemptAt)
                    // 用自己的数，不写全局总数（v1.64）。这个模拟器这轮没产出待办就明确写 0，
                    // 否则上一次的旧徽章会一直挂着——它已经不再成立。
                    //
                    // 注意：**"上一轮有、这一轮没有了"的清零不在这里**——那条路径压根进不了这个分支，
                    // 它落到下面的 `remoteChecked` 分支，靠 markSuccess 的 `pendingCount = 0` 归零
                    // （`db/SyncState.sq`，SyncCoordinatorTest 里两例守着）。别以为这里漏了分支。
                    stateStore.setPending(b.emulatorId, pendingByEmulator[b.emulatorId] ?: 0, finishedAt)
                }
            }
            // 保护性中止：不是失败，但必须留在状态里——否则下次打开一切正常，
            // 用户永远不知道"有 300 个文件没传，因为目录选宽了"
            aggregate.blocked > 0 -> {
                val reason = aggregate.blockedReason ?: "存档目录可能选得太宽，已暂停上传"
                stateStore.markFailure(SYNC_ALL, attemptAt, "ROOT_TOO_BROAD", reason, finishedAt)
                for (b in checked) {
                    stateStore.markFailure(b.emulatorId, attemptAt, "ROOT_TOO_BROAD", reason, finishedAt)
                }
            }
            remoteChecked -> {
                if (fullCovered) stateStore.markSuccess(SYNC_ALL, finishedAt, attemptAt)
                for (b in checked) stateStore.markSuccess(b.emulatorId, finishedAt, attemptAt)
            }
            // 只巡检没传输：不写 success，避免节奏带撒谎（§9.1.1）
        }

        // 云端存档数回写（v1.56）。放在落状态**之后**：测到的就是"这一轮结束时的云端"，
        // 主页拿到的时间戳不会早于 lastSuccessAt，文案才敢用现在时。
        refreshRemoteCount(aggregate, fullCovered, remoteChecked, finishedAt)
        // 回收站清扫（v1.57）。这是家务，不看本地扫得怎么样，只要这一轮真的连上过云端；
        // 一天最多一次，失败不记时间、不影响结果页
        sweepTrash(remoteChecked, finishedAt)

        val note = when {
            aggregate.blocked > 0 -> aggregate.blockedReason
            !config.autoSyncEnabled && !source.isManual && changed > 0 ->
                "AUTO_OFF：检测到 $changed 个存档有变化（未传输）"
            aggregate.deferred > 0 -> "${aggregate.deferred} 个存档写入中，已延后"
            // 部分目录没读到：整体仍算跑完了，但必须说出来，不能让用户以为全都看过了
            uncheckedRoots in 1 until scanned ->
                "$uncheckedRoots 个存档目录这次打不开，已跳过"
            else -> null
        }
        return RunResult(
            source = source,
            scope = scope,
            decision = decision,
            scannedRoots = scanned,
            changedRoots = changed,
            remoteChecked = remoteChecked,
            reconcile = aggregate,
            uncheckedRoots = uncheckedRoots,
            uncheckedReason = uncheckedReason,
            note = note,
        )
    }

    /**
     * 把"云端一共有几份存档版本"刷新成真话（v1.56）。
     *
     * 三个条件缺一不可：
     * 1. 这一轮是**全量**且所有根都读到了（`fullCovered`）——半轮写回的是个偏小的数；
     * 2. 真的连上过云端（`remoteChecked`）——只巡检的一轮根本不知道云端现在什么样；
     * 3. 云端动过、或者上次测量已经过期（[RemoteCountPolicy]）——整树计数几十个请求，不能每轮都做。
     *
     * 计数失败**不上报**：它只是主页上一行字，不能把一轮成功的同步标成失败。
     */
    private suspend fun refreshRemoteCount(
        aggregate: ReconcileResult,
        fullCovered: Boolean,
        remoteChecked: Boolean,
        at: Long,
    ) {
        val counts = remoteCounts ?: return
        if (!fullCovered || !remoteChecked) return
        val moved = aggregate.uploaded + aggregate.downloaded + aggregate.keptBoth +
            aggregate.pruned + aggregate.quarantined > 0
        val measuredAt = runCatching { counts.measured().measuredAt }.getOrDefault(0L)
        if (!RemoteCountPolicy.shouldRefresh(moved, measuredAt, at)) return
        // 慢速云盘上整树计数可能要好几秒：超时就放弃（下一轮再来），不能把"同步中"拖成无限等待。
        // 取消会一路抛到 Ktor 的请求上，这一轮的上传/下载早已落盘，不会被打断
        withTimeoutOrNull(REMOTE_COUNT_TIMEOUT_MS) {
            runCatching { counts.refresh(at) }
        }
    }

    /**
     * 回收站清扫（v1.57）。
     *
     * 与云端计数不同，这里**不要求全量**：`_trash/` 跟本地扫到几个根无关，
     * 只要这一轮真的和云端通过话（`remoteChecked`）就够了。
     *
     * 失败一律吞掉：清扫删的是用户可能想回滚的旧版，它出问题最多是空间没省下来，
     * 绝不能因此把一轮上传下载都成功的同步标成失败。
     */
    private suspend fun sweepTrash(remoteChecked: Boolean, at: Long) {
        val sweeper = trashSweeper ?: return
        if (!remoteChecked) return
        val last = runCatching { sweeper.lastSweptAt() }.getOrDefault(0L)
        if (!TrashSweepPolicy.shouldSweep(last, at)) return
        // 回收站可能很深（游戏 → 槽位 → 归档版本），比计数更容易超时：
        // 超时就放弃，不写时间戳，下一轮再来
        withTimeoutOrNull(TRASH_SWEEP_TIMEOUT_MS) {
            runCatching { sweeper.sweep(at) }
        }
    }

    private companion object {
        const val SYNC_ALL = "*"
        /**
         * 云端存档数计时的上限（v1.56）。
         *
         * 13 个游戏实测 34 次 PROPFIND，局域网上不到 1 秒；给到 20 秒是给慢速云盘的余量。
         * 超过就放弃：这个数下一轮还能再数，而用户的"同步中"不能无限转。
         */
        const val REMOTE_COUNT_TIMEOUT_MS = 20_000L

        /**
         * 回收站清扫的时限（v1.57）：按层级发若干 PROPFIND，再删最多 50 条。
         * 局域网上一两秒就完了；给到 30 秒是给慢速云盘，超时只是"这次没扫成"。
         */
        const val TRASH_SWEEP_TIMEOUT_MS = 30_000L
    }
}
