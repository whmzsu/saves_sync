package dev.savesync.mobile.net

import dev.savesync.mobile.util.sha256Hex
import dev.savesync.mobile.util.utcCompact
import dev.savesync.mobile.util.utcParseCompact

/**
 * WebDAV 协议常量与编解码（架构 §8.3 / §8.6）。
 *
 * 这些字符串是**协议的一部分**：改了就等于换了一代远端布局，旧版本目录全部失配（§16.2 第 5 条）。
 */
object DavProtocol {

    const val ROOT = "/save-sync/v1"
    const val GAMES = "games"
    const val TRASH = "_trash"

    /**
     * 设备清单目录（v1.19 新增）。
     *
     * 每个设备只写自己那一份 `devices/<device8>/manifest.txt`——**没有共享可写文件**，
     * 因此不会变成新的写冲突点（§8.3 拒绝共享清单的理由）。老客户端完全不看这个目录，
     * 新客户端在旧数据上读到"没有清单"→ 换机下拉为空，不会拉错档。
     */
    const val DEVICES = "devices"
    const val MANIFEST = "manifest.txt"
    const val VERSION_SUFFIX = ".sav"

    /** 上传中的临时名前缀；`list()` 必须忽略它们（否则会把半个文件当版本）。 */
    const val TMP_PREFIX = ".tmp-"

    /**
     * 单段安全名（§8.3）：保留 `[A-Za-z0-9._-]`，其余字符一律替换为 `_`；
     * **发生过替换时追加 `-<sha256 前 8 位>`**，保证 `a/b` 与 `a_b` 不碰撞。
     *
     * 为什么不用百分号编码：`retroarch:snes9x/Super Mario World` 里的 `/` 编成 `%2F` 后，
     * Apache 会在解码阶段把它当路径分隔符，`MKCOL .../retroarch%3Asnes9x%2FSuper%20Mario%20World`
     * 直接 404（M3 真机实测，两个 RetroArch 存档全部失败）。百分号编码是否被服务端二次解码
     * 也没有统一标准，所以干脆不依赖它——路径段只用"文件名安全字符 + 短 hash"。
     */
    fun esc(value: String): String {
        val sb = StringBuilder(value.length + 9)
        var replaced = false
        for (ch in value) {
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') {
                sb.append(ch)
            } else {
                sb.append('_')
                replaced = true
            }
        }
        // 没有替换就不动：versionKey 全是安全字符，加了后缀会让 parseVersionKey 解析不出来
        if (!replaced) return sb.toString()
        return sb.append('-').append(sha256Hex(value.encodeToByteArray()).take(8)).toString()
    }

    /**
     * 相对路径转义：**按段**转义后用 `/` 连接，保留存档本身的层级
     * （`SAVEDATA/ULJS00001/DATA.BIN` 要变成三层，不是一层）。
     */
    fun escPath(relative: String): String =
        relative.split('/').filter { it.isNotEmpty() }.joinToString("/") { esc(it) }

    fun percentDecode(s: String): String {
        if (s.indexOf('%') < 0) return s
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = hexVal(s[i + 1])
                val lo = hexVal(s[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            out.add(c.code.toByte())
            i++
        }
        return out.toByteArray().decodeToString()
    }

    /** `v<UTC yyyyMMdd'T'HHmmss'Z'>-<device8>-<checksum8>.sav`（§3.4）。 */
    fun versionKey(
        uploadedAtMillis: Long,
        deviceId: String,
        checksumFull: String,
        slotKind: SlotKindTag,
    ): String {
        val device = deviceId.filter { it.isLetterOrDigit() }.take(8).padEnd(1, 'x')
        val key = "v" + utcCompact(uploadedAtMillis) + "-" + device + "-" + checksumFull.take(8)
        return if (slotKind == SlotKindTag.DIRECTORY) key else key + VERSION_SUFFIX
    }

    fun parseVersionKey(name: String): ParsedVersionKey? {
        val base = if (name.endsWith(VERSION_SUFFIX)) name.dropLast(VERSION_SUFFIX.length) else name
        val m = VERSION_RE.matchEntire(base) ?: return null
        val (ts, device, ck) = m.destructured
        return ParsedVersionKey(
            versionKey = name,
            uploadedAt = utcParseCompact(ts),
            deviceId = device,
            checksum8 = ck,
        )
    }

    fun gameDir(gameId: String): String = "$ROOT/$GAMES/${esc(gameId)}"

    fun devicesDir(): String = "$ROOT/$DEVICES"

    /** 设备目录名与 `versionKey` 里的 `device8` 同一套规则（去连字符取前 8 位）。 */
    fun deviceShort(deviceId: String): String =
        deviceId.filter { it.isLetterOrDigit() }.take(8).padEnd(1, 'x')

    fun deviceDir(deviceId: String): String = "${devicesDir()}/${deviceShort(deviceId)}"

    fun manifestUrl(deviceId: String): String = "${deviceDir(deviceId)}/$MANIFEST"

    fun slotDir(gameId: String, slotPath: String): String = "${gameDir(gameId)}/${escPath(slotPath)}"

    fun versionUrl(gameId: String, slotPath: String, versionKey: String): String =
        "${slotDir(gameId, slotPath)}/${esc(versionKey)}"

    fun trashUrl(gameId: String, slotPath: String, uniqueName: String): String =
        "$ROOT/$TRASH/${esc(gameId)}/${escPath(slotPath)}/$uniqueName"

    fun checksumOf(bytes: ByteArray): String = sha256Hex(bytes)

    private val VERSION_RE = Regex("""^v(\d{8}T\d{6}Z)-([0-9A-Za-z]{1,8})-([0-9a-f]{8})$""")

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}

/** 远端条目形态；目录 = 多文件存档的一个版本。 */
enum class SlotKindTag { FILE, DIRECTORY }

data class ParsedVersionKey(
    val versionKey: String,
    val uploadedAt: Long,
    val deviceId: String,
    val checksum8: String,
)
