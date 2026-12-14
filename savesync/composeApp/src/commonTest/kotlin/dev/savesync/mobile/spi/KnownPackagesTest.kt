package dev.savesync.mobile.spi

import dev.savesync.mobile.emulator.DrasticAdapter
import dev.savesync.mobile.emulator.DuckStationAdapter
import dev.savesync.mobile.emulator.MelonDsAdapter
import dev.savesync.mobile.emulator.Ps2Adapter
import dev.savesync.mobile.emulator.PpssppAdapter
import dev.savesync.mobile.emulator.RetroArchAdapter
import dev.savesync.mobile.emulator.ThreeDsAdapter
import dev.savesync.mobile.emulator.Vita3KAdapter
import dev.savesync.mobile.testing.MemoryFs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [KnownPackages] 是"面向包可见性的第二份清单"（见其 KDoc：ColorOS 用私有权限
 * `GET_INSTALLED_APPS` 把 `getInstalledPackages` 裁成"只返回自己"，只能改为逐个查）。
 *
 * 第二份清单最大的风险是**加适配器时忘了同步**——表现出来是某个模拟器在特定 ROM 上
 * "明明装了却扫不到"，而且没有任何报错。这条用例把它变成编译之外的第二道闸：
 * 任何适配器新增包名，这里直接红。
 */
class KnownPackagesTest {

    private class FakeInventory : PackageInventory {
        override suspend fun installed(): Map<String, String?> = emptyMap()
    }

    /** 与 `SyncEngineFactory` 的注册列表保持同构（那边在 androidMain，commonTest 读不到）。 */
    private fun allAdapters(): List<EmulatorAdapter> {
        val fs = MemoryFs()
        val inv = FakeInventory()
        return listOf(
            PpssppAdapter(fs, inv),
            RetroArchAdapter(fs, inv),
            DrasticAdapter(fs, inv),
            MelonDsAdapter(fs, inv),
            ThreeDsAdapter(fs, inv),
            Ps2Adapter(fs, inv),
            DuckStationAdapter(fs, inv),
            Vita3KAdapter(fs, inv),
        )
    }

    @Test
    fun `KnownPackages 必须覆盖每个适配器声明的全部包名`() {
        val declared = KnownPackages.ALL.toSet()
        val missing = ArrayList<String>()
        for (adapter in allAdapters()) {
            for (pkg in adapter.packageNames) {
                if (pkg !in declared) missing += "${adapter.id} → $pkg"
            }
        }
        assertTrue(
            missing.isEmpty(),
            "这些包名没写进 KnownPackages.ALL（ColorOS 上会扫不到，且不报错）：$missing",
        )
    }

    @Test
    fun `KnownPackages 自身不应有重复项`() {
        val all = KnownPackages.ALL
        assertTrue(all.size == all.distinct().size, "ALL 里出现了重复包名")
    }
}
