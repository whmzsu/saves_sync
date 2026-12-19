package dev.savesync.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.savesync.mobile.emulator.WholeDirAdapter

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
    onName: (String) -> Unit = {},
    // 「从应用列表选名称」（v1.66）。默认空实现：改目录页（EditRootScreen）名字只读，
    // 那条路径永远用不到它们，不必为它多传四个 lambda。
    onOpenApps: () -> Unit = {},
    onCloseApps: () -> Unit = {},
    onAppQuery: (String) -> Unit = {},
    onPickApp: (InstalledApp) -> Unit = {},
) {
    val checked = state.checked
    // 「整个目录」这种类型（v1.35）：只填名字 + 目录，不再问"这是哪个模拟器"。
    // 判断只看当前选中的类型，不看 allowRename——从扫描页空态进来时同样要走这一支。
    val wholeDir = state.type?.adapterId == WholeDirAdapter.ID
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (wholeDir && state.lockType) {
            // 改目录场景：名字是身份（云端 `gameId` 就是它），此刻改掉等于换一份存档，
            // 所以这里只读展示。想换名字应当是"新建一个"，不是"改这一条"
            Text(
                "名称：${state.name.ifBlank { "（未命名）" }}　·　名字是它的身份，改名等于换一份存档，这里不能改",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (wholeDir) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = onName,
                    singleLine = true,
                    isError = state.nameTaken,
                    label = { Text("名称") },
                    placeholder = { Text("例如：小霸王、GBA 存档") },
                    modifier = Modifier.weight(1f),
                )
                if (state.appPickerAvailable) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onOpenApps) { Text("从应用选") }
                }
            }
            if (state.appPickerAvailable) {
                Text(
                    // 说清它到底干了什么：只借一个名字。用户很容易以为"选了应用=自动接上它的存档目录"
                    "「从应用选」只是把那个应用的名字填进来，目录仍要你自己指定。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 重名必须当场说：名字就是身份，同名会被当成同一份存档（详见 nameTaken）
            if (state.nameTaken) {
                Text(
                    "这个名字已经用过，换一个。名字就是它的身份，同名会被当成同一份存档。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "整个目录会作为一份存档同步：上传时整目录一起走，恢复时按文件覆盖回这个目录" +
                    "（同名覆盖，本地多出来的文件保留）。目录里的每个游戏不能单独选版本。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (!state.lockType) {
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

        // 类型自带的"该填哪个目录"说明（v1.89，melonDS 的两种配置）。通用渲染，不认具体 adapterId；
        // 锁定类型（改目录 / 从扫描页卡进来）也显示——那正是用户最需要对照自己模拟器设置的时刻。
        if (!wholeDir) {
            state.type?.explain?.let { explain ->
                Text(
                    explain,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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
                // 按哪种口径识别的（v1.89）：melonDS 两种模式认的范围不同——不写出来，
                // 用户看到"认出 M 个"或"0 个"都无从核对；与确认后主页卡片的说法是同一句
                checked.modeNotice?.let {
                    Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (checked.evidence.saveCount == 0) {
                    Text(
                        if (checked.modeNotice != null) {
                            // 有识别口径说明时不再说"选错了模拟器类型"（类型已锁定，本就不能选），
                            // 改成对照上面的两种位置说明
                            "一个存档都没认出来。按上面这种方式，这个目录里现在没有它能认的存档：" +
                                "路径没错的话，可能是还没玩出存档；也可能该填的是另一种目录（对照上面的说明）。"
                        } else {
                            "一个存档都没认出来。路径没错的话，可能是这个模拟器还没玩过游戏，" +
                                "或者你选错了模拟器类型。"
                        },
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
        // 重名时按钮也是灰的，但那时原因在上面的红字里写着，别用这条把人引去点「检查」。
        if (checked == null && !state.checking && state.path.isNotBlank() && !state.nameTaken) {
            Text(
                "要先用「检查这个目录」验证它能读写——没通过就不允许确定，免得存下一个同步必然失败的目录。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // 列表挂在表单外面：它是一层独立的选择，盖在对话框上面。
    // 放在 Column 里会被 ScrollColumn 的约束挤成半截高。
    if (state.appPicker.open) {
        AppPickerDialog(
            picker = state.appPicker,
            onQuery = onAppQuery,
            onPick = onPickApp,
            onClose = onCloseApps,
        )
    }
}

/**
 * 「从应用列表选名称」（v1.66）。
 *
 * 只列**可启动的第三方应用**：系统应用（设置、电话、日历…）永远不会是"一个游戏目录"，
 * 列进来只会把真正要找的那个挤出屏幕。过滤在 androidMain 做（`ApplicationInfo.FLAG_SYSTEM`），
 * 这里只负责显示——commonMain 不该认识平台标志位。
 *
 * 搜索框是这个弹窗的必需品而不是锦上添花：一台手机上第三方应用动辄七八十到两百个，
 * 按名字排一次也不足以让人在两屏里找到"小鸡模拟器"。
 */
@Composable
private fun AppPickerDialog(
    picker: AppPickerState,
    onQuery: (String) -> Unit,
    onPick: (InstalledApp) -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("选一个应用当名称", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "只列已安装的第三方应用（不含系统应用）。选中后只填名字，目录还要另外指定。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = picker.query,
                    onValueChange = onQuery,
                    singleLine = true,
                    label = { Text("搜索") },
                    modifier = Modifier.fillMaxWidth(),
                )
                when {
                    picker.loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("正在读应用列表…", fontSize = 13.sp)
                    }

                    picker.error != null -> Text(
                        "读不到应用列表：${picker.error}。可以直接在上面手输名称。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                    )

                    picker.filtered.isEmpty() -> Text(
                        if (picker.items.isEmpty()) {
                            "没有可选的第三方应用。可以直接手输名称。"
                        } else {
                            "没有名字含「${picker.query.trim()}」的应用。"
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(picker.filtered, key = { it.packageName }) { app ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(app) }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                            ) {
                                Text(app.label, fontSize = 14.sp)
                                Text(
                                    app.packageName,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}
