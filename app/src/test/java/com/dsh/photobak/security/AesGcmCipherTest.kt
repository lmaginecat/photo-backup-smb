package com.dsh.photobak.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator

/** 密码密文格式：加解密往返、随机 IV、错误密钥/篡改/坏格式都要安全失败。 */
class AesGcmCipherTest {

    private fun aesKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `加密后带版本前缀且可原样解回`() {
        val cipher = AesGcmCipher(aesKey())
        val stored = cipher.encrypt("p@ss 中文 🔑")

        assertTrue(stored!!.startsWith("enc:v1:"))
        assertFalse(stored.contains("p@ss"))
        assertTrue(AesGcmCipher.isEncrypted(stored))
        assertEquals("p@ss 中文 🔑", cipher.decrypt(stored))
    }

    @Test
    fun `相同明文两次加密密文不同`() {
        val cipher = AesGcmCipher(aesKey())
        val a = cipher.encrypt("same-password")!!
        val b = cipher.encrypt("same-password")!!

        assertNotEquals(a, b)
        assertEquals("same-password", cipher.decrypt(a))
        assertEquals("same-password", cipher.decrypt(b))
    }

    @Test
    fun `换钥匙无法解密旧密文`() {
        val stored = AesGcmCipher(aesKey()).encrypt("secret")!!
        assertNull(AesGcmCipher(aesKey()).decrypt(stored))
    }

    @Test
    fun `密文被篡改或截断时返回 null`() {
        val cipher = AesGcmCipher(aesKey())
        val stored = cipher.encrypt("secret")!!
        val raw = java.util.Base64.getDecoder().decode(stored.removePrefix(AesGcmCipher.PREFIX))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        val tampered = AesGcmCipher.PREFIX + java.util.Base64.getEncoder().encodeToString(raw)

        assertNull(cipher.decrypt(tampered))
        assertNull(cipher.decrypt("enc:v1:AAAA"))
        assertNull(cipher.decrypt("enc:v1:not-base64!!"))
        assertNull(cipher.decrypt("plain-text"))
    }

    @Test
    fun `空密码不加密直接返回空串`() {
        val cipher = AesGcmCipher(aesKey())
        assertEquals("", cipher.encrypt(""))
        assertEquals("", cipher.decrypt(""))
    }

    @Test
    fun `前缀识别只认带版本号的密文`() {
        assertTrue(AesGcmCipher.isEncrypted("enc:v1:abc"))
        assertFalse(AesGcmCipher.isEncrypted("abc"))
        assertFalse(AesGcmCipher.isEncrypted("enc:v2:abc"))
        assertFalse(AesGcmCipher.isEncrypted(""))
    }
}
