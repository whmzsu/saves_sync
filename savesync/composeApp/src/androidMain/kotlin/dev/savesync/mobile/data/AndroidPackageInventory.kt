package dev.savesync.mobile.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.savesync.mobile.spi.KnownPackages
import dev.savesync.mobile.spi.PackageInventory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `PackageInventory` 的安卓实现（架构 §4.1.1 的 L1 层）。
 *
 * ## 两条查询路径，不能只留一条
 *
 * `targetSdk 29` 按理不受 Android 11 的包可见性限制，`getInstalledPackages(0)` 直接拿全量。
 * 但 **ColorOS 14 用运行时权限 `com.android.permission.GET_INSTALLED_APPS` 把它裁成"只返回自己"**
 * （OnePlus 9R 实测，`prot=dangerous`，用户允许后即恢复全量，见 [KnownPackages] 的说明）。
 * 这种情况下全量查询的返回值**不是空表而是只有自己**，光判"空"发现不了——必须判
 * "除自己以外还有没有别人"。
 *
 * 所以：全量查得到 >1 个包就走全量（AOSP / MIUI / 盒子 / 已授权的 ColorOS 都是这条）；
 * 只剩自己（用户没给权限或拒了）就按 [KnownPackages] 逐个 `getPackageInfo` 查——这些包都在
 * manifest `<queries>` 里声明过，按 Android 11+ 正式语义一定可见，不依赖任何厂商权限。
 */
class AndroidPackageInventory(private val context: Context) : PackageInventory {

    override suspend fun installed(): Map<String, String?> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val all = runCatching {
            pm.getInstalledPackages(0).associate { it.packageName to it.versionName }
        }.onFailure {
            Log.w(TAG, "读取已安装应用失败，改为逐个查询", it)
        }.getOrDefault(emptyMap())

        // "只有自己" = 被裁过。不能用 isEmpty() 判断：被裁时返回的是 [自己]，不是空表
        if (all.keys.any { it != context.packageName }) {
            Log.i(TAG, "全量查询 ${all.size} 个包")
            return@withContext all
        }
        Log.i(TAG, "全量查询只有自己（${all.size} 个），改为逐个查询 ${KnownPackages.ALL.size} 个已知包")

        val fallback = HashMap<String, String?>()
        for (pkg in KnownPackages.ALL) {
            // 查询本身失败 = 不可见或没装，两种情况对调用方都是"没有这个模拟器"
            val info = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull() ?: continue
            // 已装但 versionName 为 null 也要放进去：适配器只判 containsKey，
            // 漏掉等于"装了这个模拟器却说没装"
            fallback[pkg] = info.versionName
        }
        if (fallback.isEmpty()) {
            Log.w(TAG, "全量查询被裁且逐个查询也没命中：检查 manifest <queries> 是否覆盖 KnownPackages")
        }
        fallback
    }

    private companion object {
        const val TAG = "SaveSync/PkgInventory"
    }
}
