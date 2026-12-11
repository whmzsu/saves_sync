package dev.savesync.mobile.data

import android.app.ActivityManager
import android.content.Context
import android.os.Process

/**
 * 模拟器是不是还在跑（v1.44，本地还原前检查）。
 *
 * 返回 `null` 表示**判断不了**，不是"没在跑"：安卓 5.1 起 `runningAppProcesses`
 * 对第三方只返回自己的进程，10+ 更严。把 `null` 当成 `false` 去写回，就是在赌
 * 用户已经退出——这个项目不赌，界面会据此要求用户自己确认。
 */
object AndroidProcessProbe {

    fun isRunning(context: Context, packageName: String): Boolean? {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val processes = runCatching { am.runningAppProcesses }.getOrNull() ?: return null
        if (processes.isEmpty()) return null
        val mine = Process.myUid()
        // 列表里只有自己的进程：这台系统没给第三方看别人进程的权限
        if (processes.none { it.uid != mine }) return null
        return processes.any {
            it.processName == packageName || it.processName.startsWith("$packageName:")
        }
    }
}
