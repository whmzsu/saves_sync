package dev.savesync.mobile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.domain.CloudConfig
import dev.savesync.mobile.domain.DeviceName
import dev.savesync.mobile.sync.BackupFile
import dev.savesync.mobile.sync.BackupPlace
import dev.savesync.mobile.sync.BackupRow
import dev.savesync.mobile.sync.BackupUsage
import dev.savesync.mobile.sync.SettingsStore

/**
 * 设置页（v1.28，UI §4.10 的最小可用子集）。
 *
 * 只放**已经有存储支撑、且改完立刻生效**的项：云盘连接、自动同步总闸、检查周期、各模拟器开关、本机信息。
 * 文档里还有"数据导出 / 关于里的存活时长 / 通知 / 陈旧阈值"——那些要么没有实现，要么没有对应的事实来源，
 * 摆上来就会变成一个点了没反应、或显示假数字的控件。界面永不说假话，所以这版先不做。
 *
 * 所有开关都是**意愿**（`app_setting`），不做乐观更新：回调跑完由调用方重新读主页快照，
 * 再回传新的 [state]，显示的永远是库里真实的值。
 */
@Composable
fun SettingsScreen(
    state: HomeData,
    cloud: CloudConfig?,
    deviceId: String,
    appVersion: String,
    /** 本机生效设备名（v0.3.39）：横幅与上传到设备清单的名字同源；可在此修改。 */
    deviceName: String = "",
    /** 系统机型名（默认设备名）；弹窗里「留空恢复默认」时显示给用户看。 */
    deviceModelName: String = "",
    /** 保存设备名：空串/纯空白 = 恢复系统机型名；实际生效值由调用方回写。 */
    onDeviceNameChange: (String) -> Unit = {},
    onBack: () -> Unit,
    onOpenCloud: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onPickPeriod: (Int) -> Unit,
    onToggleEmulator: (String, Boolean) -> Unit,
    /** 备份占用；null = 还没量出来（界面显示"正在统计"，不显示 0）。 */
    backup: BackupUsage? = null,
    onPickBackupKeep: (Int) -> Unit = {},
    onOpenBackupFolder: (BackupRow) -> Unit = {},
    /** 备份时间的平台格式化（本地时区、带年）；空串/缺省时退回 UTC 的兜底实现。 */
    formatBackupTime: (Long) -> String = { "" },
    /** 打开目录失败时的说明（成功时为 null）。 */
    folderNotice: FolderNotice? = null,
    onDismissFolderNotice: () -> Unit = {},
    /** 点备份目录后的候选应用清单（v1.43）；null = 不弹。只有一个候选时不会走到这里。 */
    folderPicker: FolderPicker? = null,
    onPickFolderApp: (FolderApp) -> Unit = {},
    onDismissFolderPicker: () -> Unit = {},
    /** 本地还原（v1.44）：明细里点某一份的「还原」。确认在弹窗里做过，这里只管执行。 */
    onRestoreLocal: (BackupRow, BackupFile) -> Unit = { _, _ -> },
    /** 正在还原的那一份的路径；非 null 时按钮显示"还原中…"并禁用，防止连点两次。 */
    restoringPath: String? = null,
    /** 云端每个槽位保留几个版本（v1.49）。 */
    cloudKeep: Int = SettingsStore.DEFAULT_CLOUD_KEEP,
    onPickCloudKeep: (Int) -> Unit = {},
) {
    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("‹ 返回") }
                Text(
                    "设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CloudSection(cloud, onOpenCloud)
            SyncSection(state, onToggleAuto, onPickPeriod)
            BackupSection(
                usage = backup,
                onPickKeep = onPickBackupKeep,
                onOpenFolder = onOpenBackupFolder,
                formatTime = formatBackupTime,
                onRestoreLocal = onRestoreLocal,
                restoringPath = restoringPath,
            )
            CloudVersionSection(cloudKeep, onPickCloudKeep)
            EmulatorSection(state, onToggleEmulator)
            DeviceSection(
                deviceId = deviceId,
                appVersion = appVersion,
                deviceName = deviceName,
                deviceModelName = deviceModelName,
                onDeviceNameChange = onDeviceNameChange,
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    if (folderNotice != null) {
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = onDismissFolderNotice,
            // 标题必须按结果变：这里曾经写死成"没能用文件管理器打开"，
            // 而成功的那一支也是从这个弹窗出的——同一句话和正文互相打脸
            title = { Text(folderNotice.title) },
            text = { Text(folderNotice.text) },
            // 打不开时最有用的一步：把路径交给剪贴板，用户能粘到自己的文件管理器/搜索框里
            dismissButton = folderNotice.path?.let { path ->
                {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(path))
                        onDismissFolderNotice()
                    }) { Text("复制路径") }
                }
            },
            confirmButton = { TextButton(onClick = onDismissFolderNotice) { Text("知道了") } },
        )
    }

    if (folderPicker != null) {
        FolderAppPickerDialog(
            picker = folderPicker,
            onPick = onPickFolderApp,
            onDismiss = onDismissFolderPicker,
        )
    }
}

