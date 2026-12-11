package dev.savesync.mobile.net

/**
 * 云盘服务端预设（UI 文档 §4.5）。
 *
 * 四家实测确认：**各家 WebDAV URL 格式完全不同**，让用户输入裸 URL 是"配云盘"环节
 * 放弃率最高的地方。所以先选服务端、再把模板预填进地址框，用户只改尖括号里的内容。
 *
 * 这里只放纯数据与纯函数，不碰网络、不碰平台 API——这样模板正确性可以用单测锁住。
 */
data class ServerPreset(
    /** 稳定 id，写进配置表；新增预设不得改已有 id。 */
    val id: String,
    val label: String,
    /** 地址模板，`<...>` 是待替换占位符。 */
    val urlTemplate: String,
    /** 选中后展示在地址框下方的坑位提示。 */
    val hint: String,
    /** 密码框下方的额外提示（如坚果云必须用应用密码）。 */
    val passwordHint: String? = null,
) {
    /**
     * 选中预设时**真正写进地址框**的值（v1.51）。
     *
     * 模板含 `<...>` 占位符时留空，让模板只作 placeholder：把 `https://<地址>/` 写进值，
     * 用户直接打字/粘贴会把内容插在模板中间（`https://<地址>//http://host:8080/`），
     * 而且不点全选根本删不干净（M17 从零验收踩到）。
     * 完全确定的地址（坚果云）才预填——那个确实省一次手打，也不存在"看起来填好了其实是模板"的坑。
     */
    val prefill: String get() = if ('<' in urlTemplate) "" else urlTemplate
}

object ServerPresets {

    val nextcloud = ServerPreset(
        id = "nextcloud",
        label = "Nextcloud",
        urlTemplate = "https://<域名>/remote.php/dav/files/<用户名>/",
        hint = "用户名是登录名不是显示名；末尾斜杠不能少",
    )

    val synology = ServerPreset(
        id = "synology",
        label = "群晖 NAS",
        urlTemplate = "https://<地址>:5006/",
        hint = "先在套件中心装 WebDAV Server；默认 5006(HTTPS) / 5005(HTTP)",
    )

    val jianguoyun = ServerPreset(
        id = "jianguoyun",
        label = "坚果云",
        urlTemplate = "https://dav.jianguoyun.com/dav/",
        hint = "密码栏填「应用密码」，不是登录密码",
        passwordHint = "坚果云等服务需用「应用密码」，用登录密码一定 401",
    )

    val alist = ServerPreset(
        id = "alist",
        label = "Alist",
        urlTemplate = "http://<地址>:5244/dav/",
        hint = "先在 Alist 里加至少一个存储，否则 /dav 是空的",
    )

    /**
     * 通用 WebDAV 入口（v1.29）。
     *
     * 标签从"其他（自己填地址）"改成"WebDAV（自己填地址）"：前四家**全都是 WebDAV**，
     * 遮住协议名只留"其他"，用户会以为这是"兜底杂项"，猜不到"自己架的 WebDAV 也能连"。
     * 括号里的"自己填地址"留着，是因为它仍然要说清：这一项没有人替你猜路径。
     * id 仍是 `other`：它写进配置表，改了会让老用户的预设选择回落到默认。
     */
    val other = ServerPreset(
        id = "other",
        label = "WebDAV（自己填地址）",
        // 只预填到 host：路径各家不同（/dav/、/webdav/、/remote.php/dav/，或直接挂在根上），
        // 预填一个具体路径等于替用户猜，猜错就是"能拼出地址但必然 404"。
        // 留 `<地址>` 占位也让"这里还没改"一眼可见——和 Nextcloud 的 `<域名>` 同一个套路。
        urlTemplate = "https://<地址>/",
        hint = "把 <地址> 换成你的服务端地址；路径按实际填（常见 /dav/、/webdav/，挂在根上就不用加）",
    )

    /** 顺序即下拉顺序，"其他"固定最后。 */
    val all: List<ServerPreset> = listOf(nextcloud, synology, jianguoyun, alist, other)

    fun byId(id: String): ServerPreset = all.firstOrNull { it.id == id } ?: other

    /**
     * 用 [values] 替换模板里的 `<占位符>`；没提供的占位符原样保留，
     * 继续提示用户"这里要改"——比静默塞空串安全（空串会拼出能请求但必然 404 的地址）。
     */
    fun fill(template: String, values: Map<String, String>): String =
        PLACEHOLDER.replace(template) { m ->
            val key = m.groupValues[1]
            values[key] ?: m.value
        }

    private val PLACEHOLDER = Regex("""<([^<>]+)>""")
}
