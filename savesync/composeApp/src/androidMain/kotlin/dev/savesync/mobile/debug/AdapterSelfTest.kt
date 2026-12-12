package dev.savesync.mobile.debug

import android.content.Context
import android.util.Log
import dev.savesync.mobile.data.AndroidPackageInventory
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.ResourceRef
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.domain.SaveKind
import dev.savesync.mobile.domain.SlotKind
import dev.savesync.mobile.emulator.PpssppAdapter
import dev.savesync.mobile.emulator.RetroArchAdapter
import dev.savesync.mobile.fs.AndroidFileOps
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.sync.RootValidator

/**
 * 适配器的**真机**自检（§10 接入测试集）。
 *
 * 单测用内存文件系统咬住了规则；这里验的是"真实存档长什么样"：
 * PPSSPP 的 `PARAM.SFO` 真的能解出中日英标题、RetroArch 的两种布局真的都在这台机器上、
 * 写回真的能落到 `/sdcard` 上（legacy 权限那套只在真机成立）。
 *
 * 夹具由宿主机推入（见 `docs/M1-骨架报告.md` 的 adb 命令），本自检**只读**，
 * 唯一写操作是最后一步写回测试（写的是夹具自己的 `DATA.BIN`）。
 *
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez adaptertest true`
 */
object AdapterSelfTest {

    private const val PSP = "/storage/emulated/0/Documents/PSP"
    private const val RA = "/storage/emulated/0/RetroArch/saves"
    private const val GAME = "ULJM05440"