/**
 * 「用哪个应用打开」——把系统里所有声明能打开文件夹的应用摆出来（v1.43）。
 *
 * 这一屏存在的理由：安卓没有"打开目录"的标准 Intent，同一个目录交给不同应用结果完全不同
 * （有的定点到位、有的进浏览模式、有的纯粹是收下就完了）。
 * 应用替用户选一个再说"已打开"，就是把不确定性藏起来——所以让人自己点。
 *
 * 清单**就是 PackageManager 的查询结果**（v1.44）：不分组、不排序说明、不写"这个能删"。
 * 谁真能定点到位由那个应用决定，界面只负责把"选了之后由它决定"这件事说清楚。
 */
@Composable
private fun FolderAppPickerDialog(
    picker: FolderPicker,
    onPick: (FolderApp) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("用哪个应用打开") },
        text = {
            Column {
                Text(
                    picker.row.path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    picker.apps.forEach { app -> FolderAppRow(app) { onPick(app) } }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    // 说实话：这些应用都收了同一个 Intent，但收到之后干什么由它们自己决定
                    "列表来自系统登记：凡是声明能打开文件夹的应用都在这里。" +
                        "打开后停在哪、能不能删，由该应用自己决定；选错了可以重来。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun FolderAppRow(app: FolderApp, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 图标拿不到时不画方块占位：一个空框比没有更让人以为是加载失败
        app.icon?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(32.dp),
            )
            Spacer(Modifier.width(12.dp))
        }
        Text(app.label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** 打开备份目录的结果说明；[path] 非空时对话框多给一个「复制路径」。 */
data class FolderNotice(val title: String, val text: String, val path: String? = null)

/**
 * 「用哪个应用打开」的候选清单（v1.43）。
 *
 * [row] 带着是为了选完之后知道打开哪个目录——清单本身只是一屏按钮，
 * 不记住"为谁而弹"，选完就只能拿错目录去开。
 */
data class FolderPicker(val row: BackupRow, val apps: List<FolderApp>)

/** 分组卡片：标题在卡片外，卡片里是一行行设置。 */
@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) { content() }
        }
    }
}

@Composable
private fun CloudSection(cloud: CloudConfig?, onOpenCloud: () -> Unit) {
    SectionCard("云盘") {
        InfoLine("地址", cloud?.baseUrl?.takeIf { it.isNotBlank() } ?: "未连接")
        Spacer(Modifier.height(4.dp))
        InfoLine("账号", cloud?.username?.takeIf { it.isNotBlank() } ?: "—")
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                // 说实话：换地址只是"以后往哪传"，不会搬档、也不会删档
                "换地址不会搬移已有存档，也不会删除任何一方",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenCloud) { Text(if (cloud == null) "连接" else "修改") }
        }
    }
}

