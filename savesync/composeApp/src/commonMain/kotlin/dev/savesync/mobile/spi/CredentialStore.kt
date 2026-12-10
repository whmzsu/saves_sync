package dev.savesync.mobile.spi

/**
 * 凭据存储端口（UI §4.5 / 架构 §9）：只存**密码明文**，加密由平台实现负责。
 *
 * 为什么单独成一个端口、不塞进 app_setting：
 * - 密码必须走系统 Keystore（AES-GCM），明文不许落盘；
 * - 配置页与同步引擎都要读密码，但都不该关心密钥怎么管；
 * - commonMain 不出现 `android.security.*`，实现只在 androidMain。
 *
 * 不要求指纹/锁屏验证——否则每次自动同步都要用户按一下（UI §4.5 明确）。
 */
interface CredentialStore {
    /** 保存密码；实现负责加密，返回 false 表示系统 Keystore 不可用。 */
    suspend fun save(key: String, secret: String): Boolean

    /** 取回密码明文；没有或解密失败返回 null。 */
    suspend fun load(key: String): String?

    /** 删除密码（用户换服务端 / 清空配置时）。 */
    suspend fun remove(key: String)

    companion object {
        const val KEY_WEBDAV_PASSWORD = "webdav.password"
    }
}
