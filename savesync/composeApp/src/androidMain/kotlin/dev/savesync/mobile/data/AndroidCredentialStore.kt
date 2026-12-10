package dev.savesync.mobile.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.savesync.mobile.spi.CredentialStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import android.util.Base64

/**
 * Android Keystore + AES-GCM 的凭据存储（UI §4.5）。
 *
 * 设计要点：
 * - 密钥**永不导出**：`KeyGenParameterSpec` 里只给 `ENCRYPT|DECRYPT`，密钥材料留在 Keystore；
 * - 不设 `setUserAuthenticationRequired(true)`：自动同步在后台跑，不能每次要用户按指纹；
 * - 密文（IV + ciphertext）存 SharedPreferences，`app_setting` 表只放非敏感配置；
 * - 换 key 只需重新生成一份密文，不迁移旧数据。
 */
class AndroidCredentialStore(context: Context) : CredentialStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("savesync_secure", Context.MODE_PRIVATE)

    override suspend fun save(key: String, secret: String): Boolean = try {
        val cipher = cipher(Cipher.ENCRYPT_MODE)
        val iv = cipher.iv
        val cipherText = cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
        // 格式：base64(iv) + ":" + base64(cipherText)
        val packed = b64(iv) + ":" + b64(cipherText)
        prefs.edit().putString(key, packed).apply()
        true
    } catch (e: Throwable) {
        false
    }

    override suspend fun load(key: String): String? {
        val packed = prefs.getString(key, null) ?: return null
        return try {
            val parts = packed.split(':', limit = 2)
            if (parts.size != 2) return null
            val iv = unb64(parts[0])
            val cipherText = unb64(parts[1])
            val cipher = cipher(Cipher.DECRYPT_MODE, iv)
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (e: Throwable) {
            null
        }
    }

    override suspend fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    private fun cipher(mode: Int, iv: ByteArray? = null): Cipher {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) generateKey()
        val c = Cipher.getInstance("${KeyProperties.KEY_ALGORITHM_AES}/GCM/NoPadding")
        if (iv == null) {
            c.init(mode, keyStore.getKey(KEY_ALIAS, null))
        } else {
            c.init(mode, keyStore.getKey(KEY_ALIAS, null), GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        return c
    }

    private fun generateKey() {
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // 不要求用户认证：后台自动同步不能弹指纹
            .setUserAuthenticationRequired(false)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "savesync_webdav_password"
        const val GCM_TAG_BITS = 128
    }
}
