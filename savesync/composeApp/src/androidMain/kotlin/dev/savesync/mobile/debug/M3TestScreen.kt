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

@Composable
fun M3TestScreen(context: Context, db: SaveSyncDb?) {
    var report by remember { mutableStateOf("运行中…（含真实 WebDAV，最多 25 秒）") }
    LaunchedEffect(Unit) {
        report = if (db == null) {
            "数据库未就绪，无法自检"
        } else {
            runCatching { M3SelfTest.run(context, db) }.getOrElse { "自检异常：${it.message}" }
        }
    }

    Column(
        Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
    ) {
        Text("M3 扫描确认 + 主页 + 同步自检", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            report,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
        )
    }
}
