package dev.savesync.mobile.fs

/**
 * SAF 目录选择器返回的 tree document id → 可写的绝对路径。
 *
 * `ACTION_OPEN_DOCUMENT_TREE` 给的是 `content://` URI，而本 App 的整条读写链都走绝对路径
 * （targetSdk 29 + legacy 全盘访问）。所以这里**只把 SAF 当目录浏览器用**：从 URI 里解出
 * 用户选中的绝对路径，真正的探针与同步仍走 [FileOps] 的绝对/规范路径，不持有 URI 授权。
 * 这样避开"SAF 授权目录"和"绝对路径"两套机制打架的问题，也和 §6.2 的廉价 ROM 降级一致：
 * 拿不到绝对路径就返回 null，让用户手填，绝不假装选成功。
 *
 * Android 的 externalstorage provider 文档 id 形如：
 * - `primary:PSP`          主存储 → `/storage/emulated/0/PSP`
 * - `primary:Documents/PSP` 主存储子目录
 * - `1234-ABCD:PSP`        SD 卡卷 → `/storage/1234-ABCD/PSP`
 * - `raw:/storage/...`      部分 ROM 直接给绝对路径
 * - `primary:`（空相对路径）是存储分区根——返回 null，交给 scopeRisk 那类护栏都不许当存档根
 *
 * 第三方 provider（云盘、厂商文件管理器）的 id 不是这套格式 → 返回 null 走降级，不猜。
 */
object TreeDocumentId {

    /**
     * @param docId `DocumentsContract.getTreeDocumentId(uri)` 的返回值
     * @param primaryVolume 主存储根，运行时取 [android.os.Environment]，不写死（多用户/工作资料会变）
     * @return 绝对路径；null = 无法可靠还原（根、第三方 provider、格式异常）
     */
    fun toPath(docId: String?, primaryVolume: String = "/storage/emulated/0"): String? {
        val id = docId?.trim().takeUnless { it.isNullOrEmpty() } ?: return null

        // 部分 ROM 直接给绝对路径
        if (id.startsWith("raw:")) {
            val p = id.removePrefix("raw:")
            return p.takeIf { it.startsWith("/") && it.length > 1 }
        }

        val colon = id.indexOf(':')
        if (colon <= 0) return null
        val volume = id.substring(0, colon)
        val rel = id.substring(colon + 1).trimStart('/')
        if (rel.isEmpty()) return null // 存储分区根，不能当存档根

        return when (volume) {
            "primary", "home" -> "$primaryVolume/$rel".normalizeSlashes()
            else -> {
                // SD 卡卷 id：形如 1234-ABCD。只接受这种格式，避免把奇怪的 provider 名
                // 拼成一条看似合法、实际不存在的路径（"界面不说假话"）。
                if (volume.matches(SD_CARD_VOLUME)) "/storage/$volume/$rel".normalizeSlashes() else null
            }
        }
    }

    private fun String.normalizeSlashes(): String = replace(Regex("/+"), "/")

    /** Android 可移动存储卷 id：8 位十六进制，中间一个连字符（4-4）。 */
    private val SD_CARD_VOLUME = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")
}
