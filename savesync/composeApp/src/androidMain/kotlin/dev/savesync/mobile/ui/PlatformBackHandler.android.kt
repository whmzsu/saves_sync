package dev.savesync.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

/**
 * Android 落地：交给 Activity 的 `OnBackPressedDispatcher`。
 *
 * 不用 `Activity.onBackPressed()` 覆写——Compose 的 BackHandler 会按
 * "最近注册的优先"分发，将来若加了弹窗/底部抽屉，它们的返回优先级天然更高。
 */
@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    BackHandler(enabled = enabled, onBack = onBack)
}
