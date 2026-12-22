package dev.savesync.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 同步结果（UI §4.4）。
 *
 * A 路线下最常出现的其实是"无变化"——每次启动都会走一遍，所以这条文案的使用频率
 * 远高于"同步完成"。有问题时必须展开原因，不能只给一个数字。
 */
@Composable
fun ResultScreen(
    outcome: SyncOutcome,
    onDone: () -> Unit,
    onRetry: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                Text("同步结果", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.padding(horizontal = 24.dp))
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when {
                !outcome.ran -> {
                    Text("还不能同步", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        outcome.note ?: "请先连接云盘并确认存档目录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // v0.3.49：用户主动停止（防御性分支；正常路径留在主页由节奏带显示）
                outcome.cancelled -> {
                    Text("已停止同步", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        ProgressText.syncStopped(outcome.changed + outcome.keptBoth),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // 保护性中止：一个文件都没传，也不能说"已是最新"（否则用户以为同步过了）
                outcome.blocked > 0 -> {
                    Text("已暂停同步", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        outcome.blockedReason ?: "这个目录看起来不像存档目录，已停止上传",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "没有上传任何文件。请回主页重新扫描，确认存档目录不是存储根或公共目录" +
                            "（如 Documents、DCIM）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // 一个目录都没读到：既没上传也没下载，绝不能说"已是最新"
                outcome.nothingChecked -> {
                    Text("这次没有同步", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "你确认过的 ${outcome.scannedRoots} 个存档目录现在都打不开" +
                            (outcome.uncheckedReason?.let { "（$it）" } ?: "") + "。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "没有上传，也没有下载。可能是 SD 卡拔出、目录被删或存储权限被回收——" +
                            "把目录恢复原样再同步，或回主页重新扫描。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // 还没确认过任何目录：连"检查"都无从谈起
                outcome.noRoots -> {
                    Text("还没有可同步的目录", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "这台设备还没有确认过存档目录。先回主页点「扫描存档」，确认要同步哪个目录。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                outcome.isClean -> {
                    // v1.51：「已是最新」只对**本机现有的存档**成立。对账的输入是"本地扫到的槽位"，
                    // 云端有、本机从未出现过的存档不在它的视野里（换新设备、清过应用数据、换过目录都是这样）。
                    // 之前这里直接写"没有需要同步的存档"，M17 从零验收里就变成了假话：
                    // 本地 2 个存档、云端 22 个，结果页仍然说"已是最新"。
                    Text("本机已是最新", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "本机上的存档都已经和云端一致。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "云端如果还有本机没有的存档（换了设备、清过数据、换过目录都会这样），" +
                            "这里不显示也不会自动拉回来——用主页的「从云端恢复」取回。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    QuarantineNote(outcome.quarantined)
                    // 部分目录没读到，不能一句"已是最新"盖过去
                    if (outcome.uncheckedRoots > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "另有 ${outcome.uncheckedRoots} 个目录这次打不开，已跳过" +
                                (outcome.uncheckedReason?.let { "（$it）" } ?: "") + "。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                else -> {
                    Text("同步完成", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(summary(outcome), style = MaterialTheme.typography.bodyMedium)
                    if (outcome.keptBoth > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${outcome.keptBoth} 个存档两边都改过，已保留两份（不会自动覆盖）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (outcome.converged > 0) {
                        Spacer(Modifier.height(8.dp))
                        // v1.77：这些存档云端**确实没有了**，只是因为本机这份没动过才没传回去。
                        // 文案要同时交代三件事：谁删的（别的设备）、能不能找回（回收站 90 天）、
                        // 想反悔怎么办（改内容再同步）——否则用户会以为"我这台机器上的档传丢了"
                        Text(
                            "${outcome.converged} 个存档在其他设备上删掉了，云端回收站里还留着那一版；" +
                                "本机内容和那一版一致，所以没有重新上传。想让它们回到云端，改动存档内容后再同步即可。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (outcome.pendingDelete > 0) {
                        Spacer(Modifier.height(8.dp))
                        // v1.71 改口：这句原来说"在本地消失了"。可"没认出来"和"被删了"
                        // 长得一样——RetroArch 把存档平铺在根下、melonDS 关掉"存档跟 ROM 放一起"，
                        // 文件都还在、只是适配器配不上（真机 34 个平铺档全被说成"消失了"）。
                        // 用户看到"消失"第一反应是去找回收站，先给事实、别下结论
                        Text(
                            "${outcome.pendingDelete} 个存档这次没认出来（文件被删、目录或模拟器设置变了都可能），" +
                                "云端仍保留，等你确认。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    QuarantineNote(outcome.quarantined)
                    if (outcome.deferred > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${outcome.deferred} 个存档正在写入或暂时读不到，已延后；点「立即重试」可再来一次。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (outcome.failed > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${outcome.failed} 个同步失败" + (outcome.errorMessage?.let { "：$it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    outcome.note?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(Modifier.height(28.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (outcome.failed > 0 || outcome.deferred > 0) {
                    TextButton(onClick = onRetry) { Text("立即重试") }
                    Spacer(Modifier.height(0.dp))
                }
                Button(onClick = onDone, modifier = Modifier.height(48.dp)) { Text("完成") }
            }
        }
    }
}

private fun summary(o: SyncOutcome): String {
    val parts = mutableListOf<String>()
    if (o.uploaded > 0) parts += "上传 ${o.uploaded} 个"
    if (o.downloaded > 0) parts += "下载 ${o.downloaded} 个"
    if (o.keptBoth > 0) parts += "合并 ${o.keptBoth} 个"
    // v1.77：故意没传的那些不能并进"上传"——用户看到的必须是"跳过"，否则他以为档已经在云端了
    if (o.converged > 0) parts += "跳过 ${o.converged} 个"
    if (parts.isEmpty()) parts += "检查了 ${o.scannedRoots} 个目录"
    return parts.joinToString(" · ")
}

/**
 * 坏版本提示（v1.50）。
 *
 * 只出现"隔离了几个"，不复述技术细节：用户需要知道的是**这件事发生过、本地没被覆盖、
 * 云端还能捞回来**，而不是 checksum 算法。"已是最新"和"同步完成"两个分支都要显示，
 * 因为隔离完那台机器往往就是"没有别的差异"。
 */
@Composable
private fun QuarantineNote(count: Int) {
    if (count <= 0) return
    Spacer(Modifier.height(8.dp))
    Text(
        "云端有 $count 个版本的校验值与内容不符（多半是上传时没传完），已移入云端回收站；" +
            "同步已按上一版继续，本地存档没有改动。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
}
