/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 导出 / 导入文件编解码，纯 JVM 实现，便于单测。
 *
 * 文件结构：可读 JSON 信封，明文负载用「主密码 + PBKDF2-HMAC-SHA256」派生密钥做 AES-GCM 整体加密。
 * 原 Keystore 密文不进入导出文件（密钥不可导出、绑定设备与生物特征），导出前必须先在本机解密。
 */
object PasswordVaultCodec {

    const val FORMAT = "password-vault"
    const val VERSION = 1
    const val DEFAULT_ITERATIONS = 600_000
    const val MAX_ITERATIONS = 2_000_000

    private const val KDF_LABEL = "PBKDF2-HMAC-SHA256"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BYTES = 32

    /** 导出文件中的一条明文条目。 */
    @Serializable
    data class ExportEntry(
        val alias: String,
        val note: String,
        val authMode: AuthMode,
        val content: String
    )

    @Serializable
    private data class Payload(
        val version: Int = VERSION,
        val entries: List<ExportEntry> = emptyList()
    )

    @Serializable
    private data class Envelope(
        val format: String = FORMAT,
        val version: Int = VERSION,
        val kdf: String = KDF_LABEL,
        val iterations: Int = DEFAULT_ITERATIONS,
        val salt: String,
        val iv: String,
        val data: String
    )

    class FormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 把明文条目加密成可写入 `password-vault.enc` 的文本。 */
    @OptIn(ExperimentalSerializationApi::class)
    fun encode(
        entries: List<ExportEntry>,
        password: CharArray,
        iterations: Int = DEFAULT_ITERATIONS
    ): String {
        require(iterations in 1..MAX_ITERATIONS) { "invalid iteration count" }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt, iterations, KEY_BYTES)
        // 用可清零的字节流序列化，避免整份明文以不可擦除的 String 形式驻留。
        val plaintext = ZeroingByteArrayOutputStream().use { stream ->
            json.encodeToStream(Payload.serializer(), Payload(entries = entries), stream)
            stream.toByteArray()
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            val sealed = cipher.doFinal(plaintext)
            json.encodeToString(
                Envelope.serializer(),
                Envelope(
                    iterations = iterations,
                    salt = encode(salt),
                    iv = encode(iv),
                    data = encode(sealed)
                )
            )
        } finally {
            key.fill(0)
            plaintext.fill(0)
        }
    }

    /** 用主密码解开导出文件，返回明文条目。密码错误或文件损坏抛 [FormatException]。 */
    @OptIn(ExperimentalSerializationApi::class)
    fun decode(text: String, password: CharArray): List<ExportEntry> {
        val envelope = try {
            json.decodeFromString(Envelope.serializer(), text)
        } catch (e: Exception) {
            throw FormatException("malformed envelope", e)
        }
        if (envelope.format != FORMAT || envelope.version != VERSION) {
            throw FormatException("unsupported format or version")
        }
        if (envelope.iterations !in 1..MAX_ITERATIONS) {
            throw FormatException("invalid iteration count")
        }
        val salt = try {
            decode(envelope.salt)
        } catch (e: IllegalArgumentException) {
            throw FormatException("malformed salt", e)
        }
        val iv = try {
            decode(envelope.iv)
        } catch (e: IllegalArgumentException) {
            throw FormatException("malformed iv", e)
        }
        if (salt.size != SALT_BYTES || iv.size != IV_BYTES) {
            throw FormatException("unexpected salt or iv length")
        }
        val key = deriveKey(password, salt, envelope.iterations, KEY_BYTES)
        val plaintext = try {
            val sealed = decode(envelope.data)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(sealed)
        } catch (e: IllegalArgumentException) {
            throw FormatException("malformed payload", e)
        } catch (e: GeneralSecurityException) {
            throw FormatException("cannot decrypt payload", e)
        } finally {
            key.fill(0)
        }
        return try {
            ByteArrayInputStream(plaintext).use { stream ->
                json.decodeFromStream(Payload.serializer(), stream).entries
            }
        } catch (e: Exception) {
            throw FormatException("malformed payload json", e)
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * PBKDF2-HMAC-SHA256。自行实现以保证 JVM 单测与 Android 各 API 级别行为一致
     * （Android 26 以下缺少同名 JCA 算法）。
     */
    internal fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int
    ): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyLength > 0) { "keyLength must be positive" }
        val passwordBytes = Charsets.UTF_8.encode(CharBuffer.wrap(password)).let { buffer ->
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
        val mac = Mac.getInstance("HmacSHA256")
        val hashLength = mac.macLength
        val blockCount = (keyLength + hashLength - 1) / hashLength
        val out = ByteArray(blockCount * hashLength)
        try {
            for (block in 1..blockCount) {
                mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
                mac.update(salt)
                val index = byteArrayOf(
                    (block ushr 24).toByte(),
                    (block ushr 16).toByte(),
                    (block ushr 8).toByte(),
                    block.toByte()
                )
                var u = mac.doFinal(index)
                val t = u.copyOf()
                repeat(iterations - 1) {
                    u = mac.doFinal(u)
                    for (i in t.indices) {
                        t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                    }
                }
                System.arraycopy(t, 0, out, (block - 1) * hashLength, hashLength)
                u.fill(0)
                t.fill(0)
            }
            return out.copyOf(keyLength)
        } finally {
            passwordBytes.fill(0)
            out.fill(0)
        }
    }

    private fun encode(bytes: ByteArray): String =
        Base64.getEncoder().withoutPadding().encodeToString(bytes)

    private fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)

    /** 关闭时清零内部缓冲，避免明文 JSON 以字节数组形式长驻堆内存。 */
    private class ZeroingByteArrayOutputStream : ByteArrayOutputStream() {
        override fun close() {
            buf.fill(0)
            super.close()
        }
    }
}
