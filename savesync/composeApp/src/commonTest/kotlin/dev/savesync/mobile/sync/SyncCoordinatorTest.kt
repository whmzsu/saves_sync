package dev.savesync.mobile.sync

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 协调器编排契约（§5.1 / §5.1.6 / §9.1.1）。
 *
 * 用假端口把"什么时候联网""什么时候落 successAt""AUTO_OFF 下是否还巡检"这些
 * 看不见的状态迁移咬死——它们错了不会崩，只会让 UI 撒谎或悄悄漏同步。
 */
class SyncCoordinatorTest {

    private val t0 = 1_700_000_000_000L

    // ── 假端口 ──────────────────────────────────────────────────────────────────

    private class FakeClock(var now: Long) : Clock {
        override fun nowMillis(): Long = now
        override fun uptimeMillis(): Long = now
    }

    private class FakeReboot : RebootDetector {
        var rebooted = false
        override fun wasReboot(currentUptime: Long): Boolean = rebooted
        override fun markCheck(uptime: Long) = Unit
    }

    /** 云端存档数端口：记下"重数了几次、最后一次写的时刻"，其余什么都不做。 */
    private class FakeCounts(var at: Long, var conflicts: Int = 0) : RemoteCounts {
        var refreshCalls = 0
        var lastWriteAt = 0L
        override suspend fun measured(): RemoteMeasurement = RemoteMeasurement(7, conflicts, at)
        override suspend fun refresh(now: Long): Boolean {
            refreshCalls++
            lastWriteAt = now
            at = now
            return true
        }
    }

    /** 回收站清扫端口：只记"扫了几次、记下的时刻"，好验证一天只扫一次。 */
    private class FakeSweeper(var at: Long = 0L, var ok: Boolean = true) : TrashSweeper {
        var calls = 0
        var writtenAt = 0L
        override suspend fun lastSweptAt(): Long = at
        override suspend fun sweep(now: Long): Boolean {
            calls++
            if (!ok) return false
            writtenAt = now
            at = now
            return true
        }
    }

    private class FakeState : SyncStateStore {
        val rows = mutableMapOf<String, SyncStateSnapshot>()
        val skipped = mutableListOf<Long>()
        override suspend fun get(id: String): SyncStateSnapshot =
            rows[id] ?: SyncStateSnapshot(emulatorId = id)
        override suspend fun allEmulatorIds(): List<String> = rows.keys.toList()
        override suspend fun markLocalCheck(id: String, at: Long) {
            val s = get(id).copy(lastLocalCheckAt = at, updatedAt = at)
            rows[id] = s
        }
        override suspend fun markRemoteCheck(at: Long) {
            rows[SYNC_ALL] = get(SYNC_ALL).copy(lastRemoteCheckAt = at, updatedAt = at)
        }
        override suspend fun markSuccess(id: String, at: Long, attemptAt: Long) {
            rows[id] = get(id).copy(
                lastSuccessAt = at, lastAttemptAt = attemptAt, lastResult = "OK",
                pendingCount = 0, consecutiveFailures = 0, updatedAt = at,
            )
        }
        override suspend fun markFailure(id: String, attemptAt: Long, code: String, message: String, at: Long) {
            rows[id] = get(id).copy(
                lastAttemptAt = attemptAt, lastResult = "FAILED", lastErrorCode = code,
                lastErrorMessage = message, consecutiveFailures = get(id).consecutiveFailures + 1, updatedAt = at,
            )
        }
        override suspend fun markSkipped(at: Long) {
            skipped += at
            rows[SYNC_ALL] = get(SYNC_ALL).copy(lastResult = "SKIPPED", updatedAt = at)
        }
        override suspend fun markClockSkew(at: Long, code: String) {
            rows[SYNC_ALL] = get(SYNC_ALL).copy(lastErrorCode = code, updatedAt = at)
        }
        override suspend fun setPending(id: String, count: Int, at: Long) {
            rows[id] = get(id).copy(pendingCount = count, updatedAt = at)
        }
        private companion object { const val SYNC_ALL = "*" }
    }

