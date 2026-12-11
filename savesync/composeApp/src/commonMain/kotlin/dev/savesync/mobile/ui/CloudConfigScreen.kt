package dev.savesync.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.savesync.mobile.net.PreflightReport
import dev.savesync.mobile.net.ServerPresets

/**
 * 云盘配置页（UI 文档 §4.5）。
 *
 * 竖屏单列、可滚动。服务端下拉选中即预填地址模板；「测试连接」跑六项预检，
 * 逐项展示结果;前 3 项任一不过，保存按钮禁用——避免"存了却同步不了"。
 * 所有状态与动作都在 [CloudConfigController]，这里只做渲染。
 */
@Composable
fun CloudConfigScreen(
    controller: CloudConfigController,
    onBack: () -> Unit,
) {
    val form by controller.state
    var expanded by remember { mutableStateOf(false) }
    // 密码明文开关（v1.30）：服务端的应用密码常常是一串随机字符，打错了只会得到 401，
    // 用户没法自查。默认仍然遮住；它是页面内状态，离开这一页再回来又会回到遮住。
    var showPassword by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val preset = ServerPresets.byId(form.presetId)

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("返回") }
                Spacer(Modifier.weight(1f))
                Text("连接云盘", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.padding(horizontal = 24.dp))
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                "存档会存在你的云盘里，换设备时从那里取。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            // ── 服务端下拉 ────────────────────────────────────────────────
            Text("服务端", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(4.dp))
            Box {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expanded = true },
                ) {
                    Text(
                        preset.label,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.fillMaxWidth(0.9f),
                ) {
                    ServerPresets.all.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p.label) },
                            onClick = {
                                controller.selectPreset(p.id)
                                expanded = false
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                preset.hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            // ── 地址 ──────────────────────────────────────────────────────
            OutlinedTextField(
                value = form.url,
                onValueChange = { controller.editUrl(it) },
                label = { Text("WebDAV 地址") },
                // 骨架放在 placeholder 里：它只是提示，不会被当成已填好的值（v1.51）
                placeholder = { Text(preset.urlTemplate) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            if (preset.id == "nextcloud") {
                Text(
                    "把 <域名> 和 <用户名> 换成你的，末尾斜杠不能少",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))

            // ── 账号 / 密码 ───────────────────────────────────────────────
            OutlinedTextField(
                value = form.username,
                onValueChange = { controller.editUsername(it) },
                label = { Text("账号") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = form.password,
                onValueChange = { controller.editPassword(it) },
                label = { Text("密码") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                // 明文时换成普通键盘，否则系统仍按密码键盘走（不给联想、看不见已输入内容的预览）
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (showPassword) KeyboardType.Text else KeyboardType.Password,
                ),
                trailingIcon = {
                    // 用文字而不是眼睛图标：material-icons 要多引一个几 MB 的包，
                    // 而本项目其它处也都是文字按钮
                    TextButton(onClick = { showPassword = !showPassword }) {
                        Text(if (showPassword) "隐藏" else "显示")
                    }
                },
            )
            if (preset.passwordHint != null) {
                Text(
                    preset.passwordHint!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(16.dp))

            // ── 测试连接 ──────────────────────────────────────────────────
            Button(
                onClick = { scope.launch { controller.testConnection() } },
                enabled = !form.testing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (form.testing) {
                    CircularProgressIndicator(
                        modifier = Modifier.height(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.padding(horizontal = 8.dp))
                    Text("正在连接…")
                } else {
                    Text("测试连接")
                }
            }
            Spacer(Modifier.height(8.dp))

            if (form.message.isNotEmpty()) {
                val msgColor = if (form.report?.canSave == true) {
                    MaterialTheme.colorScheme.primary
                } else if (form.testing) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                }
                Text(
                    form.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = msgColor,
                )
                Spacer(Modifier.height(8.dp))
            }

            form.report?.let { PreflightResultList(it) }

            Spacer(Modifier.height(16.dp))
            Text(
                "⚠ 建议使用 HTTPS。HTTP 会让密码明文传输。\n🔒 密码保存在系统 Keystore（AES-GCM），不会明文落盘；不需要指纹。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))

            // ── 取消 / 保存 ───────────────────────────────────────────────
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(
                    onClick = {
                        scope.launch {
                            if (controller.saveConfig()) onBack()
                        }
                    },
                    enabled = form.report?.canSave == true && !form.testing,
                    modifier = Modifier.weight(1f),
                ) { Text("保存") }
            }
        }
    }
}

@Composable
private fun PreflightResultList(report: PreflightReport) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            report.checks.forEach { c ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    val mark = when {
                        c.ok -> "✓"
                        c.blocking -> "✗"
                        else -> "!"
                    }
                    val color = when {
                        c.ok -> MaterialTheme.colorScheme.primary
                        c.blocking -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.tertiary
                    }
                    Text(mark, color = color, style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.padding(horizontal = 4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${c.label}  ${c.detail}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
