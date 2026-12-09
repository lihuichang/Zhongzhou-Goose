/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore 双密钥实现。
 *
 * - 密钥 A（[KEY_ALIAS_A]）：`setUserAuthenticationRequired(false)`，解密不弹认证，用于「密钥认证」条目。
 * - 密钥 B（[KEY_ALIAS_B]）：`setUserAuthenticationRequired(true)` + 60 秒认证有效期，
 *   API 24+ 额外 `setInvalidatedByBiometricEnrollment(true)`，用于「生物认证」条目。
 *
 * 密钥本身不可导出、绑定设备；换机或换生物特征后原密文不可用，跨设备迁移只能走导出/导入。
 * 每条密文使用独立随机 IV，`CipherBlob` 里存 base64(iv) + base64(ciphertext|tag)。
 */
class KeystoreManager(
    private val biometricValiditySeconds: Int = BIOMETRIC_VALIDITY_SECONDS
) : PasswordCrypto {

    override fun encrypt(mode: AuthMode, plaintext: ByteArray): PasswordEntry.CipherBlob =
        guarding {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyFor(mode))
            val sealed = cipher.doFinal(plaintext)
            PasswordEntry.CipherBlob(
                iv = encode(cipher.iv),
                data = encode(sealed)
            )
        }

    override fun decrypt(mode: AuthMode, blob: PasswordEntry.CipherBlob): ByteArray =
        guarding {
            val iv = decode(blob.iv)
            if (iv.size != IV_BYTES) {
                throw PasswordCryptoException(
                    PasswordCryptoException.Kind.CORRUPTED,
                    IllegalArgumentException("unexpected iv length ${iv.size}")
                )
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                keyFor(mode),
                GCMParameterSpec(TAG_BITS, iv)
            )
            cipher.doFinal(decode(blob.data))
        }

    override fun biometricAuthenticationNeeded(): Boolean = guarding {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key(KEY_ALIAS_B, biometric = true))
            false
        } catch (_: UserNotAuthenticatedException) {
            true
        }
    }

    private fun keyFor(mode: AuthMode): SecretKey = when (mode) {
        AuthMode.KEY_ONLY -> key(KEY_ALIAS_A, biometric = false)
        AuthMode.BIOMETRIC -> key(KEY_ALIAS_B, biometric = true)
        AuthMode.NONE -> throw PasswordCryptoException(
            PasswordCryptoException.Kind.UNAVAILABLE,
            IllegalArgumentException("plaintext entry has no cipher")
        )
    }

    private fun key(alias: String, biometric: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .apply {
                    if (biometric) {
                        setUserAuthenticationRequired(true)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setUserAuthenticationParameters(
                                biometricValiditySeconds,
                                KeyProperties.AUTH_BIOMETRIC_STRONG
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            setUserAuthenticationValidityDurationSeconds(biometricValiditySeconds)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            setInvalidatedByBiometricEnrollment(true)
                        }
                    } else {
                        setUserAuthenticationRequired(false)
                    }
                }
                .build()
        )
        return generator.generateKey()
    }

    private inline fun <T> guarding(block: () -> T): T = try {
        block()
    } catch (e: PasswordCryptoException) {
        throw e
    } catch (e: UserNotAuthenticatedException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.NEEDS_AUTHENTICATION, e)
    } catch (e: KeyPermanentlyInvalidatedException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.KEY_INVALIDATED, e)
    } catch (e: UnrecoverableKeyException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.KEY_INVALIDATED, e)
    } catch (e: AEADBadTagException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.CORRUPTED, e)
    } catch (e: BadPaddingException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.CORRUPTED, e)
    } catch (e: IllegalBlockSizeException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.CORRUPTED, e)
    } catch (e: IllegalArgumentException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.CORRUPTED, e)
    } catch (e: GeneralSecurityException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.UNAVAILABLE, e)
    } catch (e: IllegalStateException) {
        throw PasswordCryptoException(PasswordCryptoException.Kind.UNAVAILABLE, e)
    }

    private fun encode(bytes: ByteArray): String =
        Base64.getEncoder().withoutPadding().encodeToString(bytes)

    private fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val TAG_BITS = 128
        private const val IV_BYTES = 12
        const val BIOMETRIC_VALIDITY_SECONDS = 60

        const val KEY_ALIAS_A = "password_vault_key_a"
        const val KEY_ALIAS_B = "password_vault_key_b"
    }
}
