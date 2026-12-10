package dev.savesync.mobile.ui

import dev.savesync.mobile.sync.LocalPresence
import dev.savesync.mobile.sync.PullItem
import dev.savesync.mobile.sync.PullOutcome
import dev.savesync.mobile.sync.PullPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 换机恢复页的状态与逻辑（UI §4.9「新设备接入」）。
 *
 * 三条产品判断写在这里（与 Compose 解耦，可单测）：
 * 1. **默认只勾"本地没有"的**。已存在的一律默认不勾——覆盖别人的档必须是人主动勾。
 * 2. **不可选中的项点了也没反应**：同意的动作只针对"有明确去处"的条目。
 * 3. **一个都没勾时明确提示**，不发请求、不发布清单（空操作不该往云端写东西）。
 */
data class RestoreUiState(
    val loading: Boolean = true,
    val plan: PullPlan? = null,
    val error: String? = null,
    val selected: Set<String> = emptySet(),
    val pulling: Boolean = false,
    val outcome: PullOutcome? = null,
    val message: String? = null,
) {
    val selectedCount: Int get() = selected.size
    val canRestore: Boolean get() = plan != null && !pulling && !loading && selected.isNotEmpty()
    val finished: Boolean get() = outcome != null
}

class RestoreController(
    private val planner: suspend () -> Result<PullPlan>,
    private val puller: suspend (PullPlan, Set<String>) -> PullOutcome,
) {

    private val _state = MutableStateFlow(RestoreUiState())
    val state: StateFlow<RestoreUiState> = _state.asStateFlow()

    suspend fun start() {
        _state.value = RestoreUiState(loading = true)
        planner().fold(
            onSuccess = { plan ->
                _state.value = if (plan.guardMessage != null) {
                    // 整体被拦（云端槽位数异常）时不显示成一堆"不可恢复的项"：
                    // 列表是空的，用户会以为云端真没东西。走 error 位，原样展示原因。
                    RestoreUiState(loading = false, plan = plan, error = plan.guardMessage)
                } else {
                    RestoreUiState(
                        loading = false,
                        plan = plan,
                        selected = plan.defaultSelection,
                        message = when {
                            plan.items.isEmpty() -> "云端还没有可恢复的存档"
                            plan.items.all { it.problem != null } -> "云端有存档，但没有一个能落到本机（先扫描确认目录）"
                            else -> null
                        },
                    )
                }
            },
            onFailure = {
                _state.value = RestoreUiState(loading = false, error = it.message ?: "读取云端清单失败")
            },
        )
    }

    fun toggle(key: String) {
        val current = _state.value
        val plan = current.plan ?: return
        val item = plan.items.firstOrNull { it.key == key } ?: return
        if (!item.selectable) return
        val next = if (key in current.selected) current.selected - key else current.selected + key
        _state.value = current.copy(selected = next, message = null)
    }

    /** 按模拟器整组勾选（列表里一个模拟器可能十几个游戏，逐个点太累）。 */
    fun toggleGroup(emulatorName: String, select: Boolean) {
        val current = _state.value
        val plan = current.plan ?: return
        val keys = plan.items
            .filter { it.emulatorName == emulatorName && it.selectable }
            .map { it.key }
            .toSet()
        if (keys.isEmpty()) return
        val next = if (select) current.selected + keys else current.selected - keys
        _state.value = current.copy(selected = next, message = null)
    }

    /** 返回是否全部成功；失败明细留在 [RestoreUiState.outcome]。 */
    suspend fun restore(): Boolean {
        val current = _state.value
        val plan = current.plan ?: return false
        if (current.selected.isEmpty()) {
            _state.value = current.copy(message = "请至少勾选一个存档")
            return false
        }
        _state.value = current.copy(pulling = true, message = null)
        val outcome = runCatching { puller(plan, current.selected) }.getOrElse {
            _state.value = _state.value.copy(
                pulling = false,
                message = it.message ?: "恢复失败",
            )
            return false
        }
        _state.value = _state.value.copy(
            pulling = false,
            outcome = outcome,
            selected = emptySet(),
            message = when {
                outcome.downloaded == 0 && outcome.failed == 0 -> "没有恢复到任何存档"
                outcome.clean -> "已恢复 ${outcome.downloaded} 个存档"
                else -> "恢复了 ${outcome.downloaded} 个，${outcome.failed} 个失败"
            },
        )
        // 列表跟着事实走：不重扫的话，恢复完这一行还写着"本地没有"——
        // 用户会以为没成功（结果提示与列表自相矛盾）。重扫失败就保留旧列表，不清空。
        // 重扫被守卫拦下（guardMessage）也不覆盖：那条消息比"恢复完成"更重要。
        runCatching { planner().getOrThrow() }.getOrNull()
            ?.takeIf { it.guardMessage == null }
            ?.let { fresh ->
                _state.value = _state.value.copy(plan = fresh, selected = fresh.defaultSelection)
            }
        return outcome.clean
    }

    companion object {
        fun statusText(item: PullItem): String = when {
            item.problem != null -> item.problem
            item.local == LocalPresence.MISSING -> "云端有 · 本地没有"
            item.local == LocalPresence.SAME -> "已一致"
            item.local == LocalPresence.DIFFERENT -> "本地已有不同版本（勾选会覆盖，会留 .bak）"
            else -> "本地读不出来"
        }
    }
}
