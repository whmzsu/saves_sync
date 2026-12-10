package dev.savesync.mobile.debug

import android.content.Context
import dev.savesync.mobile.data.AndroidClock
import dev.savesync.mobile.data.SqlDelightRootBindingStore
import dev.savesync.mobile.db.SaveSyncDb
import dev.savesync.mobile.domain.BindingState
import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.fs.AndroidFileOps
import dev.savesync.mobile.fs.AndroidPathPolicy
import dev.savesync.mobile.spi.EmulatorAdapter
import dev.savesync.mobile.sync.AdapterRegistry
import dev.savesync.mobile.sync.RootValidator
import dev.savesync.mobile.sync.ScanService
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * 目录安全护栏自检（v1.20 / v1.21）。
 *
 * 咬住一条：**探针能过 ≠ 这个目录该当存档根**。
 * `/sdcard` 可写、持久、探针全过，但把它当存档根会让 RetroArch 适配器
 * 把整片存储里任意 `.srm/.sav` 认成存档并上传。
 *
 * 真机才有意义：判据全在 AndroidPathPolicy 里（依赖 SDK 版本与主存储路径）；
 * ⑧ 段之后的"重验降级"还要走真实 SQLDelight，内存假实现证明不了那条 UPDATE 语句。
 */
object GuardSelfTest {

    fun run(context: Context, db: SaveSyncDb?): String = runBlocking {
        val fs = AndroidFileOps()
        val validator = RootValidator(fs, AndroidPathPolicy())
        val out = StringBuilder()
        var pass = 0
        var fail = 0

        fun check(name: String, ok: Boolean, detail: String = "") {
            if (ok) {
                pass++
                out.append("PASS  ").append(name).append('\n')
            } else {
                fail++
                out.append("FAIL  ").append(name).append("    → ").append(detail).append('\n')
            }
        }

        out.append("M5/M6 护栏 + 启动重验自检\n\n")

        // ①～④ 过宽的路径一律 Step.SCOPE，不是 READ_WRITE
        val broad = listOf(
            "/sdcard" to "存储符号链接",
            "/storage/emulated/0" to "主存储根",
            "/storage/emulated/0/Documents" to "公共集合目录",
            "/storage/emulated/0/Download" to "下载目录",
        )
        for ((path, label) in broad) {
            val r = validator.validate(path, "retroarch")
            check(
                "$label $path 被拒",
                r.capability == RootCapability.INVALID && r.failedStep == RootValidator.Step.SCOPE,
                "cap=${r.capability} step=${r.failedStep} msg=${r.message}",
            )
            check("$label 拒绝理由可读", r.message?.contains("存档目录") == true, "msg=${r.message}")
        }

        // ⑤ 判定在写探针之前：存储根里不该出现探针文件
        val probes = fs.list("/storage/emulated/0")
            ?.filter { it.name.startsWith(".savesync-probe-") }
            .orEmpty()
        check("存储根没被写入探针", probes.isEmpty(), "残留=${probes.map { it.name }}")

        // ⑥ 真正的存档目录照常通过（不能误伤）
        val okDir = "/storage/emulated/0/Documents/savesync-guardtest"
        fs.mkdirs(okDir)
        val ok = validator.validate(okDir, "ppsspp")
        check(
            "正常存档子目录通过",
            ok.capability == RootCapability.READ_WRITE && ok.failedStep == null,
            "cap=${ok.capability} step=${ok.failedStep} msg=${ok.message}",
        )
        check("探针已清理", fs.list(okDir)?.isEmpty() == true, "残留=${fs.list(okDir)?.map { it.name }}")
        runCatching { File(okDir).deleteRecursively() }

        // ⑦ 私有目录仍然报"不持久"，不是被范围判断抢先
        val priv = context.filesDir.absolutePath
        val pr = validator.validate(priv, "ppsspp")
        check(
            "私有目录报不持久",
            pr.capability == RootCapability.INVALID && pr.failedStep == RootValidator.Step.PERSISTENT,
            "step=${pr.failedStep} msg=${pr.message}",
        )

        // ⑧～⑫ 启动重验（v1.21）：确认过、现在不可用的根必须落库降级
        //
        // 用公共集合目录当"历史确认过的过宽绑定"：它可写、持久、探针全过，
        // 只有第 5 步「范围」会拒——正是这条修复要覆盖的场景。
        val guardId = "guardtest"
        val guardPath = "/storage/emulated/0/Documents"
        if (db == null) {
            check("数据库可用（重验落库需要）", false, "db=null")
        } else {
            val store = SqlDelightRootBindingStore(db)
            val registry = object : AdapterRegistry {
                override fun byEmulatorId(id: String): EmulatorAdapter? = null
                override fun all(): List<EmulatorAdapter> = emptyList()
            }
            val svc = ScanService(
                adapters = registry,
                validator = validator,
                store = store,
                writer = store,
                fs = fs,
                clock = AndroidClock(),
            )
            try {
                store.activate(
                    RootBinding(
                        emulatorId = guardId,
                        rootKey = "test",
                        path = guardPath,
                        displayPath = guardPath,
                        source = RootSource.USER_SELECTED,
                        capability = RootCapability.READ_WRITE,
                    )
                )
                val before = store.activeAll().firstOrNull { it.emulatorId == guardId }
                check("自检绑定已建 (READ_WRITE)", before?.capability == RootCapability.READ_WRITE, "before=$before")

                val after = svc.revalidate(before ?: error("绑定没进去"))
                check(
                    "重验把过宽根判为不可用",
                    after.capability == RootCapability.INVALID,
                    "cap=${after.capability} msg=${after.note}",
                )

                val row = store.activeAll().firstOrNull { it.emulatorId == guardId }
                check(
                    "降级已落库（不是只在返回值里）",
                    row?.capability == RootCapability.INVALID,
                    "db.cap=${row?.capability}",
                )
                check("行仍 ACTIVE，不删行", row?.state == BindingState.ACTIVE, "state=${row?.state}")
                check("失败原因已写入", row?.note?.contains("存档目录") == true, "note=${row?.note}")

                // ⑫ 别误伤：重验只针对这一条，别的绑定不该被顺手降级
                val others = store.activeAll().filter { it.emulatorId != guardId }
                check(
                    "其它绑定未被顺手降级",
                    others.all { it.capability == RootCapability.READ_WRITE },
                    "others=${others.map { it.emulatorId to it.capability }}",
                )
            } finally {
                // 自检不留痕迹：不清理的话主页会多一行"guardtest"
                runCatching { store.supersede(guardId, "test", guardPath) }
            }
        }

        out.append("\n").append(if (fail == 0) "全部通过  $pass/$pass" else "失败 $fail 项，通过 $pass 项")
        out.toString()
    }
}
