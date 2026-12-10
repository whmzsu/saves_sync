package dev.savesync.mobile

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.savesync.mobile.domain.SyncScope
import dev.savesync.mobile.ui.CloudConfigScreen
import dev.savesync.mobile.ui.CloudConfigController
import dev.savesync.mobile.ui.HomeData
import dev.savesync.mobile.ui.HomeScreen
import dev.savesync.mobile.ui.RestoreScreen
import dev.savesync.mobile.ui.ResultScreen
import dev.savesync.mobile.ui.ScanScreen
import dev.savesync.mobile.ui.SyncOutcome
import kotlinx.coroutines.launch

/**
 * 应用导航（UI §3.1）：主页 ↔ 云盘配置 ↔ 扫描确认 ↔ 同步结果。
 *
 * 没有向导——启动即主页，用户想先做哪件事都行。主页数据每次回到前台/操作完成都重读事实表，
 * 不做跨页共享的可变状态（否则"配好了但主页还是灰的"这类不一致会很难查）。
 */
@Composable
fun App(container: AppContainer) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    var home by remember { mutableStateOf(HomeData(loading = true)) }
    var syncing by remember { mutableStateOf(false) }
    var syncingLabel by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<SyncOutcome?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        home = runCatching { container.loadHome() }
            .getOrElse { HomeData(error = it.message ?: "读取本地状态失败") }
    }

    // 先读一次主页（秒出），再重验已确认的根，再读一次。
    // 顺序不能反过来：重验要写探针文件，放在首屏前面会让冷启动多等一个 IO 往返；
    // 而"先显示旧事实、重验后自动更正"正是本项目一贯的取值方式（不做乐观显示，但也不空等）。
    LaunchedEffect(Unit) {
        refresh()
        runCatching { container.revalidateBindings() }
        refresh()
    }

    fun startSync(target: SyncScope, label: String) {
        if (syncing) return
        scope.launch {
            syncing = true
            syncingLabel = label
            val result = runCatching { container.runSync(target) }.getOrElse {
                SyncOutcome(ran = true, failed = 1, errorMessage = it.message ?: "同步失败")
            }
            outcome = result
            syncing = false
            syncingLabel = null
            refresh()
            screen = Screen.Result
        }
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            when (val s = screen) {
                Screen.Home -> HomeScreen(
                    state = home,
                    now = container.nowMillis(),
                    formatClock = container.formatClock,
                    syncing = syncing,
                    syncingLabel = syncingLabel,
                    onConnectCloud = { screen = Screen.CloudConfig },
                    onScan = { screen = Screen.Scan },
                    onAddCustom = { screen = Screen.Scan },
                    onRestore = { screen = Screen.Restore },
                    onSyncAll = { startSync(SyncScope.All, "手动同步") },
                    onSyncOne = { id -> startSync(SyncScope.Emulator(id), "手动同步") },
                    onToggleAuto = { enabled ->
                        scope.launch {
                            container.setAutoSync(enabled)
                            refresh()
                        }
                    },
                )

                Screen.CloudConfig -> {
                    val controller: CloudConfigController = remember(s) {
                        container.newCloudConfigController(onSaved = { })
                    }
                    LaunchedEffect(Unit) { controller.loadExisting() }
                    CloudConfigScreen(
                        controller = controller,
                        onBack = {
                            // 保存成功与"取消"都走这里：都刷新一次，避免配好了主页还是灰的
                            screen = Screen.Home
                            scope.launch { refresh() }
                        },
                    )
                }

                Screen.Scan -> {
                    val controller = remember(s) { container.newScanController() }
                    ScanScreen(
                        controller = controller,
                        onBack = { screen = Screen.Home },
                        onDone = {
                            screen = Screen.Home
                            scope.launch { refresh() }
                        },
                        formatClock = container.formatClock,
                        onAddCustom = { screen = Screen.Home },
                    )
                }

                Screen.Restore -> {
                    val controller = remember(s) { container.newRestoreController() }
                    RestoreScreen(
                        controller = controller,
                        onBack = {
                            screen = Screen.Home
                            scope.launch { refresh() }
                        },
                        formatClock = container.formatClock,
                    )
                }

                Screen.Result -> {
                    val o = outcome
                    if (o == null) {
                        LaunchedEffect(Unit) { screen = Screen.Home }
                    } else {
                        ResultScreen(
                            outcome = o,
                            onDone = {
                                outcome = null
                                screen = Screen.Home
                                scope.launch { refresh() }
                            },
                            onRetry = {
                                outcome = null
                                startSync(SyncScope.All, "重试")
                            },
                        )
                    }
                }
            }
        }
    }
}

private sealed interface Screen {
    data object Home : Screen
    data object CloudConfig : Screen
    data object Scan : Screen
    data object Restore : Screen
    data object Result : Screen
}
