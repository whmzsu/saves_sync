package dev.savesync.mobile.debug

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.savesync.mobile.db.SaveSyncDb

/**
 * `adb shell am start ... --ez m4test true` 入口（debug 构建专用）。
 *
 * 自检要跑真实 WebDAV，最长 30 秒，所以放在 LaunchedEffect 里同步阻塞主线程——
 * 这是调试屏，不值得为它引入协程调度与进度上报。
 */
@Composable
fun M4TestScreen(context: Context, db: SaveSyncDb?) = DebugReportScreen("M4 换机下拉自检") {
    if (db == null) {
        "数据库未就绪，无法自检"
    } else {
        runCatching { M4SelfTest.run(context, db) }.getOrElse { "自检异常：${it.message}" }
    }
}

/** `--ez m5test true`：目录安全护栏（v1.20），只跑本地判定，不联网。 */
@Composable
fun GuardTestScreen(context: Context, db: SaveSyncDb?) = DebugReportScreen("M5/M6 护栏 + 启动重验自检") {
    runCatching { GuardSelfTest.run(context, db) }.getOrElse { "自检异常：${it.message}" }
}

@Composable
private fun DebugReportScreen(title: String, block: suspend () -> String) {
    var report by remember { mutableStateOf("运行中…") }
    LaunchedEffect(Unit) { report = block() }

    Column(
        Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
    }
}
