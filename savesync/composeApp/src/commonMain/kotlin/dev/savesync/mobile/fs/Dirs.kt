package dev.savesync.mobile.fs

/**
 * 逐级建目录，**保留** `FileOps.mkdirs` 的"父目录必须已存在"语义（不越权造路径）。
 *
 * ## 为什么需要它
 *
 * `FileOps.mkdirs` 是刻意只建最后一级的（见 `AndroidFileOps` 的注释：允许它建整条路径，
 * 用户少打一个字符就会凭空造出一串目录，然后同步 0 条、界面一切正常）。这个约束对
 * **用户输入路径**是对的，但引擎内部那些"我确定要在这里落文件"的场景（下载云端目录、
 * 写回槽位）反而被它坑：一次传两层新目录会返回 `false` 且不报错，紧接着
 * `FileOutputStream` 抛 `写入失败：<看着完全正常的路径>`，极难定位。
 *
 * 2026-12-13 实测踩到：3DS 槽位是 `data/00000001/savedata.dat`，`data/` 与 `00000001/`
 * 两层都是新目录 → 恢复 100% 失败，而报错路径长得跟成功路径一模一样。
 *
 * 逐级调 `mkdirs` 就把两者都满足了：每一级都必须父已存在，等价于"只建这条路径的延伸"，
 * 不会把 `/storag/emulated/0`（少个 e）认成有效根。
 */
fun FileOps.mkdirsDeep(path: String): Boolean {
    val p = path.trimEnd('/')
    if (p.isEmpty()) return true
    if (kind(p) == EntryKind.DIRECTORY) return true
    val parent = p.substringBeforeLast('/', "")
    // 到根（`/x` 的父是空串）还不存在：说明这条路径本身有问题，不凭空造
    if (parent.isEmpty()) return false
    if (!mkdirsDeep(parent)) return false
    return mkdirs(p) || kind(p) == EntryKind.DIRECTORY
}
