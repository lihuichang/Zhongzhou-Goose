/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * 加密短语库的单条条目。
 *
 * - [PasswordEntry.authMode] = [AuthMode.NONE]：[PasswordEntry.plaintext] 非空、[PasswordEntry.cipher] 为 null，普通快捷短语。
 * - [PasswordEntry.authMode] = [AuthMode.KEY_ONLY] / [AuthMode.BIOMETRIC]：[PasswordEntry.plaintext] 为 null、[PasswordEntry.cipher] 非空，
 *   由 Keystore 密钥 A / 密钥 B 加密后的 AES-GCM 输出（iv + data）。
 *
 * 一期仅实现 [AuthMode.NONE] 的完整读写；加密条目字段预留，二期接入 KeystoreManager。
 */
@Serializable
data class PasswordEntry(
    val id: String,
    val alias: String,
    val note: String,
    val authMode: AuthMode,
    val plaintext: String? = null,
    val cipher: CipherBlob? = null,
    /** 置顶条目在管理页固定排在最前，不影响输入法 chip 的匹配顺序。 */
    val pinned: Boolean = false
) {
    @Serializable
    data class CipherBlob(
        val iv: String,
        val data: String
    )

    companion object {
        const val ALIAS_REGEX = "^[A-Za-z]+$"

        fun newId(): String = UUID.randomUUID().toString()

        fun isAliasValid(alias: String): Boolean = alias.matches(Regex(ALIAS_REGEX))
    }
}

/**
 * 条目认证模式。
 *
 * - [AuthMode.NONE]：不加密，快捷短语，明文存储。
 * - [AuthMode.KEY_ONLY]：密钥认证，Keystore 密钥 A（`setUserAuthenticationRequired(false)`），
 *   直接解密；IME 会话内首次解密后内存缓存明文（用完清零）。
 * - [AuthMode.BIOMETRIC]：生物认证，Keystore 密钥 B（`setUserAuthenticationRequired(true)`
 *   + `setInvalidatedByBiometricEnrollment(true)` + 60s 有效期），每次解密前需 BiometricPrompt。
 */
@Serializable
enum class AuthMode {
    NONE,
    KEY_ONLY,
    BIOMETRIC
}
