package com.dsh.photobak.security

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM 加解密核心（纯 JCE，不依赖 Android，可直接单测）。
 *
 * 存储格式统一为 `enc:v1:<Base64(iv || ciphertext+tag)>`：
 * - 前缀用来和旧版明文区分，读取到旧明文时由 [com.dsh.photobak.data.ConfigStore] 一次性迁移；
 * - 每次加密由底层 Provider 随机生成 12 字节 IV，相同明文两次加密结果不同。
 *   注意：加密时**不能**自己传 IV——Android Keystore 默认启用随机加密策略
 *   （setRandomizedEncryptionRequired=true），调用方自带 nonce 会直接抛
 *   `CALLER_NONCE_PROHIBITED`。因此加密不带参数、由 Provider 生成后用 cipher.iv 取回；
 *   解密允许显式传入 IV，所以加解密无需更换密钥。
 * - 任何解密失败（密钥不对、密文被截断/篡改、格式不合法）一律返回 null，绝不抛异常把界面打崩。
 */
class AesGcmCipher(private val key: SecretKey) {

    /** 空串表示"没有密码"，不加密也不占用存储；失败返回 null。 */
    fun encrypt(plain: String): String? {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // 不传 IvParameterSpec：由 Provider（Android Keystore）生成随机 IV
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv ?: return null
            if (iv.size != IV_BYTES) return null
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.getEncoder().encodeToString(iv + encrypted)
        } catch (t: Throwable) {
            null
        }
    }

    /** 空串返回空串；非本格式、密钥不对或密文损坏一律返回 null。 */
    fun decrypt(stored: String): String? {
        if (stored.isEmpty()) return ""
        if (!isEncrypted(stored)) return null
        return try {
            val raw = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            if (raw.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            val plain = cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES)
            String(plain, Charsets.UTF_8)
        } catch (t: Throwable) {
            null
        }
    }

    companion object {
        const val PREFIX = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12

        /** GCM 认证标签 128 位（JDK 的 GCMParameterSpec 以 bit 计）。 */
        private const val TAG_BITS = 128

        fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)
    }
}
