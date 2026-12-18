package dev.savesync.mobile.net

import dev.savesync.mobile.domain.PlatformTag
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
    /**
     * 地址归一化（v1.51）。
     *
     * 用户完全可能把应用自己的命名空间一起粘进来：`https://host/save-sync/v1/`。
     * 我们随后会在它下面再拼一次 [ROOT]，请求就打到 `/save-sync/v1/save-sync/v1` → 404，
     * 而预检只会说"路径不存在，请检查地址里的目录名和末尾斜杠"——人被指向错误的方向
     * （M17 从零验收实测踩到）。所以先剥掉一次，再统一补末尾斜杠。
     */
    fun normalizeBase(raw: String): String {
        val t = raw.trim().trimEnd('/')
        val stripped = if (t.endsWith(ROOT)) t.dropLast(ROOT.length) else t
        return if (stripped.isEmpty()) "" else "$stripped/"
    }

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

    /**
     * **目录版本内部文件名**的可逆转义（v1.79）。
     *
     * 为什么不能复用 [esc]：那个是**有损**的（不安全字符全变 `_` 再补一个 sha 短码），
     * 对槽位目录名无所谓——恢复目标是从本地库里的 `slotPath` 拼出来的，云端叫什么都行。
     * 但**版本目录里面**的文件名会被原样写回本地：一旦有损，
     *
     * - 恢复出来的文件名就变了（`SLUS-20062 (0F32A1C4).00.p2s` → `SLUS-20062__0F32A1C4_.00.p2s-170b3b35`），
     *   模拟器按原文件名找不到档，用户看到的是"恢复成功、进游戏还是旧档"；
     * - 引擎写回前的聚合校验还会当场报"checksum 与内容不符"——因为聚合值里带相对路径。
     *   （PS2 的 `sstates/` 正是这种名字，2026-12-14 真机实测撞上。）
     *
     * 方案：只保留 `[A-Za-z0-9._-]`，其余按 UTF-8 字节写成 `~HH`（`~` 本身写 `~7E`）。
     * 全是 URL 路径里的 unreserved/安全字符，不需要服务端配合解码，也能原样还原。
     * 代价是云端文件名比本地长一点（每个空格变 3 个字符），不影响任何判据。
     */
    fun escLeaf(name: String): String {
        val sb = StringBuilder(name.length + 8)
        for (b in name.encodeToByteArray()) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') {
                sb.append(ch)
            } else {
                sb.append('~').append(HEX[c shr 4]).append(HEX[c and 0x0F])
            }
        }
        return sb.toString()
    }

    /** [escLeaf] 的逆运算；不是 `~HH` 形态的原样保留（兼容历史上按 [esc] 存下的名字）。 */
    fun unescLeaf(name: String): String {
        if (name.indexOf('~') < 0) return name
        val out = ArrayList<Byte>(name.length)
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c == '~' && i + 2 < name.length) {
                val hi = hexVal(name[i + 1])
                val lo = hexVal(name[i + 2])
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

    /** 相对路径逐段转义（保留层级），与 [escLeaf] 配对使用。 */
    fun escLeafPath(relative: String): String =
        relative.split('/').filter { it.isNotEmpty() }.joinToString("/") { escLeaf(it) }

    /** 相对路径逐段还原。 */
    fun unescLeafPath(relative: String): String =
        relative.split('/').filter { it.isNotEmpty() }.joinToString("/") { unescLeaf(it) }

    private const val HEX = "0123456789abcdef"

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

    /**
     * `v<UTC yyyyMMdd'T'HHmmss'Z'>-<device8>-<checksum8>[-<平台段>].sav`（§3.4）。
     *
     * [platform] 只给即时存档用（`<abi>-o<sdk>-<模拟器/核心版本>`，见 [PlatformTag]）。
     * 电池存档不带：它谁都能用，标上只会让恢复页多一层没意义的筛选。
     * 老客户端上传的名字没有这一段，`parseVersionKey` 照样认（平台段为 null）。
     */
    fun versionKey(
        uploadedAtMillis: Long,
        deviceId: String,
        checksumFull: String,
        slotKind: SlotKindTag,
        platform: String? = null,
    ): String {
        val device = deviceId.filter { it.isLetterOrDigit() }.take(8).padEnd(1, 'x')
        val key = "v" + utcCompact(uploadedAtMillis) + "-" + device + "-" + checksumFull.take(8) +
            (platform?.takeIf { it.isNotEmpty() }?.let { "-$it" } ?: "")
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
            // 第 4 组可选：没有就是老版本名（或电池存档），"不知道"而不是"一样"
            platform = m.groupValues.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let(PlatformTag::parse),
        )
    }

    /**
     * 回收站里的名字是"版本名 + `-<归档毫秒>`"（见 [trashUrl]）。
     *
     * 只认"去掉结尾 `-<毫秒>` 之后还能被 [parseVersionKey] 认出来"的名字——这样既不会把
     * 槽位目录名当版本（一条 DELETE 就能删掉整个槽位的回收站），也不会因为版本名里多了
     * 平台段（`a64-o34-ra-snes9x`）就认不出来。
     *
     * [ArchivedVersionReader]（墓碑收敛）与 `WebDavBackend.sweepTrash`（到期清扫）**共用
     * 这一份解析**：两边各写一遍，早晚会出现"清扫认得、收敛不认得"这种半瘫状态。
     */
    fun parseArchivedName(name: String): ParsedArchive? {
        val cut = name.lastIndexOf('-')
        if (cut <= 0) return null
        val at = name.substring(cut + 1).toLongOrNull() ?: return null
        if (at <= 0L) return null
        val key = parseVersionKey(name.substring(0, cut)) ?: return null
        return ParsedArchive(key, at)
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

    /**
     * 旁路元数据目录（v0.3.44）：槽位目录下的 `.meta/`，每个版本一份「相对路径 → 原 mtime」表。
     *
     * 为什么不放进版本目录里：版本目录下的一切都会被当成存档内容（递归下载、目录聚合校验），
     * 多一个文件就会污染校验和，也会被旧客户端原样写回本地。放在槽位目录下则被 `list()` 的
     * [parseVersionKey] 过滤掉（`metaUrl` 里的文件名仍是合法版本名，但目录名 `.meta` 不是版本），
     * 旧客户端不会把它当版本，新客户端读不到就当"这版没带时间"，照老路恢复。
     */
    const val META_DIR = ".meta"

    fun metaDir(gameId: String, slotPath: String): String = "${slotDir(gameId, slotPath)}/$META_DIR"

    fun metaUrl(gameId: String, slotPath: String, versionKey: String): String =
        "${metaDir(gameId, slotPath)}/${esc(versionKey)}"

    fun trashUrl(gameId: String, slotPath: String, uniqueName: String): String =
        "$ROOT/$TRASH/${esc(gameId)}/${escPath(slotPath)}/$uniqueName"

    fun checksumOf(bytes: ByteArray): String = sha256Hex(bytes)

    /**
     * 第 4 组是平台段（v1.45，可选）：`a64-o34` / `a64-o34-ra-snes9x`。
     * 老版本名没有它，正则的 `?` 让两种名字都能解析——**不能强制**，云端躺着
     * 一堆 v1.44 之前上传的文件，读不出来就等于把历史版本全废了。
     */
    private val VERSION_RE =
        Regex("""^v(\d{8}T\d{6}Z)-([0-9A-Za-z]{1,8})-([0-9a-f]{8})(?:-([a-z][0-9]{2}-o\d{1,3}(?:-[a-z0-9._-]{1,24})?))?$""")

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
    /** 平台段（v1.45）；null = 老版本名，或上传它的客户端没报运行环境。 */
    val platform: PlatformTag? = null,
)

/**
 * 归档名解析结果（v1.77）：回收站里那一条到底是哪一版、什么时候进去的。
 *
 * [key] 里的 `versionKey` 是**去掉归档时刻**的原版本名——它才是 `list()` 能认出来的那个名字。
 */
data class ParsedArchive(
    val key: ParsedVersionKey,
    val archivedAt: Long,
)
