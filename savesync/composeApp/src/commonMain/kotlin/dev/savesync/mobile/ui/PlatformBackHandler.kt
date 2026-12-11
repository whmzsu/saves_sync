package dev.savesync.mobile.ui

import androidx.compose.runtime.Composable

/**
 * 系统返回键（v1.32）。
 *
 * 只有 Android 有物理/手势返回，所以这里只声明意图，落到 `androidMain` 的
 * `OnBackPressedDispatcher`。放在 `ui` 包而不是 util：它是导航行为，不是工具函数。
 *
 * [enabled] 为 false 时**完全不拦**：主页按返回要继续退出 App——那是用户对
 * "回到桌面"的预期，吞掉它比多退一层更让人困惑。
 */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)
