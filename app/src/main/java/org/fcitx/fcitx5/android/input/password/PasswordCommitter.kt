/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.password

import org.fcitx.fcitx5.android.data.password.AuthMode
import org.fcitx.fcitx5.android.data.password.PasswordCryptoException
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordRepository
import org.fcitx.fcitx5.android.data.password.PasswordSessionSecrets
import org.fcitx.fcitx5.android.input.FcitxInputMethodService

/**
 * 把命中条目投递到编辑器。
 *
 * - [AuthMode.NONE]：直接提交明文。
 * - [AuthMode.KEY_ONLY]：密钥 A 静默解密，结果在本次 IME 会话内以 [CharArray] 缓存。
 * - [AuthMode.BIOMETRIC]：每次先认证密钥 B，解密后立即清零字节缓冲，不缓存。
 *
 * 提交走 [FcitxInputMethodService.commitMacroText]：先 reset 掉 Rime 预编辑再上屏，
 * 完全绕过 Rime 的提交、userdb、输入历史与统计。
 */
class PasswordCommitter(
    private val service: FcitxInputMethodService,
    private val repository: PasswordRepository
) {

    sealed interface Result {
        data object Success : Result
        data object Cancelled : Result
        data class Failed(val kind: PasswordCryptoException.Kind?) : Result
    }

    suspend fun commit(
        entry: PasswordEntry,
        authenticate: suspend () -> Boolean
    ): Result {
        // 记录认证前的编辑器，认证浮层返回后必须回到同一个输入框再提交。
        val editorInfo = service.currentInputEditorInfo
        val expectedPackage = editorInfo?.packageName
        val expectedFieldId = editorInfo?.fieldId
        val expectedInputType = editorInfo?.inputType
        val text = when (entry.authMode) {
            AuthMode.NONE -> entry.plaintext.orEmpty()
            AuthMode.KEY_ONLY -> try {
                cachedOrDecrypt(entry)
            } catch (e: PasswordCryptoException) {
                return Result.Failed(e.kind)
            }

            AuthMode.BIOMETRIC -> {
                if (!authenticate()) return Result.Cancelled
                val decrypted = try {
                    val bytes = repository.decryptBytes(entry)
                    try {
                        String(bytes, Charsets.UTF_8)
                    } finally {
                        bytes.fill(0)
                    }
                } catch (e: PasswordCryptoException) {
                    return Result.Failed(e.kind)
                }
                // 透明认证 Activity 返回后输入法可能还没重新绑定，等编辑器恢复再上屏。
                if (!service.awaitEditorReadyForCommit(
                        expectedPackage, expectedFieldId, expectedInputType
                    )
                ) {
                    return Result.Cancelled
                }
                decrypted
            }
        }
        if (text.isEmpty() && entry.authMode != AuthMode.NONE) {
            return Result.Failed(null)
        }
        // 丢弃当前编码后提交触发文本；不能先选首候选，否则会把别名输入法候选一起上屏。
        return if (service.commitMacroText(text, commitComposition = false) != null) {
            Result.Success
        } else {
            Result.Failed(null)
        }
    }

    private fun cachedOrDecrypt(entry: PasswordEntry): String {
        PasswordSessionSecrets.get(entry.id)?.let { cached ->
            try {
                return String(cached)
            } finally {
                // get() 返回副本，由调用方负责清零。
                cached.fill('\u0000')
            }
        }
        val bytes = repository.decryptBytes(entry)
        val text = try {
            String(bytes, Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
        PasswordSessionSecrets.put(entry.id, text.toCharArray())
        return text
    }
}
