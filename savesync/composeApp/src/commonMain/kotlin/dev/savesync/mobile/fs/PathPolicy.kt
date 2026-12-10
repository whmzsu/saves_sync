package dev.savesync.mobile.fs

/**
 * 路径规则（平台知识的出口）。四步探针的第 3、4 步靠它，因为这两步的判据全是**平台事实**：
 * MediaProvider 白名单（Android 11+）、`Android/data` 随卸载删除、SD 卡与主存储的规则差异。
 *
 * 为什么不做成 `FileOps` 的方法：`FileOps` 是"能做什么"，`PathPolicy` 是"系统允许谁做什么"。
 * 前者跨平台通用，后者每平台一套且会随系统版本变。
 */
interface PathPolicy {

    /** 第 3 步：**模拟器自身**能否在该目录写档（我们写得进不代表它写得进）。 */
    fun peerCanWrite(path: String, emulatorId: String): PeerVerdict

    /** 第 4 步：卸载应用 / 清数据 / 重启后这个目录还在不在。 */
    fun persistenceOf(path: String): PersistenceVerdict

    /**
     * 第 5 步：这个路径是不是**宽到不该当存档根**（存储分区根、公共集合目录）。
     *
     * 与"能不能写"完全无关——`/storage/emulated/0` 可写、持久、探针也过，
     * 但它把整片存储当成一个存档根：RetroArch 的 `identify` 会把根下任意 `.srm/.sav`
     * 都认成存档并上传（别的 App 的存档、备份文件都会被卷进云端），PPSSPP 则因为
     * 找不到 `SAVEDATA/` 判成 0 个存档、界面一切正常。
     *
     * 返回**短原因**（如"存储分区根"）；拼成人话与建议是 [RootValidator] 的事。
     * 默认 `null`：不认这个概念的平台/测试不受影响。
     */
    fun scopeRisk(path: String): String? = null
}

enum class PeerVerdict {
    ALLOWED,
    DENIED,

    /** 判不了（如可移动 SD 卡、第三方 SAF 授权目录）：不拦，但要让用户看到"无法确认"。 */
    UNKNOWN,
}

/**
 * @param reason 不持久时的用户可见原因（进 `RootBinding.note`，要能直接念给用户听）。
 */
data class PersistenceVerdict(
    val persistent: Boolean,
    val reason: String? = null,
) {
    companion object {
        val OK = PersistenceVerdict(true)
        fun no(reason: String) = PersistenceVerdict(false, reason)
    }
}
