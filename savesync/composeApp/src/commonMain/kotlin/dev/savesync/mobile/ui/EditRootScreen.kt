package dev.savesync.mobile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 修改单个模拟器的存档目录（首页行内「修改存档目录」）。
 *
 * 和扫描页的区别——这也是这次改动的目的：
 * - **只出现这一个模拟器**：不跑全量扫描，不列出其它模拟器，用户不会在一堆无关项里找自己点的那个。
 * - **类型锁定**：这个模拟器的存档识别规则是确定的，不显示类型切换（选错类型会让"0 个存档"看起来正常）。
 * - 页面所有状态都来自 [ScanController] 的 custom 分支，与扫描页共用同一套探针/落库逻辑。
 *
 * 保存成功由 [ScanController.confirmCustom] 置 `saved`，这里监听它回调 [onDone]。
 */
@Composable
fun EditRootScreen(
    controller: ScanController,
    emulatorName: String,
    currentPath: String,
    adapterId: String,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    // 进页面即按目标模拟器开好表单（锁定类型、预填当前路径/名称），不需要先扫描
    LaunchedEffect(adapterId, currentPath) {
        if (!state.custom.open) controller.openEditRoot(adapterId, currentPath, emulatorName)
    }
    // 保存成功 → 回首页刷新
    LaunchedEffect(state.saved) { if (state.saved) onDone() }

    val custom = state.custom

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("返回") }
                Spacer(Modifier.weight(1f))
                Text("修改存档目录", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.padding(horizontal = 24.dp))
            }
        },
        bottomBar = {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { scope.launch { controller.checkCustom() } },
                        enabled = custom.canCheck,
                    ) { Text("检查这个目录") }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { scope.launch { controller.confirmCustom() } },
                        enabled = custom.canConfirm && !custom.saving,
                        modifier = Modifier.height(48.dp),
                    ) {
                        Text(
                            when {
                                custom.saving -> "保存中…"
                                custom.emptyLooking -> "仍然使用"
                                else -> "保存"
                            },
                        )
                    }
                }
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            // 当前改的是哪个模拟器——就一行，明确对象，不列别的
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(emulatorName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text(
                        currentPath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            CustomRootFormBody(
                state = custom,
                onType = {},          // 类型锁定，不允许切换；传空实现以防误触
                onPath = controller::setCustomPath,
                onPick = { scope.launch { controller.pickCustomPath() } },
                onName = controller::setCustomName,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
