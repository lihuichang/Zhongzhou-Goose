/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordVaultCodecTest {

    private val sample = listOf(
        PasswordVaultCodec.ExportEntry("gmail", "邮箱", AuthMode.KEY_ONLY, "p@ssw0rd-中文"),
        PasswordVaultCodec.ExportEntry("Bank", "", AuthMode.BIOMETRIC, "123456"),
        PasswordVaultCodec.ExportEntry("hello", "短语", AuthMode.NONE, "你好，世界")
    )

    @Test
    fun pbkdf2MatchesKnownSha256Vector() {
        val derived = PasswordVaultCodec.deriveKey(
            "password".toCharArray(),
            "salt".toByteArray(Charsets.UTF_8),
            1,
            32
        )
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            derived.joinToString("") { "%02x".format(it) }
        )
    }

    @Test
    fun encodeDecodeRoundTripsAllFields() {
        val encoded = PasswordVaultCodec.encode(sample, "master".toCharArray(), iterations = 1000)
        val decoded = PasswordVaultCodec.decode(encoded, "master".toCharArray())
        assertEquals(sample, decoded)
    }

    @Test
    fun wrongPasswordFailsToDecode() {
        val encoded = PasswordVaultCodec.encode(sample, "master".toCharArray(), iterations = 1000)
        val error = runCatching {
            PasswordVaultCodec.decode(encoded, "wrong".toCharArray())
        }.exceptionOrNull()
        assertTrue(error is PasswordVaultCodec.FormatException)
    }

    @Test
    fun corruptedCiphertextFailsToDecode() {
        val encoded = PasswordVaultCodec.encode(sample, "master".toCharArray(), iterations = 1000)
        val tampered = encoded.replace("\"data\":\"", "\"data\":\"AAAA")
        val error = runCatching {
            PasswordVaultCodec.decode(tampered, "master".toCharArray())
        }.exceptionOrNull()
        assertTrue(error is PasswordVaultCodec.FormatException)
    }

    @Test
    fun nonVaultJsonFailsToDecode() {
        val error = runCatching {
            PasswordVaultCodec.decode("{}", "master".toCharArray())
        }.exceptionOrNull()
        assertTrue(error is PasswordVaultCodec.FormatException)
    }
}
