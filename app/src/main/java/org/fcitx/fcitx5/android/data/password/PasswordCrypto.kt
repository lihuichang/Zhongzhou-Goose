/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

/**
 * 加密条目的加解密抽象。
 *
 * 生产实现是 [KeystoreManager]（Android Keystore 双密钥）；JVM 单测注入假实现，
 * 用来覆盖认证失败、密钥失效与密文损坏等分支，而不必依赖真实硬件。
 */
interface PasswordCrypto {

    /** 用 [mode] 对应密钥加密明文。 */
    @Throws(PasswordCryptoException::class)
    fun encrypt(mode: AuthMode, plaintext: ByteArray): PasswordEntry.CipherBlob

    /** 用 [mode] 对应密钥解密密文。 */
    @Throws(PasswordCryptoException::class)
    fun decrypt(mode: AuthMode, blob: PasswordEntry.CipherBlob): ByteArray

    /**
     * 密钥 B（生物认证）当前是否需要先完成一次用户认证才能使用。
     * 60 秒认证窗口内返回 false。
     */
    @Throws(PasswordCryptoException::class)
    fun biometricAuthenticationNeeded(): Boolean
}

/** 加解密失败分类，供 UI 显示不同提示。 */
class PasswordCryptoException(
    val kind: Kind,
    cause: Throwable? = null
) : Exception(kind.name, cause) {

    enum class Kind {
        /** 密钥 B 需要先通过 BiometricPrompt 认证。 */
        NEEDS_AUTHENTICATION,

        /** 换过生物特征或密钥被系统销毁，密文已不可解。 */
        KEY_INVALIDATED,

        /** 密文损坏、IV 非法或认证标签校验失败。 */
        CORRUPTED,

        /** 设备不支持、Keystore 不可用等其他错误。 */
        UNAVAILABLE
    }
}
