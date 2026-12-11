package dev.savesync.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 指定/修改存档目录的**表单主体**，扫描页对话框与「修改存档目录」独立页共用。
 *
 * 抽出它是为了两处口径一致（探针结论、0 存档提示、目录选择器降级文案），
 * 避免改了一处忘了另一处，界面开始说不同的话。
 *
 * [CustomRootUiState.lockType] 为 true（改目录场景）时**不显示类型选择**：
 * 这个模拟器的存档识别规则是确定的，让用户重选既多余又容易选错。
 */
@Composable
internal fun CustomRootFormBody(
    state: CustomRootUiState,
    onType: (String) -> Unit,
    onPath: (String) -> Unit,
    onPick: () -> Unit,
) {
    val checked = state.checked
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!state.lockType) {
            Text(
                "选这个目录属于哪个模拟器——存档怎么识别跟着它走。",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.types.forEach { t ->
                    if (t.adapterId == state.typeId) {
                        Button(onClick = { onType(t.adapterId) }) { Text(t.label) }
                    } else {
                        OutlinedButton(onClick = { onType(t.adapterId) }) { Text(t.label) }
                    }
                }
            }
        } else {
            // 锁定类型：只说明"按哪个规则识别"，不给可选项
            Text(
                "存档按「${state.type?.label ?: "该模拟器"}」的规则识别。",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        OutlinedTextField(
            value = state.path,
            onValueChange = onPath,
            singleLine = true,
            label = { Text("目录完整路径") },
            placeholder = { Text(state.type?.pathHint ?: "/storage/emulated/0/…") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
            Text("从文件管理器选择目录")
        }
        Text(
            "也可以手动填完整路径。目录要先在文件管理器里建好——应用不会替你创建。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        state.pickerNote?.let {
            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }

        when {
            state.checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("正在检查（会写一个探针文件）…", fontSize = 13.sp)
            }

            state.refused != null -> Text(
                state.refused,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.error,
            )

            checked != null && !checked.usable -> Text(
                checked.validationMessage ?: "这个目录现在不能用",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.error,
            )

            checked != null -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "探针通过：一级 ${checked.evidence.entryCount} 个条目，" +
                        "认出 ${checked.evidence.saveCount} 个存档",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (checked.evidence.saveCount == 0) {
                    Text(
                        "一个存档都没认出来。路径没错的话，可能是这个模拟器还没玩过游戏，" +
                            "或者你选错了模拟器类型。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                checked.warning?.let {
                    Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // 「确定/保存」在未检查前是灰的——按钮为什么点不动，这里得说，
        // 否则用户改完路径发现存不了，只会以为应用卡住了。
        // 文案不说"保存"：扫描页弹窗里同一个按钮叫「确认使用」，说具体名字会有一处对不上。
        if (checked == null && !state.checking && state.path.isNotBlank()) {
            Text(
                "要先用「检查这个目录」验证它能读写——没通过就不允许确定，免得存下一个同步必然失败的目录。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
