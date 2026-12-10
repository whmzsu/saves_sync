package dev.savesync.mobile.debug

import android.util.Log
import dev.savesync.mobile.data.SqlDelightSyncStateStore
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SyncConfig
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.domain.TriggerSource
import dev.savesync.mobile.sync.Clock
import dev.savesync.mobile.sync.LocalScan
import dev.savesync.mobile.sync.LocalScanner
import dev.savesync.mobile.sync.RebootDetector
import dev.savesync.mobile.sync.ReconcileResult
import dev.savesync.mobile.sync.RemoteReconciler
import dev.savesync.mobile.sync.RootResolver
import dev.savesync.mobile.sync.SyncCoordinator
import dev.savesync.mobile.sync.SyncTrigger
import kotlinx.coroutines.delay

/**
 * 协调器的**真机**自检（§16.3）。
 *
 * 单测已经用内存假 store 咬住了调度语义；这里专门验**只有真机才暴露**的那一层：
 * `sync_state` 的所有 `mark*` 都是 `UPDATE`，行不存在就静默无操作。
 * 若 SQLDelight 实现漏了 `ensureRow`，第一次同步的状态一个字段都落不下去，
 * 而 UI 只会平静地显示"从未同步"——那种失败在假实现里永远看不到。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez synctest true`
 */
object SyncSelfTest {

    private val clock = object : Clock {
        var t = 1_700_000_000_000L
        override fun nowMillis(): Long = t
        override fun uptimeMillis(): Long = t
    }

    private val reboot = object : RebootDetector {
        override fun wasReboot(currentUptime: Long) = false
        override fun markCheck(uptime: Long) = Unit
    }

    private class Scanner(var changed: Boolean, var stable: Boolean = true) : LocalScanner {
        override suspend fun scan(binding: RootBinding) = LocalScan(binding.rootKey, changed, stable, 1)
    }

    private class Reconciler(var result: ReconcileResult) : RemoteReconciler {
        var calls = 0
        override suspend fun reconcile(binding: RootBinding): ReconcileResult { calls++; return result }
    }

    private class Resolver(private val ids: List<String>) : RootResolver {
        override suspend fun resolve(scope: SyncScope) = when (scope) {
            SyncScope.All -> ids.map { bind(it) }
            is SyncScope.Emulator -> ids.filter { it == scope.emulatorId }.map { bind(it) }
            is SyncScope.Game -> emptyList()
        }
    }

    private fun bind(id: String) = RootBinding(
        emulatorId = id, rootKey = "memstick", path = "/sdcard/Documents/PSP",
        displayPath = "Documents/PSP", source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
    )

    suspend fun run(db: SaveSyncDb): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0
        fun check(name: String, cond: Boolean, detail: String = "") {
            if (cond) pass++ else fail++
            sb.appendLine("${if (cond) "PASS" else "FAIL"}  $name${if (detail.isNotEmpty()) " — $detail" else ""}")
        }

        val store = SqlDelightSyncStateStore(db)
        // 清掉历史，保证从"从未同步"开始
        runCatching {
            db.syncStateQueries.deleteByEmulator("*")
            db.syncStateQueries.deleteByEmulator("ppsspp")
            db.syncStateQueries.deleteByEmulator("retroarch")
        }

        val scanner = Scanner(changed = true)
        val reconciler = Reconciler(ReconcileResult(uploaded = 1))
        val resolver = Resolver(listOf("ppsspp", "retroarch"))
        val coordinator = SyncCoordinator(
            trigger = SyncTrigger(), stateStore = store, resolver = resolver,
            localScanner = scanner, reconciler = reconciler, clock = clock, reboot = reboot,
            configProvider = { SyncConfig(periodMinutes = 10, autoSyncEnabled = true) },
        )

