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
        val now: Long = 1_700_000_000_000L,
        val lastRemoteCheck: Long? = null,
        val lastLocalCheck: Long? = null,
        val reconcileDelayMs: Long = 0,
        val reconcileResult: ReconcileResult = ReconcileResult(uploaded = 1),
    ) {
        val clock = FakeClock(now)
        val state = FakeState()
        val resolver = object : RootResolver {
            override suspend fun resolve(scope: SyncScope): List<RootBinding> = when (scope) {
                SyncScope.All -> rootIds.map { binding(it) }
                is SyncScope.Emulator -> rootIds.filter { it == scope.emulatorId }.map { binding(it) }
                is SyncScope.Game -> emptyList()
            }
        }
        val scanner = object : LocalScanner {
            override suspend fun scan(binding: RootBinding) =
                LocalScan(binding.rootKey, changed, stable, slotCount = 1)
        }
        var reconcileCalls = 0
        val reconciler = object : RemoteReconciler {
            override suspend fun reconcile(binding: RootBinding): ReconcileResult {
                reconcileCalls++
                if (reconcileDelayMs > 0) delay(reconcileDelayMs)
                return reconcileResult
            }
        }
        val config = SyncConfig(periodMinutes, autoEnabled, disabled)

        fun coordinator() = SyncCoordinator(
            trigger = SyncTrigger(),
            stateStore = state,
            resolver = resolver,
            localScanner = scanner,
            reconciler = reconciler,
            clock = clock,
            reboot = FakeReboot(),
            configProvider = { config },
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

    @Test
    fun `无变化但超过30分钟 兜底对账`() = runBlocking {
        val f = Fixture(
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
}

private fun binding(id: String) = RootBinding(
    emulatorId = id,
    rootKey = "memstick",
    path = "/sdcard/Documents/PSP",
    displayPath = "Documents/PSP",
    source = RootSource.USER_SELECTED,
    capability = RootCapability.READ_WRITE,
)
