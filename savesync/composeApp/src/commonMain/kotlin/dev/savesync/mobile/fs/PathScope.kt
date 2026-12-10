package dev.savesync.mobile.fs

/**
 * "这个路径宽到不该当存档根吗"——第 5 步探针的纯逻辑（架构 §6.4.2）。
 *
 * 抽成纯函数而不是留在 `AndroidPathPolicy` 里，是因为它**不依赖任何 Android API**，
 * 只有主存储路径一个入参。留在 androidMain 就只能靠真机抽样验证，而真机测不出
 * "不存在的路径"（第 1 步可达性先报错，走不到这一步）。
 *
 * 判据只回答"是不是整片存储/容器"，不回答"能不能写"：
 * `/sdcard` 可写、持久、探针全过，但当存档根会让适配器把整片存储认成存档。
 */
object PathScope {

    /**
     * @param path 已 canonical 的绝对路径
     * @param primaryVolume `/storage/emulated/0`（运行时取，多用户/工作资料会变）
     * @return 短原因（"这是手机存储的根目录"），`null` = 没意见
     */
    fun risk(path: String, primaryVolume: String): String? {
        val p = normalize(path)
        val primary = normalize(primaryVolume)

        if (p == primary) return "这是手机存储的根目录"
        if (p in STORAGE_ROOTS) return "这是存储分区根或系统目录"
        if (p.startsWith("/data/") && p.count { it == '/' } <= 2) return "这是系统数据分区"

        // 多用户 / 工作资料的主存储：/storage/emulated/10、11…（主用户 0 已被上面拦）
        if (EMULATED_ROOT.matches(p)) return "这是另一个用户（工作资料）的存储根目录"

        // 可移动存储的卷根：/storage/XXXX-XXXX（SD 卡、U 盘）与它的真实挂载点
        if (VOLUME_ROOT.matches(p)) return "这是可移动存储的卷根目录"
        if (MEDIA_RW_ROOT.matches(p)) return "这是可移动存储的卷根目录"

        // 主存储下一层的公共集合目录本身：它们是容器，不是某个模拟器的档位
        if (p.startsWith("$primary/")) {
            val rel = p.removePrefix("$primary/")
            if ('/' !in rel && rel in PUBLIC_COLLECTIONS) return "这是公共目录 $rel"
        }
        return null
    }

    private fun normalize(path: String): String {
        var p = path.trim()
        while (p.length > 1 && p.endsWith('/')) p = p.dropLast(1)
        return if (p.isEmpty()) "/" else p
    }

    /** 分区根、系统分区与它们的符号链接（`/sdcard` → `/storage/emulated/0`）。 */
    val STORAGE_ROOTS = setOf(
        "/", "/mnt", "/storage", "/storage/emulated", "/storage/self",
        "/sdcard", "/mnt/sdcard", "/storage/self/primary", "/mnt/media_rw", "/data", "/data/media", "/data/media/0",
        // 系统分区：探针写不进去（会落到 READ_ONLY），但没必要先去写一遍再报错
        "/system", "/vendor", "/product", "/odm", "/apex", "/etc", "/root", "/sbin", "/dev",
    )

    /** 主存储下一层的公共集合目录。装的是**所有 App 的东西**，不能当某个模拟器的档位。 */
    val PUBLIC_COLLECTIONS = setOf(
        "Download", "Documents", "DCIM", "Pictures", "Movies", "Music",
        "Podcasts", "Alarms", "Ringtones", "Notifications", "Android",
    )

    /** `/storage/emulated/<n>`：每个用户/工作资料各有一份，都是"整片存储"。 */
    private val EMULATED_ROOT = Regex("""^/storage/emulated/\d+$""")

    /** `/storage/XXXX-XXXX`：SD 卡 / U 盘卷根（`emulated`、`self` 已被 STORAGE_ROOTS 拦）。 */
    private val VOLUME_ROOT = Regex("""^/storage/[A-Za-z0-9_.-]+$""")

    /** `/mnt/media_rw/XXXX-XXXX`：可移动卷的真实挂载点。 */
    private val MEDIA_RW_ROOT = Regex("""^/mnt/media_rw/[A-Za-z0-9_.-]+$""")
}