    private class Fixture(
        val changed: Boolean = false,
        val stable: Boolean = true,
        val autoEnabled: Boolean = true,
        val periodMinutes: Int = 10,
        val disabled: Set<String> = emptySet(),
        val rootIds: List<String> = listOf("ppsspp", "retroarch"),
        /** 这些 root 这一轮读不到内容（模拟 SD 卡拔出 / 目录被删）。 */
        val uncheckedIds: Set<String> = emptySet(),
        /** `uncheckedIds` 的原因；默认按"目录不见了"（会触发降级）。 */
        val uncheckedCause: UncheckedCause = UncheckedCause.UNREACHABLE,
        /** 这些 root 库里已降级（模拟上一轮巡检降过 / 用户目录坏掉还没修）。 */
        val degradedIds: Set<String> = emptySet(),
        /** 这些 root 目录回来了、恢复探针通过（模拟用户把目录修好了）。 */
        val recoverableIds: Set<String> = emptySet(),
        val now: Long = 1_700_000_000_000L,
        val lastRemoteCheck: Long? = null,
        val lastLocalCheck: Long? = null,
        val reconcileDelayMs: Long = 0,
        val reconcileResult: ReconcileResult = ReconcileResult(uploaded = 1),
        /** 各 root 在对账里要发起的传输事件（v0.3.48 进度测试用；空 = 不传）。 */
        val transfers: Map<String, List<TransferEvent>> = emptyMap(),
        /** 上次测量云端份数的时刻（v1.56）；0 = 从没量过。 */
        val measuredAt: Long = 0L,
        /** 回收站清扫端口（v1.57）；null = 这套夹具不管它。 */
        val sweeper: FakeSweeper? = null,
    ) {
        val clock = FakeClock(now)
        val state = FakeState()
        val resolver = object : RootResolver {
            override suspend fun resolve(scope: SyncScope): List<RootBinding> = when (scope) {
                SyncScope.All -> rootIds.map { binding(it) }
                is SyncScope.Emulator -> rootIds.filter { it == scope.emulatorId }.map { binding(it) }
                is SyncScope.Game -> emptyList()
            }.map {
                if (it.emulatorId in degradedIds) {
                    it.copy(capability = RootCapability.INVALID, note = "目录不存在或无法访问")
                } else {
                    it
                }
            }
        }
        val scanner = object : LocalScanner {
            override suspend fun scan(binding: RootBinding): LocalScan {
                val (reason, cause) = when {
                    binding.emulatorId in uncheckedIds -> "目录不存在或无法访问" to uncheckedCause
                    // 已降级且这轮没救回来：FileLocalScanner 也是拿 note 当原因
                    binding.capability != RootCapability.READ_WRITE ->
                        (binding.note ?: "目录不可写") to UncheckedCause.NOT_WRITABLE
                    else -> null to null
                }
                return LocalScan(
                    rootKey = binding.rootKey,
                    changed = reason == null && changed,
                    stable = stable,
                    slotCount = if (reason == null) 1 else 0,
                    uncheckedReason = reason,
                    cause = cause,
                )
            }
        }
        /** 记录协调器让健康端口做了什么——降级/恢复都是"看不见的状态迁移"，只能这样验。 */
        val degraded = mutableListOf<String>()
        val recovered = mutableListOf<String>()
        val rootHealth = object : RootHealthKeeper {
            override suspend fun markUnreachable(binding: RootBinding, reason: String) {
                degraded += binding.emulatorId
            }

            override suspend fun tryRecover(binding: RootBinding): RootBinding? =
                if (binding.emulatorId in recoverableIds) {
                    recovered += binding.emulatorId
                    binding.copy(capability = RootCapability.READ_WRITE, note = null)
                } else {
                    null
                }
        }
        var reconcileCalls = 0
        val reconciler = object : ProgressAwareReconciler {
            override suspend fun reconcile(binding: RootBinding): ReconcileResult = reconcile(binding) { }

            override suspend fun reconcile(
                binding: RootBinding,
                onTransfer: suspend (TransferEvent) -> Unit,
            ): ReconcileResult {
                reconcileCalls++
                if (reconcileDelayMs > 0) delay(reconcileDelayMs)
                transfers[binding.emulatorId].orEmpty().forEach { onTransfer(it) }
                return reconcileResult
            }
        }
        val config = SyncConfig(periodMinutes, autoEnabled, disabled)

        /**
         * 云端存档数端口（v1.56）。**默认 `measuredAt = 0`（从没量过）**，
         * 于是凡是全量跑通的一轮都会重数一次——这正是"用户第一次配对后同步完就该看到真数字"。
         */
        val counts = FakeCounts(measuredAt)

        fun coordinator() = SyncCoordinator(
            trigger = SyncTrigger(),
            stateStore = state,
            resolver = resolver,
            localScanner = scanner,
            reconciler = reconciler,
            clock = clock,
            reboot = FakeReboot(),
            configProvider = { config },
            rootHealth = rootHealth,
            remoteCounts = counts,
            trashSweeper = sweeper,
        )

        init {
            if (lastRemoteCheck != null || lastLocalCheck != null) {
                state.rows["*"] = SyncStateSnapshot(
                    lastRemoteCheckAt = lastRemoteCheck,
                    lastLocalCheckAt = lastLocalCheck,
                )
            }
        }
    }

