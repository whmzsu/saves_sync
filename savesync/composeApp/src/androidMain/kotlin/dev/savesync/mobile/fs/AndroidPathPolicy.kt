package dev.savesync.mobile.fs

import android.os.Build
import android.os.Environment

/**
 * 第 3、4 步的平台判据（§6.4.2）。
 *
 * 第 4 步（持久性）是硬规则，判错会直接害用户丢档：`Android/data/<包>/` 会随卸载被系统删除。
 * 第 3 步（被同步方可写）只能是启发式——我们没有能力以模拟器的身份写一次试试，
 * 而且不同 ROM 对同一路径的结论相反（盒子 116 拒顶层、X40 的 moto ROM 放行）。
 * 所以除了"少数确定持有全盘访问的模拟器"和"确定受白名单约束的公共子树"，一律返回
 * UNKNOWN 并让用户看到提示：**不替模拟器下"写不进"的判断，也不假装确定**。
 */
class AndroidPathPolicy(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    /** `/storage/emulated/0`；用运行时取值，不写死（多用户 / 工作资料会变）。 */
    private val primaryVolume: String = Environment.getExternalStorageDirectory().absolutePath,
) : PathPolicy {

    override fun peerCanWrite(path: String, emulatorId: String): PeerVerdict {
        val p = normalize(path)

        // 非主存储（可移动 SD、U 盘）：MediaProvider 规则不同，且模拟器可能持有 SAF 授权 → 判不了
        if (!p.startsWith("$primaryVolume/") && p != primaryVolume) {
            return if (p.startsWith("/storage/")) PeerVerdict.UNKNOWN else PeerVerdict.ALLOWED
        }

        // 已知持有「所有文件访问」的模拟器：不受 MediaProvider 白名单约束
        if (emulatorId in FULL_ACCESS_EMULATORS) return PeerVerdict.ALLOWED

        // Android 10 及以下没有分区存储白名单限制
        if (sdkInt < Build.VERSION_CODES.R) return PeerVerdict.ALLOWED

        val top = p.removePrefix("$primaryVolume/").substringBefore('/')
        return when (top) {
            // M0 实测：Android 13 的 MediaProvider 只允许在这两个子树下建文件
            "Download", "Documents" -> PeerVerdict.ALLOWED
            // 媒体集合目录只能走 MediaStore 插入，直接路径写会被拒；但部分 ROM 放宽 → 不武断
            "DCIM", "Pictures", "Movies", "Music", "Podcasts", "Alarms", "Ringtones", "Notifications" ->
                PeerVerdict.UNKNOWN
            // Android/data、Android/obb、Android/media 由各自包名拥有
            "Android" -> PeerVerdict.UNKNOWN
            // 其余主存储子目录（含 PPSSPP 常用的顶层 `PSP` / `ppsspp`）一律 UNKNOWN：
            // 早先按盒子 116（Android 13，MediaProvider 拒顶层新目录）把它硬判 DENIED，
            // 但 X40（moto ROM，FUSE 放宽）真机证明 PPSSPP 能在 `/sdcard/ppsspp/PSP`
            // 写出完整存档。同一路径在不同 ROM 结论相反 → 我们没有资格替模拟器下"写不进"的判断。
            // 返回 UNKNOWN：不拦用户，界面如实提示"无法确认，先让它自己存一次档"。
            // 真正的硬护栏不在这里，而在 persistenceOf（Android/data、/cache、私有目录仍拒绝）。
            else -> PeerVerdict.UNKNOWN
        }
    }

    override fun persistenceOf(path: String): PersistenceVerdict {
        val p = normalize(path)

        // 应用私有一律不持久：卸载 / 清数据即消失（documents/ 下的也一样）
        if (APP_PRIVATE.containsMatchIn(p)) {
            return PersistenceVerdict.no("在应用私有目录下，卸载或清数据会连存档一起删掉")
        }
        if (p.startsWith("/data/local/tmp") || p.startsWith("/cache/") || p == "/cache") {
            return PersistenceVerdict.no("/data/local/tmp 与 /cache 会被系统清理")
        }
        if (p.startsWith("/proc") || p.startsWith("/sys") || p.startsWith("/system") || p.startsWith("/vendor")) {
            return PersistenceVerdict.no("系统分区，重启后写入内容会丢失")
        }
        // Android/data、Android/obb、Android/media 都随所属应用卸载删除
        val segments = p.split('/')
        val androidIdx = segments.indexOf("Android")
        if (androidIdx >= 0 && androidIdx + 1 < segments.size) {
            when (segments[androidIdx + 1]) {
                "data" -> return PersistenceVerdict.no("在 Android/data 下，卸载对应模拟器会连存档一起删掉")
                "obb" -> return PersistenceVerdict.no("在 Android/obb 下，属于安装包资源区，不适合放存档")
                "media" -> return PersistenceVerdict.no("在 Android/media 下，卸载对应应用会连存档一起删掉")
            }
        }
        return PersistenceVerdict.OK
    }

    override fun scopeRisk(path: String): String? = PathScope.risk(path, primaryVolume)

    private fun normalize(path: String): String {
        var p = path.trim()
        while (p.length > 1 && p.endsWith('/')) p = p.dropLast(1)
        return if (p.isEmpty()) "/" else p
    }

    private companion object {
        /** `/data/data/<pkg>`、`/data/user/0/<pkg>`、`/data/user_de/0/<pkg>`。 */
        val APP_PRIVATE = Regex("""^/data/(data|user/\d+|user_de/\d+)/[^/]+""")


        /**
         * 持有 `MANAGE_EXTERNAL_STORAGE` 的模拟器：不受 MediaProvider 白名单约束。
         *
         * 这两条是**知识库条目，不是代码常量**——最终要挪进 `emulator.yaml` 的
         * `peerWriteAccess` 字段（加数据字段不改 SPI，§16.2 允许），M1 阶段先放在这儿。
         * RetroArch 因为在主存储根目录写 `RetroArch/`，必然持有该权限，否则它自己就存不了档。
         */
        val FULL_ACCESS_EMULATORS = setOf("retroarch")
    }
}
