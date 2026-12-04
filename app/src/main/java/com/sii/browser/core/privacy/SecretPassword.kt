// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.core.privacy

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 私密书签的自设密码：PBKDF2 派生 + 随机盐，**绝不明文存储**。
 *
 * 存储格式 `base64(salt):base64(hash)`，直接放进设置项。
 * 迭代次数取 6 万：单次验证约 100–300ms，只在解锁时执行一次，
 * 但让离线暴破的成本高一个数量级（导出备份用的 [ExportCrypto] 是 1 万轮，
 * 那里是加密文件不是可反复试的验证口令，所以两个场景用不同强度）。
 *
 * **没有找回机制**：忘记密码只能靠指纹（若启用）或清空重设。
 */
object SecretPassword {

    private const val ITERATIONS = 60_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    /** 生成可存储的口令记录。 */
    fun create(password: String): String {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val hash = derive(password, salt)
        return Base64.encodeToString(salt, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(hash, Base64.NO_WRAP)
    }

    /** 校验；记录为空或格式损坏一律返回 false（fail-closed）。 */
    fun verify(password: String, stored: String?): Boolean {
        if (stored.isNullOrBlank() || password.isEmpty()) return false
        val parts = stored.split(":")
        if (parts.size != 2) return false
        val salt = runCatching { Base64.decode(parts[0], Base64.NO_WRAP) }.getOrNull()
            ?: return false
        val expected = runCatching { Base64.decode(parts[1], Base64.NO_WRAP) }.getOrNull()
            ?: return false
        val actual = runCatching { derive(password, salt) }.getOrNull() ?: return false
        // 定长比较：避免按字节提前返回带来的时序差异。
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val factory = runCatching {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        }.getOrElse {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        }
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return factory.generateSecret(spec).encoded
    }
}