    // ── 两段成本模型 ────────────────────────────────────────────────────────────

    @Test
    fun `本地无变化且未到兜底 一次都不联网`() = runBlocking {
        val f = Fixture(
            changed = false,
            lastRemoteCheck = fNow() - 10 * 60_000L,
        )
        val c = f.coordinator()
        val r = c.run(TriggerSource.T2_PERIODIC, SyncScope.All)
        // 周期源需要 period 到期；用 T4a 手动绕过调度判定，专测"无变化不联网"
        val manual = c.run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(0, f.reconcileCalls, "无变化且未到 30 分钟：不应触发 PROPFIND")
        assertFalse(r.remoteChecked)
        assertFalse(manual.remoteChecked)
        // 但本地巡检仍记了时间
        assertTrue(f.state.rows["*"]!!.lastLocalCheckAt != null)
    }

    private fun fNow() = 1_700_000_000_000L

    /**
     * 待确认删除必须**按模拟器分别记**（v1.64）。
     *
     * 之前写的是 `aggregate.pendingDelete`（跨 root 累加后的总数）：两个 root 各 1 个待办，
     * 两张卡却都显示"2 个"——每一行都在报别人的数。真机 K80 上三张卡各挂一个数字，
     * 就是这么来的（一半是真，一半是串号）。
     */
    @Test
    fun `待确认删除按模拟器分别记 不写全局总数`() = runBlocking {
        val f = Fixture(changed = true, reconcileResult = ReconcileResult(pendingDelete = 1))
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(1, f.state.rows["ppsspp"]!!.pendingCount, "每个 root 自己的 1，不是总数 2")
        assertEquals(1, f.state.rows["retroarch"]!!.pendingCount)
    }

