package dev.savesync.mobile.ui

import dev.savesync.mobile.sync.PendingEntry
import dev.savesync.mobile.sync.PendingReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「待确认删除」页的状态（v1.67）。
 *
 * 三条产品判断写在这里（与 Compose 解耦，可单测）：
 * 1. **云端版本不知道时不给清理入口**（`cloudVersions == -1`）：断网时把"不知道"当"没有"，
 *    清掉的可能是唯一一份云端副本的索引。
 * 2. **清理只删记录**。它不是"删存档"，所以不进确认流里的那些备份动作，也不碰任何文件。
 * 3. **一次清理只清云端没有版本的**：有版本的条目走「从云端恢复」，两条路不能混在一个按钮里。
 */
data class PendingUiState(
    val loading: Boolean = true,
    val report: PendingReport? = null,
    val clearing: Boolean = false,
    val error: String? = null,
    val message: String? = null,
) {
    val entries: List<PendingEntry> get() = report?.entries.orEmpty()

    /** 可以只清记录的条目（文件还在的那种也算，见 `PendingEntry.canClearRecord`）。 */
    val clearable: List<PendingEntry> get() = report?.clearableRecords.orEmpty()

    /** 云端有版本：只能恢复，不能清。 */
    val restorable: List<PendingEntry> get() = entries.filter { it.hasCloudCopy }

    val isEmpty: Boolean get() = !loading && entries.isEmpty() && (report?.missingRoots?.isEmpty() ?: true)
}

class PendingController(
    /** 每次进页都重新读一遍事实表；清理之后也要靠它重读。 */
    private val loader: suspend () -> PendingReport,
    private val clearer: suspend (List<PendingEntry>) -> Unit,
) {

    private val _state = MutableStateFlow(PendingUiState())
    val state: StateFlow<PendingUiState> = _state.asStateFlow()

    suspend fun start() {
        _state.value = PendingUiState(loading = true)
        load(keepMessage = null)
    }

    /** 清一条。云端有版本的条目直接忽略（界面本就不该给这个按钮）。 */
    suspend fun clear(entry: PendingEntry) {
        if (!entry.canClearRecord) return
        clearMany(listOf(entry))
    }

    /** 清掉所有可清理的条目（同一批一次落库）。 */
    suspend fun clearAllClearable() {
        val targets = _state.value.clearable
        if (targets.isEmpty()) return
        clearMany(targets)
    }

    private suspend fun clearMany(targets: List<PendingEntry>) {
        if (targets.isEmpty()) return
        _state.value = _state.value.copy(clearing = true, message = null)
        val failure = runCatching { clearer(targets) }.exceptionOrNull()
        if (failure != null) {
            _state.value = _state.value.copy(
                clearing = false,
                message = "清理失败：${failure.message ?: "原因未记录"}",
            )
            return
        }
        load(keepMessage = "已清理 ${targets.size} 条记录（本地与云端的存档文件都没有动）")
    }

    private suspend fun load(keepMessage: String?) {
        val result = runCatching { loader() }
        val value = result.fold(
            onSuccess = { report ->
                PendingUiState(
                    loading = false,
                    report = report,
                    message = keepMessage ?: if (!report.cloudAvailable) {
                        // 云盘没连时整页仍然可用（能看见有哪些），但不能清：
                        // 版本数全是 -1，清掉有可能是唯一副本的那个槽位的记录
                        "云端版本数未知（云盘未连接或密码失效），先连接再清理"
                    } else {
                        null
                    },
                )
            },
            onFailure = {
                PendingUiState(loading = false, error = it.message ?: "读取待确认列表失败")
            },
        )
        _state.value = value
    }
}
