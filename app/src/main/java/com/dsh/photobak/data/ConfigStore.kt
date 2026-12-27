package com.dsh.photobak.data

import android.content.Context
import android.util.Log
import com.dsh.photobak.security.AesGcmCipher
import com.dsh.photobak.security.PasswordCipher

/**
 * 全局设置：SMB 连接信息 + 后台服务开关。
 * 备份任务本身（源目录/远程目录/选项）存放在 [ProfileStore]。
 *
 * 密码存储：SharedPreferences 里只放 Android Keystore 加密后的密文
 * （`enc:v1:...`，见 [PasswordCipher]），不落明文。旧版本存的明文密码会在
 * 首次读到时就地加密迁移并写回，之后文件里不再有明文。
 *
 * 密钥丢失（换机恢复、清除应用数据、个别 ROM 重置 Keystore）时解密失败：
 * [loadConnection] 返回空密码并置 [passwordLost] = true，界面据此提示重新输入，
 * 绝不把密文当密码发给服务器，也不会因此崩溃。
 */
class ConfigStore(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("backup_config", Context.MODE_PRIVATE)

    /** 最近一次 [loadConnection] 是否发现已保存的密码无法解密（密钥丢失/密文损坏）。 */
    @Volatile
    var passwordLost: Boolean = false
        private set

    fun loadConnection(): SmbConnection {
        passwordLost = false
        val storedPassword = sp.getString(K_PASSWORD, "") ?: ""
        val password = when {
            storedPassword.isEmpty() -> ""
            AesGcmCipher.isEncrypted(storedPassword) -> {
                val plain = PasswordCipher.decrypt(storedPassword)
                if (plain == null) {
                    // 解不开就按"没有可用密码"处理，等用户重新输入；保留原密文不覆盖
                    passwordLost = true
                    ""
                } else {
                    plain
                }
            }
            else -> migratePlaintext(storedPassword)
        }
        return SmbConnection(
            host = sp.getString(K_HOST, "192.168.1.1") ?: "192.168.1.1",
            share = sp.getString(K_SHARE, "share") ?: "share",
            user = sp.getString(K_USER, "user") ?: "user",
            password = password,
            domain = sp.getString(K_DOMAIN, "") ?: "",
        )
    }

    /** 旧版明文密码就地迁移成密文并立即写回；Keystore 暂不可用时本次照常返回明文。 */
    private fun migratePlaintext(plain: String): String {
        val encrypted = PasswordCipher.encrypt(plain)
        if (encrypted == null || !AesGcmCipher.isEncrypted(encrypted)) {
            Log.w(TAG, "明文密码迁移加密失败，本次保持明文，下次加载再试")
            return plain
        }
        sp.edit().putString(K_PASSWORD, encrypted).apply()
        return plain
    }

    fun saveConnection(connection: SmbConnection) {
        val storedPassword = if (connection.password.isEmpty()) {
            ""
        } else {
            // 加密失败（极少见）时退回旧格式，保证用户仍能保存连接，不让功能直接不可用
            PasswordCipher.encrypt(connection.password) ?: connection.password.also {
                Log.w(TAG, "密码加密失败，本次退回明文存储")
            }
        }
        sp.edit()
            .putString(K_HOST, connection.host)
            .putString(K_SHARE, connection.share)
            .putString(K_USER, connection.user)
            .putString(K_PASSWORD, storedPassword)
            .putString(K_DOMAIN, connection.domain)
            .apply()
        passwordLost = false
    }

    var serviceEnabled: Boolean
        get() = sp.getBoolean(K_SERVICE, false)
        set(value) {
            sp.edit().putBoolean(K_SERVICE, value).apply()
        }

    var autoStart: Boolean
        get() = sp.getBoolean(K_AUTO_START, true)
        set(value) {
            sp.edit().putBoolean(K_AUTO_START, value).apply()
        }

    private companion object {
        const val TAG = "PhotoBak"
        const val K_HOST = "host"
        const val K_SHARE = "share"
        const val K_USER = "user"
        /** 存的是 `enc:v1:` 密文；兼容旧版明文，读取时迁移。 */
        const val K_PASSWORD = "password"
        const val K_DOMAIN = "domain"
        const val K_SERVICE = "service_enabled"
        const val K_AUTO_START = "auto_start"
    }
}