    /**
     * 待确认徽标必须能被"问题解决了"清零（2026-12-14 复查）。
     *
     * 清零**不在这条链的 setPending 里**——`pendingDelete > 0` 那一支只会写"有"的情况，
     * `pendingByEmulator` 也只在**真算过**远端比对时才有条目。清零靠的是
     * [SyncStateStore.markSuccess] 实现里的 `pendingCount = 0`：条目重新被认出来后
     * 本轮 `pendingDelete == 0`，落到 `remoteChecked` 分支 → markSuccess → 归零。
     *
     * 这是个**隐式契约**，而且藏在 `.sq` 的 SQL 里：谁为了别的目的把
     * `sqldelight/dev/savesync/mobile/db/SyncState.sq` 的 `markSuccess` 里那半句删掉，
     * 徽标就会永久残留（主页"N 个待确认删除"、点进去是空的，v1.67 那个形态），
     * 而其余用例照样全绿。这两例就是盯着它的。
     */
    @Test
    fun `条目重新被认出后 待确认徽标归零`() = runBlocking {
        val f = Fixture(changed = true, reconcileResult = ReconcileResult(uploaded = 1))
        // 上一轮留下的徽标：当时有两条认不出来的槽位
        f.state.rows["ppsspp"] = SyncStateSnapshot(emulatorId = "ppsspp", pendingCount = 2)
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(0, f.state.rows["ppsspp"]!!.pendingCount, "问题解决后必须归零，不能挂着上一轮的数字")
    }

    /** 反例：失败那轮根本没看全，不能顺手把旧徽标抹成"没问题了"。 */
    @Test
    fun `对账失败时不清掉旧的待确认徽标`() = runBlocking {
        val f = Fixture(
            changed = true,
            reconcileResult = ReconcileResult(failed = 1, errorMessage = "PROPFIND 500"),
        )
        f.state.rows["ppsspp"] = SyncStateSnapshot(emulatorId = "ppsspp", pendingCount = 2)
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(2, f.state.rows["ppsspp"]!!.pendingCount, "失败不说谎：旧徽标留着")
    }

    @Test
    fun `本地有变化 触发对账并落successAt`() = runBlocking {
        val f = Fixture(changed = true)
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(2, f.reconcileCalls, "全量扫两个 root，各对账一次")
        assertTrue(r.remoteChecked)
        assertEquals(2, r.reconcile?.uploaded, "两个 root 各上传 1，累加为 2")
        // 全量成功：'*' 行与两个模拟器行都写 successAt
        assertTrue(f.state.rows["*"]!!.lastSuccessAt != null)
        assertTrue(f.state.rows["ppsspp"]!!.lastSuccessAt != null)
        assertTrue(f.state.rows["retroarch"]!!.lastSuccessAt != null)
    }

    /**
     * v0.3.48：进度句按「检查本机 k/R → 核对 k/R → 上传/下载累计序号」上报。
     * 传输序号跨根累计（上传+下载合并），不声称总数——这是进度口径的全部事实。
     */
    @Test
    fun `进度按根序号与传输累计序号上报`() = runBlocking {
        val f = Fixture(
            changed = true,
            transfers = mapOf(
                "ppsspp" to listOf(
                    TransferEvent(SyncPhase.UPLOAD, "PokemonBlack"),
                    TransferEvent(SyncPhase.DOWNLOAD, "NestedGame"),
                ),
                "retroarch" to listOf(TransferEvent(SyncPhase.UPLOAD, "GoldenSun")),
            ),
        )
        val events = mutableListOf<SyncProgress>()
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All) { events += it }

