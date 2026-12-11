package dev.savesync.mobile.ui

/**
 * 主页第一行的文案（UI §4.2 态 B）。
 *
 * 这一行里唯一会出错的是**云端存档数**：它不是每次同步都重新数的，而是"测试连接"那次
 * （[dev.savesync.mobile.net.DavPreflight.countRemoteSaves]）数完就存进 `app_setting`。
 * 之后每成功同步一轮，云端就不再是那个数了——此时还用现在时说"云端 0 个存档"，
 * 会和下方那行的"已同步"并排出现，用户只会得出一个结论：同步没生效。
 *
 * 所以按"测量之后有没有再同步过"分两种口径：
 * - 没同步过 → 现在时"云端 N 个存档"（测到的就是现状）
 * - 同步过 → 过去时"上次测到云端 N 个存档"（明确这是一个旧测量，不是现状）
 *
 * 为什么不干脆藏掉：这个数是"云端到底有没有东西"的唯一线索，换机/恢复前要看它。
 * 藏掉等于把用户唯一能判断的信息删了；改成过去时既不丢信息也不说假话。
 */
object CloudLineText {

    fun of(
        configured: Boolean,
        remoteCount: Int,
        /** 那次测量的时刻（`CloudConfig.connectedAt`）；0 = 不知道什么时候测的。 */
        measuredAt: Long,
        lastFullSuccessAt: Long?,
    ): String {
        if (!configured) return "尚未连接云盘"
        if (remoteCount < 0) return "已连接"
        val stale = lastFullSuccessAt != null && lastFullSuccessAt > measuredAt
        // 口径必须写明「份版本」：这个数数的是**版本快照**（同一个存档上传两次就是两份），
        // 而下方每行数的是**本地存档单元**。都叫"个存档"时，用户会拿它们相减对不上，
        // 然后合理地以为同步没生效——真机上 14+6 对 12 就是这么来的。
        return if (stale) "已连接 · 上次测到云端 $remoteCount 份存档版本"
        else "已连接 · 云端 $remoteCount 份存档版本"
    }
}
