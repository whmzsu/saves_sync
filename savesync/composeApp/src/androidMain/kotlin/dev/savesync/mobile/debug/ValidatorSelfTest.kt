package dev.savesync.mobile.debug

import android.util.Log
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.fs.AndroidFileOps
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.sync.RootValidator

/**
 * 四步探针的**真机**自检（§16.3：M0 只验了"路径可写入"，没验探针能否区分 `READ_ONLY` / `INVALID`）。
 *
 * 只在带 `selftest` extra 启动时跑，不参与正常流程：
 * `adb shell am start -n dev.savesync.mobile/.MainActivity --ez selftest true`
 *
 * 每组用例都写了「期望」，是为了让自检能失败——只打印结果的自检等于没有自检。
 */
object ValidatorSelfTest {

    private data class Case(
        val path: String,
        val emulatorId: String,
        val expect: RootCapability,
        val note: String,
    )

    private val cases = listOf(
        Case("/sdcard/Documents/PSP", "ppsspp", RootCapability.READ_WRITE, "Documents 白名单内，M0 唯一跑通的组合"),
        Case("/sdcard/Download", "ppsspp", RootCapability.READ_WRITE, "Download 白名单内"),
        Case("/sdcard/PSP", "ppsspp", RootCapability.READ_ONLY, "M0：目录能建、写文件被 MediaProvider 拒"),
        Case("/sdcard/RetroArch/saves", "retroarch", RootCapability.READ_WRITE, "RetroArch 有所有文件访问，不受白名单限制"),
        Case("/sdcard/RetroArch/saves", "ppsspp", RootCapability.READ_ONLY, "换个走普通写的模拟器就该被拦"),
        Case("/sdcard/Android/data/org.ppsspp.ppsspp/files/PSP", "ppsspp", RootCapability.INVALID, "别的应用的私有目录，我们连建都建不了"),
        Case("/sdcard/Android/data/dev.savesync.mobile/files", "ppsspp", RootCapability.INVALID, "自己的外部私有目录：能建，但卸载即丢"),
        Case("/sdcard/Android/media/dev.savesync.mobile", "ppsspp", RootCapability.INVALID, "Android/media 同样随卸载删除"),
        Case("/data/data/dev.savesync.mobile/files/psp", "ppsspp", RootCapability.INVALID, "应用私有目录"),
        Case("/data/local/tmp/psp", "ppsspp", RootCapability.INVALID, "系统会清理"),
        Case("/system/etc/psp", "ppsspp", RootCapability.INVALID, "系统分区 / 只读"),
        Case("/sdcard/Documents/NoSuchParent/PSP", "ppsspp", RootCapability.INVALID, "父目录不存在时不替用户造目录"),
    )

    suspend fun run(): String {
        val fs = AndroidFileOps()
        val validator = RootValidator(fs, AndroidPathPolicy())
        val sb = StringBuilder()
        var pass = 0
        var fail = 0

        sb.appendLine("RootValidator 真机自检")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT} targetSdk=29 legacy=true")
        sb.appendLine()

        for (c in cases) {
            val r = validator.validate(c.path, c.emulatorId)
            val ok = r.capability == c.expect
            if (ok) pass++ else fail++
            sb.appendLine("${if (ok) "PASS" else "FAIL"}  ${c.path}")
            sb.appendLine("      ${c.emulatorId} → ${r.capability}" +
                (r.failedStep?.let { " @${it.name}" } ?: ""))
            if (!ok) sb.appendLine("      期望 ${c.expect}｜${c.note}")
            r.message?.let { sb.appendLine("      msg: $it") }
            r.warning?.let { sb.appendLine("      warn: $it") }
            sb.appendLine("      canonical: ${r.canonicalPath}")
            sb.appendLine()
        }

        // 探针残留检查：验证"写→读回→删"真的把文件清干净了
        val leftovers = listOf("/sdcard/Documents/PSP", "/sdcard/Download")
            .flatMap { dir -> fs.list(dir).orEmpty().filter { it.name.startsWith(".savesync-probe-") } }
        sb.appendLine(if (leftovers.isEmpty()) "PASS  无探针残留" else "FAIL  探针残留: ${leftovers.map { it.path }}")
        if (leftovers.isEmpty()) pass++ else fail++

        sb.appendLine()
        sb.appendLine("结果：$pass 通过 / $fail 失败")
        val report = sb.toString()
        report.lineSequence().forEach { Log.i("SaveSync", "selftest| $it") }
        return report
    }
}