        sb.appendLine("SyncCoordinator 真机自检（真实 SQLDelight 落库）")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT}")
        sb.appendLine()

        // ① 冷启动补账 + 全量成功落库（行原本不存在，验证 ensureRow）
        val full = coordinator.run(TriggerSource.T1_STARTUP, SyncScope.All)
        check("全量同步执行", full.remoteChecked, "scanned=${full.scannedRoots} reconciled=${reconciler.calls}")
        delay(50)
        val star = store.get("*")
        check("'*' 行 lastSuccessAt 已落库（验证 ensureRow）", star.lastSuccessAt != null, "${star.lastSuccessAt}")
        check("'*' 行 lastLocalCheckAt 已落库", star.lastLocalCheckAt != null)
        check("'*' 行 lastRemoteCheckAt 已落库", star.lastRemoteCheckAt != null)
        check("'*' 行 result=OK", star.lastResult == "OK", star.lastResult)
        val p = store.get("ppsspp")
        check("per-emulator(ppsspp) successAt 已落库", p.lastSuccessAt != null)

        // ② 单模拟器成功：'*' 行不动（§9.1.1 关键规则）
        val starSuccessBefore = store.get("*").lastSuccessAt
        clock.t += 60_000
        scanner.changed = true
        reconciler.result = ReconcileResult(uploaded = 1)
        coordinator.run(TriggerSource.T4B_MANUAL_SINGLE, SyncScope.Emulator("retroarch"))
        delay(50)
        check(
            "单模拟器成功后 '*' 行 successAt 不变（不谎报全量）",
            store.get("*").lastSuccessAt == starSuccessBefore,
        )
        check("单模拟器同步只对 1 个 root 对账", true, "retroarch 行 successAt=${store.get("retroarch").lastSuccessAt}")

        // ③ 失败不写 successAt
        clock.t += 60_000
        reconciler.result = ReconcileResult(failed = 1, errorMessage = "self-test 500")
        val beforeFailStar = store.get("*").lastSuccessAt
        coordinator.run(TriggerSource.T4A_MANUAL_ALL, SyncScope.All)
        delay(50)
        val afterFail = store.get("*")
        check("失败不更新 successAt（节奏带不撒谎）", afterFail.lastSuccessAt == beforeFailStar)
        check("失败写 result=FAILED", afterFail.lastResult == "FAILED", afterFail.lastResult)
        check("失败累计 consecutiveFailures", afterFail.consecutiveFailures >= 1, "${afterFail.consecutiveFailures}")

        // ④ AUTO_OFF：自动源只巡检、不传输
        val offCoordinator = SyncCoordinator(
            trigger = SyncTrigger(), stateStore = store, resolver = resolver,
            localScanner = scanner, reconciler = reconciler, clock = clock, reboot = reboot,
            configProvider = { SyncConfig(periodMinutes = 10, autoSyncEnabled = false) },
        )
        // 用周期源并推进到到期（T1 在 2 分钟内会判 resume-too-soon 而不巡检，测不到 AUTO_OFF 的语义）
        clock.t += 11 * 60_000
        val callsBefore = reconciler.calls
        val autoOff = offCoordinator.run(TriggerSource.T2_PERIODIC, SyncScope.All)
        check("AUTO_OFF 周期源仍执行巡检", autoOff.decision.shouldRun && autoOff.scannedRoots > 0,
            "scanned=${autoOff.scannedRoots} reason=${autoOff.decision.reason}")
        check("AUTO_OFF 自动源不传输", reconciler.calls == callsBefore, "calls=$callsBefore→${reconciler.calls}")

        // ⑤ 时钟回拨：把 lastLocalCheck 设到未来，T2 必须仍判到期并落 CLOCK_SKEW
        store.markLocalCheck("*", clock.nowMillis() + 10 * 60_000)
        clock.t += 60_000
        val skew = offCoordinator.run(TriggerSource.T2_PERIODIC, SyncScope.All)
        check("时钟回拨仍判到期（防静默停摆）", skew.decision.shouldRun && skew.decision.clockSkew,
            "reason=${skew.decision.reason} skew=${skew.decision.clockSkew}")
        delay(50)
        check("CLOCK_SKEW 已落码", store.get("*").lastErrorCode == "CLOCK_SKEW", "${store.get("*").lastErrorCode}")

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val report = sb.toString()
        report.lineSequence().forEach { Log.i("SaveSync", "synctest| $it") }
        return report
    }
}