        assertEquals(
            listOf(
                SyncProgress(SyncPhase.SCAN, rootIndex = 1, rootTotal = 2, emulatorName = "PPSSPP"),
                SyncProgress(SyncPhase.RECONCILE, rootIndex = 1, rootTotal = 2, emulatorName = "PPSSPP"),
                SyncProgress(SyncPhase.UPLOAD, transferOrdinal = 1, slotName = "PokemonBlack"),
                SyncProgress(SyncPhase.DOWNLOAD, transferOrdinal = 2, slotName = "NestedGame"),
                SyncProgress(SyncPhase.SCAN, rootIndex = 2, rootTotal = 2, emulatorName = "RetroArch"),
                SyncProgress(SyncPhase.RECONCILE, rootIndex = 2, rootTotal = 2, emulatorName = "RetroArch"),
                SyncProgress(SyncPhase.UPLOAD, transferOrdinal = 3, slotName = "GoldenSun"),
            ),
            events,
        )
    }

    /**
     * v0.3.49：取消只在**传输发起前**生效。当前传输不受影响、下一份及后续根都不再发起；
     * 不写 markFailure、也不写 markSuccess（没跑完不能谎报全量已同步）。
     */
    @Test
    fun `同步取消在传输边界生效 不记失败也不谎报全量成功`() = runBlocking {
        val f = Fixture(
            changed = true,
            transfers = mapOf(
                "ppsspp" to listOf(
                    TransferEvent(SyncPhase.UPLOAD, "PokemonBlack"),
                    TransferEvent(SyncPhase.DOWNLOAD, "NestedGame"),
                ),
                "retroarch" to listOf(TransferEvent(SyncPhase.UPLOAD, "GoldenSun")),
            ),
        )
        val signal = CancelSignal()
        val events = mutableListOf<SyncProgress>()
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All, signal) { p ->
            events += p
            if (p.phase == SyncPhase.UPLOAD) signal.request()
        }

        assertTrue(r.cancelled)
        assertEquals(1, f.reconcileCalls, "第二个根不该再进入对账")
        assertEquals(1, events.count { it.phase == SyncPhase.UPLOAD || it.phase == SyncPhase.DOWNLOAD })
        assertNull(f.state.rows["*"]!!.lastSuccessAt, "没跑完不能谎报全量成功")
        assertNotEquals("FAILED", f.state.rows["*"]!!.lastResult, "主动停止不是失败")
        // 取消发生在第一个根的对账中途，还没走到 remoteChecked 落位：保守不写，
        // 下一轮同步照常补记，绝不为了"好看"去猜一个连过云端
        assertFalse(r.remoteChecked)
    }

    @Test
    fun `无变化但超过30分钟 兜底对账`() = runBlocking {        val f = Fixture(
            changed = false,
            lastRemoteCheck = 1_700_000_000_000L - 31 * 60_000L,
            now = 1_700_000_000_000L,
        )
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(2, f.reconcileCalls, "30 分钟兜底应对两个 root 各对账一次")
    }

    @Test
    fun `对账失败不写successAt 只写attemptAt`() = runBlocking {
        val f = Fixture(
            changed = true,
            reconcileResult = ReconcileResult(failed = 1, errorMessage = "500"),
        )
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertNull(f.state.rows["*"]!!.lastSuccessAt, "失败绝不能更新 successAt——节奏带会撒谎")
        assertEquals("FAILED", f.state.rows["*"]!!.lastResult)
        assertEquals(1, f.state.rows["*"]!!.consecutiveFailures)
    }

    // ── AUTO_OFF（§5.1.6）──────────────────────────────────────────────────────

    @Test
    fun `AUTO_OFF下自动源只巡检不传输 手动源仍传输`() = runBlocking {
        val f = Fixture(changed = true, autoEnabled = false)
        val c = f.coordinator()
        val auto = c.run(TriggerSource.T2_PERIODIC, SyncScope.All)
        assertEquals(0, f.reconcileCalls, "AUTO_OFF：自动源不许联网传输")
        assertTrue(auto.scannedRoots > 0, "但本地巡检照做——关的是传输不是知情")
        assertTrue(f.state.rows["*"]!!.lastLocalCheckAt != null)
        assertNull(f.state.rows["*"]!!.lastSuccessAt, "AUTO_OFF 未传输，不能更新 successAt")

        val manual = c.run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("ppsspp"))
        assertEquals(1, f.reconcileCalls, "手动同步永不受总闸影响")
        assertTrue(manual.remoteChecked)
    }

    @Test
    fun `AUTO_OFF检出变化给出横幅提示`() = runBlocking {
        val f = Fixture(changed = true, autoEnabled = false)
        val r = f.coordinator().run(TriggerSource.T1_STARTUP, SyncScope.All)
        assertEquals(2, r.changedRoots)
        assertTrue(r.note!!.contains("AUTO_OFF"))
    }

    // ── 单飞 + 抢占（§5.1.1）───────────────────────────────────────────────────

    @Test
    fun `并发手动同步单飞 不会两个同时在跑`() = runBlocking {
        val f = Fixture(changed = true, reconcileDelayMs = 60)
        val c = f.coordinator()
        val a = async { c.run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All) }
        delay(10)
        val b = async { c.run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("ppsspp")) }
        awaitAll(a, b)
        // T4b 被进行中的全量覆盖 → SKIPPED，不重复跑
        assertEquals(SyncTrigger.Outcome.SKIP, b.await().decision.outcome)
        assertTrue(f.reconcileCalls >= 2, "全量仍要对两个 root 对账")
    }

    @Test
    fun `scope只收窄扫描的root 合并与状态流程不变`() = runBlocking {
        val f = Fixture(changed = true)
        val r = f.coordinator().run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("retroarch"))
        assertEquals(1, r.scannedRoots, "单模拟器只扫自己那一个 root")
        assertEquals(1, f.reconcileCalls)
        // 单模拟器成功：'*' 行不动（不能谎报全量已同步）
        assertNull(f.state.rows["*"]!!.lastSuccessAt)
        assertTrue(f.state.rows["retroarch"]!!.lastSuccessAt != null)
    }

    @Test
    fun `单个模拟器禁用自动同步 全量时跳过它`() = runBlocking {
        val f = Fixture(changed = true, disabled = setOf("retroarch"))
        val r = f.coordinator().run(TriggerSource.T2_PERIODIC, SyncScope.All)
        // T2 需要周期到期：lastLocalCheck=null → never-checked，会跑
        assertEquals(1, r.scannedRoots, "被禁用的模拟器不参与自动同步")
        assertEquals(1, f.reconcileCalls)
    }

    @Test
    fun `文件写入中DEFERRED 本轮不传输下轮可重试`() = runBlocking {
        val f = Fixture(changed = true, stable = false)
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(0, f.reconcileCalls)
        assertEquals(2, r.reconcile?.deferred)
    }

    @Test
    fun `CLOCK_SKEW落码 周期从未来拉回也会跑`() = runBlocking {
        val f = Fixture(periodMinutes = 10, lastLocalCheck = fNow() + 5_000L)
        val r = f.coordinator().run(TriggerSource.T2_PERIODIC, SyncScope.All)
        assertEquals(SyncTrigger.Outcome.RUN, r.decision.outcome)
        assertTrue(r.decision.clockSkew)
        assertEquals("CLOCK_SKEW", f.state.rows["*"]!!.lastErrorCode)
    }

    @Test
    fun `周期未到 自动源不跑 状态不变`() = runBlocking {
        val f = Fixture(periodMinutes = 10, lastLocalCheck = fNow() - 60_000L)
        val r = f.coordinator().run(TriggerSource.T2_PERIODIC, SyncScope.All)
        assertEquals(SyncTrigger.Outcome.SKIP, r.decision.outcome)
        assertEquals(0, f.reconcileCalls)
        assertEquals(0, r.scannedRoots)
    }

    // ── 目录读不到 ≠ 没有变化（§4.4 第五态的反面）──────────────────────────────

    @Test
    fun `所有目录都打不开时 不联网不上传 也不算成功`() = runBlocking {
        val f = Fixture(uncheckedIds = setOf("ppsspp", "retroarch"))
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(2, r.scannedRoots, "两个根都尝试过了")
        assertEquals(2, r.uncheckedRoots)
        assertTrue(r.checkedNothing, "一个根都没读到内容")
        assertEquals(0, f.reconcileCalls, "目录读不到绝不能进远端对账——会被当成'本地全删了'")
        assertFalse(r.remoteChecked)
        // 关键：不能落 success，否则节奏带会说'刚同步过'
        assertNull(f.state.rows["*"]!!.lastSuccessAt, "没读到内容不算成功")
        assertNull(r.note, "全不可用时由结果页独立态说明，不靠 note")
    }

    @Test
    fun `部分目录打不开时 其余照常对账并报出跳过数`() = runBlocking {
        val f = Fixture(changed = true, uncheckedIds = setOf("retroarch"))
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(2, r.scannedRoots)
        assertEquals(1, r.uncheckedRoots)
        assertFalse(r.checkedNothing, "还有一个根是好的，这次同步确实跑了")
        assertEquals(1, f.reconcileCalls, "只对可读的那个根对账")
        assertEquals("1 个存档目录这次打不开，已跳过", r.note)

        assertTrue(f.state.rows["ppsspp"]!!.lastSuccessAt != null, "读到的根照常记成功")
        // 真机实测踩到过：这里若不筛 checked，主页会给打不开的目录显示"已同步、
        // 刚刚"，用户以为它刚同步过——比结果页说错更隐蔽
        assertNull(f.state.rows["retroarch"]!!.lastSuccessAt, "没检查过的根不许记成功")
        assertNull(f.state.rows["*"]!!.lastSuccessAt, "还有根没读到，就不是全量成功")
    }

    @Test
    fun `单模拟器同步时该目录打不开 结果标记为未检查`() = runBlocking {
        val f = Fixture(changed = true, uncheckedIds = setOf("ppsspp"))
        val r = f.coordinator().run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("ppsspp"))

        assertEquals(1, r.scannedRoots)
        assertEquals(1, r.uncheckedRoots)
        assertTrue(r.checkedNothing)
        assertEquals(0, f.reconcileCalls)
        assertNull(f.state.rows["ppsspp"]?.lastSuccessAt)
    }

    // ── v1.23：巡检顺带修目录健康 ────────────────────────────────────────────────

    @Test
    fun `目录读不到时把库里那行降级`() = runBlocking {
        val f = Fixture(changed = true, uncheckedIds = setOf("retroarch"))
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(listOf("retroarch"), f.degraded, "读不到的根要就地降级，否则主页会一直给它绿点")
        assertEquals(emptyList(), f.recovered, "好好的根不该被送进恢复探针")
    }

    @Test
    fun `不可写与无适配器不触发降级`() = runBlocking {
        // 不可写：库里早就是这样，再写一遍是空转
        val readOnly = Fixture(uncheckedIds = setOf("retroarch"), uncheckedCause = UncheckedCause.NOT_WRITABLE)
        readOnly.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(emptyList(), readOnly.degraded, "已降级的根不该被反复写库")

        // 无适配器：配置问题，跟用户的目录没关系
        val noAdapter = Fixture(uncheckedIds = setOf("retroarch"), uncheckedCause = UncheckedCause.NO_ADAPTER)
        noAdapter.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(
            emptyList(),
            noAdapter.degraded,
            "适配器没注册就把用户的存档目录标成坏的——这是最不该犯的错误",
        )
    }

    @Test
    fun `已降级的根目录回来了 本轮直接参与同步`() = runBlocking {
        val f = Fixture(changed = true, degradedIds = setOf("ppsspp"), recoverableIds = setOf("ppsspp"))
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(listOf("ppsspp"), f.recovered, "目录回来了就该重探，不能等下次重启")
        assertEquals(0, r.uncheckedRoots, "救回来的根这一轮就是可读的")
        assertEquals(2, f.reconcileCalls, "恢复的根与本来正常的根都要对账")
        assertEquals(emptyList(), f.degraded)
        assertTrue(f.state.rows["ppsspp"]!!.lastSuccessAt != null, "恢复后照常记成功")
    }

    @Test
    fun `已降级的根目录还没回来 保持降级且不记成功`() = runBlocking {
        val f = Fixture(changed = true, degradedIds = setOf("ppsspp"))
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(emptyList(), f.recovered, "恢复探针没通过就保持原样")
        assertEquals(1, r.uncheckedRoots)
        assertFalse(r.checkedNothing, "另一个根是好的，这次同步确实跑了")
        assertNull(f.state.rows["ppsspp"]!!.lastSuccessAt, "没读到的根不许记成功")
        assertEquals(
            emptyList(),
            f.degraded,
            "已经是降级态，不该每轮都重写一遍库",
        )
    }

    // ── v1.56：云端存档数回写 ───────────────────────────────────────────────────

    @Test
    fun `全量同步动过云端就重数一次 时间戳不早于这次成功`() = runBlocking {
        val f = Fixture(changed = true, measuredAt = fNow() - 60_000L)
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(1, f.counts.refreshCalls, "上传过就必须重数——否则主页那个数是旧账")
        assertEquals(fNow(), f.counts.lastWriteAt)
        // 写回的时刻不能早于 lastSuccessAt，否则 CloudLineText 会把它当"过期"显示成过去时
        assertTrue(f.counts.lastWriteAt >= f.state.rows["*"]!!.lastSuccessAt!!)
    }

    @Test
    fun `单模拟器同步不重数 总数不是它一个说了算`() = runBlocking {
        val f = Fixture(changed = true)
        f.coordinator().run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("ppsspp"))
        assertEquals(0, f.counts.refreshCalls, "半轮写回去的是个偏小的数，比旧数字更糟")
    }

    @Test
    fun `有目录打不开时不重数`() = runBlocking {
        val f = Fixture(changed = true, uncheckedIds = setOf("retroarch"))
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        assertEquals(0, f.counts.refreshCalls, "这一轮不是全量")
    }

    @Test
    fun `云端没动过且测量还新鲜 不重数`() = runBlocking {
        val f = Fixture(
            changed = false,
            lastRemoteCheck = fNow() - 31 * 60_000L, // 30 分钟兜底，会真的去对账
            reconcileResult = ReconcileResult(),
            measuredAt = fNow() - 60 * 60_000L,      // 1 小时前刚数过
        )
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertTrue(r.remoteChecked, "兜底对账确实联网了")
        assertEquals(0, f.counts.refreshCalls, "没变化时整树计数（几十个请求）不该每轮都做")
    }

    @Test
    fun `云端没动过但测量过期 6 小时也重数一次`() = runBlocking {
        val f = Fixture(
            changed = false,
            lastRemoteCheck = fNow() - 31 * 60_000L,
            reconcileResult = ReconcileResult(),
            measuredAt = fNow() - 7 * 60 * 60_000L,
        )
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(1, f.counts.refreshCalls, "另一台设备传过档本机看不见，只能定期重数")
    }

    // ---------------------------------------------------------------- 回收站清扫（v1.57）

    @Test
    fun `全量同步后清一次回收站 并记下时刻`() = runBlocking {
        val sweeper = FakeSweeper()
        val f = Fixture(changed = true, sweeper = sweeper)
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(1, sweeper.calls)
        assertEquals(fNow(), sweeper.writtenAt, "记的必须是这一轮结束的时刻，不是开始时刻")
    }

    @Test
    fun `一天之内不重复扫回收站`() = runBlocking {
        val sweeper = FakeSweeper(at = fNow() - 60 * 60_000L)
        val f = Fixture(changed = true, sweeper = sweeper)
        f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(0, sweeper.calls, "一小时前刚扫过，没必要每轮同步都按层级 PROPFIND 一遍")
    }

    @Test
    fun `清扫失败不影响同步结果`() = runBlocking {
        val sweeper = FakeSweeper(ok = false)
        val f = Fixture(changed = true, sweeper = sweeper)
        val r = f.coordinator().run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)

        assertEquals(1, sweeper.calls)
        assertTrue(r.remoteChecked)
        assertTrue(
            f.state.rows["*"]!!.lastSuccessAt != null,
            "家务（回收站）失败不能把一轮上传下载都成功的同步标成失败",
        )
    }
}

private fun binding(id: String) = RootBinding(
    emulatorId = id,
    rootKey = "memstick",
    path = "/sdcard/Documents/PSP",
    displayPath = "Documents/PSP",
    source = RootSource.USER_SELECTED,
    capability = RootCapability.READ_WRITE,
)
