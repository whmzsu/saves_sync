package dev.savesync.mobile.ui

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.sync.RootCandidate
import dev.savesync.mobile.sync.ScanReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 扫描确认页的状态与逻辑（UI §4.6）。
 *
 * 与 Compose 解耦，纯 Kotlin 可单测——这里有三条产品判断，写错了界面照样"看起来正常"：
 * 1. 不可用的根**不能选中**（探针失败还存进去 = 以后每轮同步都在这失败）
 * 2. 只有 [ScanReport.autoConfirm] 非空才自动确认，且必须留痕（用户要能看出来"已经替我确认了"）
 * 3. 保存时只提交"可用且被选中"的，一条都没有要明确告诉用户，不能静默返回
 */
data class ScanUiState(
    val loading: Boolean = true,
    val report: ScanReport? = null,
    val error: String? = null,
    /** 选中的根，key 见 [ScanController.keyOf]。 */
    val selected: Set<String> = emptySet(),
    /** 自动确认的条数（0 = 没有自动确认）。 */
    val autoConfirmed: Int = 0,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val message: String? = null,
) {
    val selectableCount: Int get() = report?.usableCount ?: 0
    val selectedCount: Int get() = selected.size
}

class ScanController(
    private val scanner: suspend () -> ScanReport,
    private val confirmer: suspend (List<RootBinding>) -> Int,
) {

    private val _state = MutableStateFlow(ScanUiState())
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    suspend fun start() {
        _state.value = ScanUiState(loading = true)
        val report = runCatching { scanner() }.getOrElse {
            _state.value = ScanUiState(loading = false, error = it.message ?: "扫描失败")
            return
        }
        // 默认全选可用根：用户的预期是"扫到的就是要用的"，取消比逐个勾选成本低
        val selectable = report.emulators
            .flatMap { it.usableRoots }
            .map { keyOf(it.binding) }
            .toSet()
        _state.value = ScanUiState(loading = false, report = report, selected = selectable)

        // §4.6 简化路径：单模拟器单路径且可信 → 直接确认，但必须告诉用户"已替你确认"
        val auto = report.autoConfirm
        if (auto != null) {
            val n = runCatching { confirmer(listOf(auto)) }.getOrDefault(0)
            if (n > 0) {
                _state.value = _state.value.copy(
                    autoConfirmed = n,
                    message = "已自动确认 1 个目录（只找到一个可信路径），可取消后重新选择",
                )
            }
        }
    }

    fun toggle(binding: RootBinding) {
        val key = keyOf(binding)
        val current = _state.value
        // 不可用根不允许选中（UI 上也不给点，这里是第二道闸）
        val usable = current.report?.emulators
            ?.flatMap { it.usableRoots }
            ?.any { keyOf(it.binding) == key } == true
        if (!usable) return
        val next = if (key in current.selected) current.selected - key else current.selected + key
        _state.value = current.copy(selected = next, message = null)
    }

    fun toggleAll(emulatorId: String, select: Boolean) {
        val current = _state.value
        val keys = current.report?.emulators
            ?.firstOrNull { it.adapterId == emulatorId }
            ?.usableRoots
            ?.map { keyOf(it.binding) }
            ?.toSet()
            ?: return
        val next = if (select) current.selected + keys else current.selected - keys
        _state.value = current.copy(selected = next, message = null)
    }

    /** 返回是否保存成功；失败原因写进 [ScanUiState.message]，UI 直接显示。 */
    suspend fun save(): Boolean {
        val current = _state.value
        val report = current.report ?: return false
        val chosen = report.emulators
            .flatMap { it.usableRoots }
            .filter { keyOf(it.binding) in current.selected }
            .map { it.binding }

        if (chosen.isEmpty()) {
            _state.value = current.copy(message = "请至少选择一个可用的存档目录")
            return false
        }

        _state.value = current.copy(saving = true, message = null)
        val written = runCatching { confirmer(chosen) }.getOrElse {
            _state.value = _state.value.copy(saving = false, message = it.message ?: "保存失败")
            return false
        }
        _state.value = _state.value.copy(
            saving = false,
            saved = written > 0,
            message = if (written > 0) "已启用 $written 个目录" else "没有目录被保存（探针均未通过）",
        )
        return written > 0
    }

    /** 供 UI 显示"已启用"：本次扫描里已经 ACTIVE 的根。 */
    fun isAlreadyActive(c: RootCandidate): Boolean = c.alreadyActive

    companion object {
        fun keyOf(b: RootBinding) = "${b.emulatorId}|${b.rootKey}|${b.path}"
    }
}