    suspend fun run(context: Context): String {
        val sb = StringBuilder()
        var pass = 0
        var fail = 0

        fun check(name: String, ok: Boolean, detail: String = "") {
            if (ok) pass++ else fail++
            sb.appendLine((if (ok) "PASS " else "FAIL ") + name + if (detail.isEmpty()) "" else "  [$detail]")
        }

        val fs = AndroidFileOps()
        val policy = AndroidPathPolicy()
        val inventory = AndroidPackageInventory(context)
        val validator = RootValidator(fs, policy)
        val ppsspp = PpssppAdapter(fs, inventory)
        val retro = RetroArchAdapter(fs, inventory)

        // ---------------------------------------------------------- PPSSPP
        val pspInstance = ppsspp.discover().firstOrNull()
        check("PPSSPP 已安装且被发现", pspInstance != null)
        if (pspInstance == null) {
            sb.appendLine("（没装 PPSSPP，跳过剩余 PPSSPP 用例）")
        } else {
            check("PPSSPP 版本名非空", !pspInstance.versionName.isNullOrBlank(), "${pspInstance.versionName}")

            val root = pspInstance.roots.firstOrNull()
            check("PPSSPP 找到存档根", root != null, pspInstance.roots.joinToString { it.path })
            if (root != null) {
                check("PPSSPP 根路径是记忆棒", root.path == PSP, root.path)
                check(
                    "免 root 下根来源不是 DETECTED（memstick_dir.txt 不可读）",
                    root.source != RootSource.DETECTED,
                    root.source.name,
                )

                // 真机走一遍四步探针，拿到 READ_WRITE 才能枚举槽位
                val v = validator.validate(root.path, ppsspp.id)
                check("PPSSPP 根四步探针通过", v.capability == RootCapability.READ_WRITE,
                    "${v.capability} ${v.message ?: ""}")

                val binding = root.copy(capability = v.capability)
                val slots = ppsspp.identify(binding)
                check("PPSSPP 枚举出存档槽位", slots.isNotEmpty(), "slots=${slots.size}")
                check(
                    "电池存档是目录型",
                    slots.any { it.kind == SlotKind.DIRECTORY && it.game.gameId == "psp:$GAME" },
                    slots.joinToString { "${it.game.gameId}:${it.kind}" },
                )
                check(
                    "状态存档被识别且默认不跨端",
                    slots.any { it.saveKind == SaveKind.STATE && !it.saveKind.portable },
                    "state=${slots.count { it.saveKind == SaveKind.STATE }}",
                )

                val battery = slots.firstOrNull { it.game.gameId == "psp:$GAME" }
                if (battery == null) {
                    sb.appendLine("（缺夹具 psp:$GAME，跳过显示名 / 图标 / 写回用例）")
                } else {
                    val id = ppsspp.identityOf(battery)
                    check(
                        "PARAM.SFO 解出 TITLE",
                        id.displayName == "Monster Hunter Portable 3rd",
                        id.displayName,
                    )
                    val icon = ppsspp.iconPathOf(battery)
                    check("ICON0.PNG 作为图标路径", icon != null && fs.kind(icon) == dev.savesync.mobile.fs.EntryKind.FILE,
                        "${icon}")

                    // 写回：从缓存目录拷一组文件进去（模拟下载整目录版本）
                    val srcDir = context.cacheDir.absolutePath + "/adapter-selftest"
                    fs.mkdirs(srcDir)
                    val newData = "selftest-${System.currentTimeMillis()}".encodeToByteArray()
                    fs.writeBytes("$srcDir/DATA.BIN", newData)
                    val wb = ppsspp.writeBack(battery, ResourceRef.FsPath(srcDir))
                    check("目录型写回成功", wb.isSuccess, "${wb.exceptionOrNull()?.message}")
                    val readBack = fs.readBytes("$PSP/SAVEDATA/$GAME/DATA.BIN")
                    check("写回内容读回一致", readBack != null && readBack.contentEquals(newData),
                        "size=${readBack?.size}")

                    val badWb = ppsspp.writeBack(battery, ResourceRef.FsPath("$srcDir/DATA.BIN"))
                    check("目录槽位拒绝文件源（不写半个存档）", badWb.isFailure)
                }
            }
        }

        // ------------------------------------------------------- RetroArch
        val raInstance = retro.discover().firstOrNull()
        check("RetroArch 已安装且被发现", raInstance != null)
        if (raInstance == null) {
            sb.appendLine("（没装 RetroArch，跳过剩余用例）")
        } else {
            val root = raInstance.roots.firstOrNull()
            check("RetroArch 找到存档根", root != null, raInstance.roots.joinToString { it.path })
            if (root != null) {
                check("RetroArch 根路径正确", root.path == RA, root.path)
                // retroarch.cfg 在 Android/data 下：免 root 读到是意外，读不到才是常态
                check(
                    "RetroArch 根来源符合免 root 预期",
                    root.source == RootSource.DEFAULT || root.source == RootSource.DETECTED,
                    root.source.name,
                )

                val v = validator.validate(root.path, retro.id)
                check("RetroArch 根四步探针通过", v.capability == RootCapability.READ_WRITE,
                    "${v.capability} ${v.message ?: ""}")

                val slots = retro.identify(root.copy(capability = v.capability))
                val notice = retro.rootNotice(root.copy(capability = v.capability))
                // v1.71：扁平布局不再采集。所以"一个槽位都没有"是合法结果，
                // 前提是根上有说明——否则用户只会看到 0 个存档，以为档丢了
                check("RetroArch 枚举出存档槽位（或说明为何没有）", slots.isNotEmpty() || notice != null,
                    "slots=${slots.size} notice=${notice ?: "null"}")
                check(
                    "分层布局识别出 core 段",
                    slots.any { it.game.gameId == "retroarch:snes9x/Super Mario World" },
                    slots.joinToString { it.game.gameId },
                )
                check(
                    "扁平布局不再进槽位（核心名无从得知）",
                    slots.none { it.game.gameId.startsWith("retroarch:${dev.savesync.mobile.domain.GameIds.FLAT_CORE}/") },
                    slots.filter { it.game.gameId.contains(dev.savesync.mobile.domain.GameIds.FLAT_CORE) }
                        .joinToString { it.game.gameId },
                )
                if (notice != null) {
                    check("根说明指明是布局问题", notice.contains("平铺") || notice.contains("两层"), notice)
                }
                val raBattery = slots.firstOrNull { it.game.gameId == "retroarch:snes9x/Super Mario World" }
                if (raBattery != null) {
                    check("RetroArch 显示名=文件名去扩展名", raBattery.game.displayName == "Super Mario World",
                        raBattery.game.displayName)
                    val src = context.cacheDir.absolutePath + "/ra-one.srm"
                    val bytes = "ra-selftest".encodeToByteArray()
                    fs.writeBytes(src, bytes)
                    val wb = retro.writeBack(raBattery, ResourceRef.FsPath(src))
                    check("单文件写回成功", wb.isSuccess, "${wb.exceptionOrNull()?.message}")
                    check("写回后读回一致", fs.readBytes(raBattery.localRef.let { (it as ResourceRef.FsPath).path })
                        ?.contentEquals(bytes) == true)
                }
            }
        }

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val report = sb.toString()
        report.lineSequence().forEach { Log.i("SaveSync", "adaptertest| $it") }
        return report
    }

    /** 供文档引用的夹具说明。 */
    fun fixtureHint(): String = "PPSSPP 根=$PSP  RetroArch 根=$RA"
}
