package dev.savesync.mobile.emulator

import dev.savesync.mobile.domain.RootBinding
import dev.savesync.mobile.domain.RootCapability
import dev.savesync.mobile.domain.RootSource
import dev.savesync.mobile.spi.PackageInventory
import dev.savesync.mobile.testing.MemoryFs
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 恢复侧版本段判据（v1.72，旁路端口 [dev.savesync.mobile.spi.SaveVariantResolver]）。
 *
 * 这里守的不是字符串拼接——拼装本来就在 `SaveVariant` 一个地方——而是**哪个槽位打哪种标签**：
 * 它曾经在 `CloudPullService` 的 `when(adapter.id)` 里另存一份，RetroArch 的电池档因此被误判为
 * "不同核心"。现在判据回到适配器内部，本测试把 `identify()` 上传时的值与 `variantFor()`
 * 恢复时的值钉成同一个。
 */
class SaveVariantResolverTest {

    private val home = "/storage/emulated/0"

    private class Inv(private val version: String = "2.0") : PackageInventory {
        override suspend fun installed(): Map<String, String?> =
            mapOf(
                "com.retroarch.aarch64" to version,
                "com.dsemu.drastic" to version,
                "me.magnum.melonds" to version,
                "org.ppsspp.ppsspp" to version,
            )
    }

    private fun binding(id: String, key: String, path: String) = RootBinding(
        emulatorId = id,
        rootKey = key,
        path = path,
        displayPath = path,
        source = RootSource.USER_SELECTED,
        capability = RootCapability.READ_WRITE,
    )

    @Test
    fun `RetroArch 恢复判据与上传一致 电池档不打标签`() = runBlocking<Unit> {
        val saves = "$home/RA/saves"
        val states = "$home/RA/states"
        val fs = MemoryFs()
            .write("$saves/snes9x/Game.srm", ByteArray(4))
            .write("$states/snes9x/Game.state", ByteArray(4))
        val a = RetroArchAdapter(fs, Inv(), home)

        val battery = a.identify(binding(RetroArchAdapter.ID, RetroArchAdapter.ROOT_KEY, saves)).single()
        val state = a.identify(binding(RetroArchAdapter.ID, RetroArchAdapter.ROOT_KEY_STATES, states)).single()

        assertNull(battery.variant, "上传时电池档就不打标签，恢复侧不能凭空算一个 ra-<core>")
        assertEquals("ra-snes9x", state.variant)
        assertEquals(battery.variant, a.variantFor(battery.game.gameId, battery.relativePath))
        assertEquals(state.variant, a.variantFor(state.game.gameId, state.relativePath))
    }

    @Test
    fun `DraStic 恢复判据只有 dss 打标签`() = runBlocking<Unit> {
        val a = DrasticAdapter(MemoryFs(), Inv(), home)
        assertNull(a.variantFor("nds:Game", "savestates/Game.dsv"))
        assertEquals("dr-2.0", a.variantFor("nds:Game", "savestates/Game.dss"))
        assertEquals("dr-2.0", a.variantFor("nds:Game", "savestates/Game.DSS"), "扩展名大小写不敏感")
    }

    @Test
    fun `melonDS 恢复判据只有 ml 状态档打标签`() = runBlocking<Unit> {
        val a = MelonDsAdapter(MemoryFs(), Inv(), home)
        assertNull(a.variantFor("nds:Game", "Game.sav"))
        assertEquals("ml-2.0", a.variantFor("nds:Game", "Game.ml0"))
        assertEquals("ml-2.0", a.variantFor("nds:Game", "Game.ml8"))
    }

    @Test
    fun `PPSSPP 恢复判据只有 ppst 打标签`() = runBlocking<Unit> {
        val a = PpssppAdapter(MemoryFs(), Inv(), home)
        assertEquals("pp-2.0", a.variantFor("psp:ULJM05440", "PPSSPP_STATE/ULJM05440.ppst"))
        assertEquals("pp-2.0", a.variantFor("psp:ULJM05440", "PPSSPP_STATE/ULJM05440_1.ppst"))
    }
}