@Composable
private fun SyncSection(state: HomeData, onToggleAuto: (Boolean) -> Unit, onPickPeriod: (Int) -> Unit) {
    SectionCard("同步") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("自动同步", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (state.autoSyncEnabled) "按下面的周期自动检查并上传"
                    else "已关闭：只在打开应用和手动点「同步」时传输",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = state.autoSyncEnabled, onCheckedChange = onToggleAuto)
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(vertical = 10.dp),
        )

        Text("检查周期", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(2.dp))
        Text(
            "单位：分钟 · 关 = 不定时检查",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        PeriodChips(current = state.periodMinutes, onPick = onPickPeriod)
        Spacer(Modifier.height(8.dp))
        Text(
            // 文档 §4.10 要求必须写清的那句实话：别让用户把"周期"当成实时
            "应用被系统关掉后检查会停止——这是不做常驻后台的代价，换来不耗电、不留通知。下次打开时会自动补上。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 备份（v1.40）：份数 + 真实占用 + 每个根的落点。
 *
 * 三件事都必须在同一屏：份数决定占用，占用就是用户要权衡的东西；
 * 而"备份到底存在哪"如果不写，用户搜遍了文件管理器也找不到，会以为根本没备份。
 */
@Composable
private fun BackupSection(
    usage: BackupUsage?,
    onPickKeep: (Int) -> Unit,
    onOpenFolder: (BackupRow) -> Unit,
    formatTime: (Long) -> String,
    onRestoreLocal: (BackupRow, BackupFile) -> Unit,
    restoringPath: String?,
) {
    // 点一行先给"明细"：一次能看到几份、各多大、什么时候的，比跳文件管理器再自己找更直接。
    // 目录本身已经叫 `savesync-bak`（v1.41 起不再隐藏），文件管理器里看得到、删得掉，
    // 明细弹窗里仍留了「用文件管理器打开」当第二条路
    var detail by remember { mutableStateOf<BackupRow?>(null) }

    // 还原是覆盖动作：先关明细、再弹确认，不让两层对话框叠在一起（看着像出 bug）
    var confirm by remember { mutableStateOf<Pair<BackupRow, BackupFile>?>(null) }

    SectionCard("备份") {
        Text(
            "覆盖本地存档前会先留一份，万一覆盖错了还能退回去。这里设置每个存档最多留几份。",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(10.dp))
        Text("最多保留份数", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(6.dp))
        KeepChips(
            current = usage?.keep ?: SettingsStore.DEFAULT_BACKUP_KEEP,
            onPick = onPickKeep,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            // 两句实话：① 整目录的副本是按目录体积算的，不是"一份小文件"；
            // ② 改小份数不是立刻清，清理发生在下一次覆盖那个存档的时候
            "份数越多越占空间——整目录的存档，每一份都是整个目录的副本。改小只影响下一次覆盖，" +
                "已经存着的旧份要等到那时才会被清掉。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(vertical = 10.dp),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("当前占用", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                when {
                    usage == null -> "统计中…"
                    // 还没量完（v1.56）：此时 totalBytes 只是"已量完那几根"的和，
                    // 把它写成"当前占用"就是假话——宁可写上"已量到"这几个字
                    usage.measuring -> "统计中… 已量到 ${formatBytes(usage.totalBytes)}"
                    else -> "${formatBytes(usage.totalBytes)} · ${usage.totalVersions} 份"
                },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (usage?.error != null) {
            Text(
                usage.error,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(6.dp))

        if (usage == null) {
            Text(
                "正在统计磁盘上的备份…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (usage.rows.isEmpty()) {
            Text(
                if (usage.measuring) "正在统计磁盘上的备份…"
                else "还没有确认存档目录，所以没有备份可统计。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            usage.rows.forEachIndexed { index, row ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                BackupRowItem(row) { detail = row }
            }
            if (usage.measuring) {
                Spacer(Modifier.height(6.dp))
                Text(
                    // 逐行往外报的同时必须说清"还没完"：否则上面那个"已量到"会被当成最终答案
                    "还在统计其余的存档目录，下面的行会陆续补齐…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                // 统计口径必须说清，否则"0 B"会被读成"磁盘上什么都没有"
                "只统计当前已确认的模拟器。移除模拟器不会删掉它的备份——旧目录里的那些要自己清理。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    detail?.let { row ->
        BackupDetailDialog(
            row = row,
            formatTime = formatTime,
            restoringPath = restoringPath,
            onDismiss = { detail = null },
            onOpenFolder = {
                detail = null
                onOpenFolder(row)
            },
            onRestore = { file ->
                detail = null
                confirm = row to file
            },
        )
    }

    confirm?.let { (row, file) ->
        LocalRestoreConfirmDialog(
            row = row,
            file = file,
            formatTime = formatTime,
            onDismiss = { confirm = null },
            onConfirm = {
                confirm = null
                onRestoreLocal(row, file)
            },
        )
    }
}

/**
 * 一份备份的明细：既有"到底哪几份"，也有"去文件管理器看看"。
 *
 * 两件事都放这里，是因为它们互相补位：明细负责**看见**（隐藏目录在任何文件浏览器里都看不见），
 * 文件浏览器负责**取出/删除**（本 App 不删用户的备份，这是有意为之）。
 */
@Composable
private fun BackupDetailDialog(
    row: BackupRow,
    formatTime: (Long) -> String,
    restoringPath: String?,
    onDismiss: () -> Unit,
    onOpenFolder: () -> Unit,
    onRestore: (BackupFile) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${row.displayName} 的备份") },
        text = {
            Column {
                Text(
                    row.path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                if (row.files.isEmpty()) {
                    Text(
                        if (row.exists) "这个备份目录是空的：还没有备份过任何存档。"
                        else "还没有备份。第一次覆盖这个存档时才会生成。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    val shown = row.files.take(MAX_DETAIL_ROWS)
                    Column(
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        shown.forEach { file ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, style = MaterialTheme.typography.labelMedium)
                                    Text(
                                        // 时间戳是文件名的全部含义，直接翻成人话，不让人去数 13 位数字
                                        formatTime(file.stamp).ifBlank { formatBackupStamp(file.stamp) },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    formatBytes(file.bytes),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                                val busy = restoringPath == file.path
                                TextButton(
                                    onClick = { onRestore(file) },
                                    // 一次只还原一份：两份同时写同一个槽位，结果取决于谁先写完
                                    enabled = restoringPath == null,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        if (busy) "还原中…" else "还原",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                    if (row.files.size > shown.size) {
                        Text(
                            "还有 ${row.files.size - shown.size} 份，去文件管理器看全部",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    when (row.place) {
                        BackupPlace.APP_PRIVATE ->
                            "这些备份在应用私有目录里，文件管理器看不到；卸载应用会一起删掉。"
                        else ->
                            "备份就在上面这个 savesync-bak/ 目录里，能自己打开、选中、删除。" +
                                "本 App 不会自动删除你的备份，只会在下一次覆盖同一存档时清掉最旧的。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        confirmButton = {
            if (row.place == BackupPlace.USER_STORAGE) {
                TextButton(onClick = onOpenFolder) { Text("用文件管理器打开") }
            }
        },
    )
}

/** 明细里最多列几条（再多就该去文件管理器了，弹窗里滚 50 行没有意义）。 */
private const val MAX_DETAIL_ROWS = 20

/**
 * 用某一份备份覆盖当前存档前的确认（v1.44）。
 *
 * 这是本 App 里少见的"会改动用户文件"的按钮，所以三句话必须都在：
 * ① 用哪一份、什么时候的；② 覆盖范围（同名覆盖、不删本地多出来的）；③ 失败会怎样。
 * 最后一句红字是硬要求——模拟器开着时还原，等于白做，用户却会以为已经退回去了。
 */
@Composable
private fun LocalRestoreConfirmDialog(
    row: BackupRow,
    file: BackupFile,
    formatTime: (Long) -> String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("用这一份覆盖当前存档？") },
        text = {
            Column {
                Text(file.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${formatTime(file.stamp).ifBlank { formatBackupStamp(file.stamp) }} · " +
                        formatBytes(file.bytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "会用这一份覆盖 ${row.displayName} 现在的存档。" +
                        "同名文件覆盖，本地多出来的文件保留，不会被删。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "覆盖前会先把现在的存档再备份一份；备份失败就中止，一个字节都不动。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "先完全退出 ${row.displayName}：它还开着的话，退出时会把刚还原的存档覆盖回去。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = onConfirm) { Text("还原") } },
    )
}

/**
 * `<毫秒时间戳>` → 人话。
 *
 * commonMain 不做时区运算（与 `formatClock` 同一个理由），这里只给出 UTC 稳定的
 * `MM-dd HH:mm` 形状；精确到秒的绝对时刻在文件名里本来就留着。
 */
internal fun formatBackupStamp(stamp: Long): String {
    if (stamp <= 0L) return "时间未知"
    val totalMinutes = stamp / 60_000
    val minutesOfDay = (totalMinutes % (24 * 60)).toInt()
    val days = totalMinutes / (24 * 60)
    val (y, m, d) = civilFromDays(days)
    val hh = (minutesOfDay / 60).toString().padStart(2, '0')
    val mm = (minutesOfDay % 60).toString().padStart(2, '0')
    return "$y-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')} $hh:$mm UTC"
}

/** 1970-01-01 起的天数 → 年月日（Howard Hinnant 的 civil_from_days，纯算术，无时区）。 */
private fun civilFromDays(days: Long): Triple<Int, Int, Int> {
    var z = days + 719_468
    val era = (if (z >= 0) z else z - 146_096) / 146_097
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    return Triple((if (m <= 2) y + 1 else y).toInt(), m.toInt(), d.toInt())
}

@Composable
private fun BackupRowItem(row: BackupRow, onOpen: (BackupRow) -> Unit) {
    val title = if (row.rootCount > 1) "${row.displayName} (${row.rootIndex + 1}/${row.rootCount})" else row.displayName
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(row) }
            .padding(vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                if (row.versions == 0) "没有备份" else "${row.versions} 份 · ${formatBytes(row.bytes)}",
                style = MaterialTheme.typography.bodyMedium,
                color = if (row.versions == 0) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            row.path,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val hint = when {
            row.place == BackupPlace.APP_PRIVATE ->
                "应用私有目录：文件管理器看不到，卸载应用会一起删掉"

            row.versions == 0 -> "还没有备份，第一次覆盖这个存档时才会出现在这里"
            // 点一行给的是"明细"：这几份的文件名、体积、时间在这一屏就能看完，
            // 想去文件管理器里翻也留了按钮（v1.41 起目录不再隐藏，能直接进去）
            else -> "点击看这几份备份 · 目录就在你手机的存档目录下，能自己打开和删除"
        }
        Text(
            hint,
            style = MaterialTheme.typography.labelSmall,
            color = if (row.place == BackupPlace.APP_PRIVATE && row.versions > 0) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/**
 * 云端版本保留（v1.49）。
 *
 * 与「备份」分开一张卡：那张说的是本机磁盘，这张说的是云端体积。
 * 特别要写清两件事，否则用户会以为它是实时生效的：
 * ① 清理发生在**下一次上传之后**，不是改完立刻删；
 * ② 归档是服务端的回收站，**90 天后才真删**（v1.57 起回收站真的会清，以前只进不出）。
 */
@Composable
private fun CloudVersionSection(current: Int, onPick: (Int) -> Unit) {
    SectionCard("云端版本") {
        Text(
            "云端每传一次新存档就多一个版本。这里设置每个存档最多留几版，超出的按时间从旧到新归档。",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(10.dp))
        Text("最多保留版本数", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(6.dp))
        NumberChips(
            values = SettingsStore.ALLOWED_CLOUD_KEEPS,
            current = current,
            suffix = "个",
            onPick = onPick,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            // 三条实话：生效时机、异平台保险、删去哪
            "改小要等下一次真的上传这个存档时才会清；每个不同架构/系统的最近一版总会留着，" +
                "换设备恢复不会因为它“最旧”就没了。清掉的版本进服务端的回收站，" +
                "90 天内可以在云盘网页端取回，之后才会真正删除。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 份数选择：与 `SettingsStore.ALLOWED_BACKUP_KEEPS` 同源（含"没有 0"这条约束）。 */
@Composable
private fun KeepChips(current: Int, onPick: (Int) -> Unit) {
    NumberChips(
        values = SettingsStore.ALLOWED_BACKUP_KEEPS,
        current = current,
        suffix = "份",
        onPick = onPick,
    )
}

/** 数值选择条（份数 / 版本数共用）：取值列表一律来自 `SettingsStore`，不在这里另写一份。 */
@Composable
private fun NumberChips(values: List<Int>, current: Int, suffix: String, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        values.forEach { keep ->
            val selected = keep == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .background(
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable(enabled = !selected) { onPick(keep) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "$keep $suffix",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 周期选择：0/5/10/30/60，与 `SettingsStore.ALLOWED_PERIODS` 同源，不在这里另写一份可选值。 */
@Composable
private fun PeriodChips(current: Int, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        SettingsStore.ALLOWED_PERIODS.forEach { minutes ->
            val selected = minutes == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .background(
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable(enabled = !selected) { onPick(minutes) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (minutes == 0) "关" else minutes.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EmulatorSection(state: HomeData, onToggleEmulator: (String, Boolean) -> Unit) {
    SectionCard("各模拟器同步开关") {
        if (state.rows.isEmpty()) {
            // 没有确认过目录就没有可关的对象——直接说清为什么这里是空的
            Text(
                "还没有确认存档目录。先扫描并确认，这里才会出现各模拟器的开关。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.rows.forEachIndexed { index, row ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(row.displayName, style = MaterialTheme.typography.bodyLarge)
                        if (row.emulatorId in state.disabledEmulatorIds) {
                            Text(
                                "自动同步已关闭 · 只能手动同步",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = row.emulatorId !in state.disabledEmulatorIds,
                        onCheckedChange = { onToggleEmulator(row.emulatorId, it) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                // 这组的作用是故障隔离，不是节流（文档 §4.10），所以文案也别写成"节省流量"
                "某个模拟器的目录坏了又暂时不想管，可以关掉它的自动同步，不影响其它模拟器。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DeviceSection(
    deviceId: String,
    appVersion: String,
    deviceName: String,
    deviceModelName: String,
    onDeviceNameChange: (String) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    SectionCard("本机") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "设备名称",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    deviceName.ifBlank { "未命名" },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            TextButton(onClick = { editing = true }) { Text("修改") }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            // 三件事说清：在哪看得见、默认是什么、能改
            "显示在恢复页顶部和版本行的「来自 …」里，也会随设备清单告知其它设备。" +
                "默认用系统机型名" +
                (if (deviceModelName.isNotBlank()) "（$deviceModelName）" else "") +
                "，可改成自己认得的名。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        val short = DeviceLabel.shortId(deviceId)
        InfoLine("本机 ID", short.ifEmpty { "未生成" })
        Spacer(Modifier.height(4.dp))
        Text(
            // 云端版本列表显示的就是这个短 ID，两边必须同一个口径
            "云端版本号里的设备段就是这个 ID，恢复时用它认出哪台机传的档。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        InfoLine("版本", appVersion.ifBlank { "—" })
    }

    if (editing) {
        DeviceNameDialog(
            current = deviceName,
            model = deviceModelName,
            onDismiss = { editing = false },
            onSave = {
                editing = false
                onDeviceNameChange(it)
            },
        )
    }
}

/**
 * 修改设备名（v0.3.39）：单行输入 + 两句实话（超长会截断；留空恢复系统机型名）。
 * 不做本地校验拦截——归一化（去空白、截到 24 字符）由存储侧统一做，界面不另写一套。
 */
@Composable
private fun DeviceNameDialog(
    current: String,
    model: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(current) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设备名称") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    label = { Text("名称") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "最多 ${DeviceName.MAX_LENGTH} 个字符，超出会截断。" +
                        "留空保存 = 恢复系统机型名" +
                        (if (model.isNotBlank()) "（$model）" else "") + "。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("保存") } },
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
