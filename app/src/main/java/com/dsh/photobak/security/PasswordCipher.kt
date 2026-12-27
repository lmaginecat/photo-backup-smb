package com.dsh.photobak.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * SMB 密码加解密入口：密钥保存在 Android Keystore（不可导出），应用只存密文。
 *
 * 选择 AndroidKeyStore 而不是 EncryptedSharedPreferences 的原因：后者依赖
 * security-crypto 库（当前依赖集里没有），而 Keystore 原生 API 26+ 就能直接做
 * AES-GCM，且密钥不离开 TEE/StrongBox。
 *
 * 注意：密钥**不要求**用户认证（setUserAuthenticationRequired=false），
 * 否则息屏/锁屏时后台自动备份读不到密码。
 *
 * 密钥丢失/被系统清除时（换机恢复备份、清除应用数据、个别 ROM 重置 Keystore），
 * 解密返回 null，由 [com.dsh.photobak.data.ConfigStore] 标记密码失效并提示重新输入，
 * 不会阻塞备份流程，也不会把密文当明文发给服务器。
 */
object PasswordCipher {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "photobak_smb_password_v1"

    @Volatile
    private var cached: AesGcmCipher? = null

    /** 加密失败返回 null（调用方决定是否降级）；空密码返回空串。 */
    fun encrypt(plain: String): String? =
        runCatching { cipher().encrypt(plain) }.getOrNull()

    /** 解密失败（密钥丢失/密文损坏）返回 null。 */
    fun decrypt(stored: String): String? =
        runCatching { cipher().decrypt(stored) }.getOrNull()

    private fun cipher(): AesGcmCipher =
        cached ?: synchronized(this) {
            cached ?: AesGcmCipher(loadOrCreateKey()).also { cached = it }
        }

    private fun loadOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = runCatching { keyStore.getKey(KEY_ALIAS, null) as? SecretKey }.getOrNull()
        if (existing != null) return existing

        // Keystore 里残留坏条目（如被系统标记永久失效）时先删掉再重建；
        // 旧密文解不开会走"密码失效、请重新输入"的降级路径，不影响后续保存新密码。
        runCatching { keyStore.deleteEntry(KEY_ALIAS) }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
