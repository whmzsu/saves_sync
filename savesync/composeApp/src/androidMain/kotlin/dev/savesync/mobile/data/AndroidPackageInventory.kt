package dev.savesync.mobile.data

import android.content.Context
import dev.savesync.mobile.spi.PackageInventory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `PackageInventory` 的安卓实现（架构 §4.1.1 的 L1 层）。
 *
 * `targetSdk 29` 不受 Android 11 的包可见性限制（那条只对 targetSdk ≥ 30 生效），
 * 所以直接拿全量包列表，不需要 `QUERY_ALL_PACKAGES`、也不需要 `<queries>` 白名单。
 * 这是 targetSdk 29 决策（§13）的附带收益。
 */
class AndroidPackageInventory(private val context: Context) : PackageInventory {

    override suspend fun installed(): Map<String, String?> = withContext(Dispatchers.IO) {
        runCatching {
            context.packageManager.getInstalledPackages(0)
                .associate { it.packageName to it.versionName }
        }.getOrDefault(emptyMap())
    }
}
