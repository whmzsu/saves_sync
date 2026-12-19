package dev.savesync.mobile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.sync.FirstMeetItem
import dev.savesync.mobile.sync.PullProgress

/**
 * 弹窗列表的分组视图（v0.54 / 0.3.32）：按模拟器名排序，组内保持服务层排好的顺序。
 *
 * 从前只列前 4 条 + "…还有 N 个"：一次同步命中好几家时，用户看不到全局范围却要做一个统一选择。
 * 现在**列全**（界面里可滚动）并按模拟器分组——抽成纯函数便于单测"不截断、分组不重不漏"。
 */
internal fun firstMeetGroupsOf(items: List<FirstMeetItem>): List<Pair<String, List<FirstMeetItem>>> =
    items.groupBy { it.emulatorName }.entries.sortedBy { it.key }.map { it.key to it.value }

/**
 * 首次相遇（v1.69）：云端有历史、本机也有不同的内容，问一次。
 *
 * **不给关闭出口**（`onDismissRequest` 是空的）。原因是"稍后再说"在界面上没有落点：
 * 主页没有"待决定"这一态，关掉之后用户既看不到它、也不知道同步停在半路。
 * 宁可要求当场选一个，也不要留一个自己会忘掉的待办。
 *
 * 两边的代价写进正文，而不是藏在按钮后面：
 * `用云端的` 会覆盖本机进度（旧内容进 `.bak`，可退回），`保留本地两份` 会让云端多一版。
 */
@Composable
fun FirstMeetDialog(
    items: List<FirstMeetItem>,
    busy: Boolean,
    onUseCloud: () -> Unit,
    onKeepBoth: () -> Unit,
) {
    if (items.isEmpty()) return
    val groups = firstMeetGroupsOf(items)
    AlertDialog(
        onDismissRequest = { /* 必须选一个，见上 */ },
        title = { Text("云端已有 ${items.size} 个存档") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    "下面这些槽位云端早就有，内容和本机的不一样——可能是另一台设备上的进度。" +
                        "同一份存档有两份进度，代码不替你选。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                groups.forEach { (emulatorName, list) ->
                    Text(
                        "$emulatorName（${list.size} 个）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    list.forEach { item ->
                        // 组头已经写了模拟器名，这里只列槽位名；"整个目录"的写法由 displayName 带出
                        Text(
                            "· ${item.displayName}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    // 备份落在应用私有目录（设置页「备份」里能看到落点、也能直接打开），
                    // 不是存档目录旁的 .bak 文件——文案写错会让人去文件管理器里白找
                    "用云端的：本机这些文件换成云端最新那份，本机原来的会先备份（去设置页「备份」可找回）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "保留本地两份：两边都不动，云端多一版，之后可在「从云端恢复」里挑。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "选完会立刻同步一次，只影响上面这些槽位。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        // 覆盖本地的那一项放**左边**：右侧是习惯上的"默认继续"位置，默认动作
        // 应当是不破坏数据的那个。选错了要能立刻看出来（文案里也写了各自代价）
        confirmButton = {
            TextButton(onClick = onKeepBoth, enabled = !busy) { Text("保留本地两份") }
        },
        dismissButton = {
            TextButton(onClick = onUseCloud, enabled = !busy) { Text("用云端的") }
        },
    )
}

/**
 * 处理期间盖一层不可取消的进度框：拉取可能几十秒，中途再点一次会重入。
 *
 * [progress]（v0.3.48）非空时正文换成数量进度「正在恢复 k/N：名字」（口径与恢复页同一套：
 * 只报确定的份数，不做字节/百分比）；尚未拿到第一份回报时保持原句。
 */
@Composable
fun FirstMeetWorking(text: String, progress: PullProgress? = null) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(text) },
        text = {
            Column {
                CircularProgressIndicator()
                Spacer(Modifier.height(10.dp))
                Text(
                    if (progress != null) ProgressText.pull(progress) else "正在按你的选择处理，请稍候。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {},
    )
}
