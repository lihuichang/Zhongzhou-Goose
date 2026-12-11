/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class PasswordRepositoryTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun repository(crypto: PasswordCrypto?): PasswordRepository {
        val dir = temporary.newFolder()
        return PasswordRepository(PasswordStore(File(dir, "vault.json")), crypto)
    }

    @Test
    fun corruptedVaultIsReportedAndBlocksWrites() {
        val dir = temporary.newFolder()
        val file = File(dir, "vault.json")
        file.writeText("{ not json", Charsets.UTF_8)
        val repository = PasswordRepository(PasswordStore(file), null)
        repository.load()
        assertTrue(repository.loadFailed.value)
        assertNull(repository.add("abc", "", AuthMode.NONE, "text"))
        assertTrue(repository.entries.value.isEmpty())
        assertFalse(repository.clearAll())
        assertEquals("{ not json", file.readText(Charsets.UTF_8))
    }

    @Test
    fun pinningPersistsAndClearAllEmptiesVault() {
        val dir = temporary.newFolder()
        val store = PasswordStore(File(dir, "vault.json"))
        val repository = PasswordRepository(store, null)
        repository.add("abc", "", AuthMode.NONE, "one")
        val id = repository.add("def", "", AuthMode.NONE, "two")!!

        assertTrue(repository.setPinned(id, true))
        assertTrue(store.load().single { it.id == id }.pinned)

        assertTrue(repository.clearAll())
        assertTrue(repository.entries.value.isEmpty())
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun reencryptingKeepsPinnedState() {
        val repository = repository(FakeCrypto())
        val id = repository.add("abc", "", AuthMode.KEY_ONLY, "secret")!!
        assertTrue(repository.setPinned(id, true))

        assertTrue(repository.update(id, "abc", "", AuthMode.KEY_ONLY, "new-secret"))
        assertTrue(repository.entries.value.single().pinned)
    }

    @Test
    fun keyOnlyEntryIsStoredEncryptedAndDecryptsBack() {
        val crypto = FakeCrypto()
        val repository = repository(crypto)
        val id = repository.add("gmail", "邮箱", AuthMode.KEY_ONLY, "secret")
        assertNotNull(id)
        val entry = repository.entries.value.single()
        assertNull(entry.plaintext)
        assertNotNull(entry.cipher)
        assertEquals(AuthMode.KEY_ONLY, crypto.lastMode)
        assertEquals("secret", String(repository.decryptBytes(entry), Charsets.UTF_8))
    }

    @Test
    fun biometricEncryptionPropagatesAuthenticationRequirement() {
        val crypto = FakeCrypto().apply {
            encryptFailure = PasswordCryptoException(
                PasswordCryptoException.Kind.NEEDS_AUTHENTICATION
            )
        }
        val repository = repository(crypto)
        val error = runCatching {
            repository.add("bank", "银行", AuthMode.BIOMETRIC, "123456")
        }.exceptionOrNull()
        assertTrue(error is PasswordCryptoException)
        assertEquals(
            PasswordCryptoException.Kind.NEEDS_AUTHENTICATION,
            (error as PasswordCryptoException).kind
        )
        assertTrue(repository.entries.value.isEmpty())
    }

    @Test
    fun keyInvalidatedAndCorruptedAreReported() {
        val crypto = FakeCrypto()
        val repository = repository(crypto)
        repository.add("gmail", "", AuthMode.KEY_ONLY, "secret")
        val entry = repository.entries.value.single()

        crypto.decryptFailure =
            PasswordCryptoException(PasswordCryptoException.Kind.KEY_INVALIDATED)
        assertEquals(
            PasswordCryptoException.Kind.KEY_INVALIDATED,
            assertThrows(PasswordCryptoException::class.java) {
                repository.decryptBytes(entry)
            }.kind
        )

        crypto.decryptFailure =
            PasswordCryptoException(PasswordCryptoException.Kind.CORRUPTED)
        assertEquals(
            PasswordCryptoException.Kind.CORRUPTED,
            assertThrows(PasswordCryptoException::class.java) {
                repository.decryptBytes(entry)
            }.kind
        )
    }

    @Test
    fun editingEncryptedEntryWithBlankContentKeepsCipher() {
        val crypto = FakeCrypto()
        val repository = repository(crypto)
        val id = repository.add("gmail", "邮箱", AuthMode.KEY_ONLY, "secret")!!
        val before = repository.entries.value.single().cipher

        assertTrue(repository.update(id, "gmailx", "新备注", AuthMode.KEY_ONLY, ""))
        val after = repository.entries.value.single()
        assertEquals("gmailx", after.alias)
        assertEquals(before, after.cipher)
    }

    @Test
    fun editingEncryptedEntryWithNewContentReencrypts() {
        val crypto = FakeCrypto()
        val repository = repository(crypto)
        val id = repository.add("gmail", "", AuthMode.KEY_ONLY, "secret")!!
        val before = repository.entries.value.single().cipher

        assertTrue(repository.update(id, "gmail", "", AuthMode.KEY_ONLY, "new-secret"))
        val after = repository.entries.value.single()
        assertFalse(before == after.cipher)
        assertArrayEquals("new-secret".toByteArray(), repository.decryptBytes(after))
    }

    @Test
    fun switchingToPlaintextStoresPlaintextAndDropsCipher() {
        val crypto = FakeCrypto()
        val repository = repository(crypto)
        val id = repository.add("gmail", "", AuthMode.KEY_ONLY, "secret")!!

        assertTrue(repository.update(id, "gmail", "", AuthMode.NONE, "plain"))
        val after = repository.entries.value.single()
        assertEquals("plain", after.plaintext)
        assertNull(after.cipher)
        assertEquals(AuthMode.NONE, after.authMode)
    }

    @Test
    fun plaintextEntryRequiresNonEmptyContent() {
        val repository = repository(null)
        assertNull(repository.add("abc", "note", AuthMode.NONE, ""))
        assertTrue(repository.entries.value.isEmpty())
        val id = repository.add("abc", "note", AuthMode.NONE, "text")!!
        assertFalse(repository.update(id, "abc", "note", AuthMode.NONE, ""))
        assertEquals("text", repository.entries.value.single().plaintext)
    }

    @Test
    fun encryptedEntryRequiresContentOnAddAndModeChange() {
        val repository = repository(FakeCrypto())
        assertNull(repository.add("abc", "note", AuthMode.KEY_ONLY, ""))
        assertNull(repository.add("abc", "note", AuthMode.BIOMETRIC, ""))
        val id = repository.add("abc", "note", AuthMode.KEY_ONLY, "secret")!!
        // 同认证模式留空：保留原密文。
        assertTrue(repository.update(id, "abc", "note", AuthMode.KEY_ONLY, ""))
        // 修改认证模式留空：拒绝，避免加密空字符串覆盖原内容。
        assertFalse(repository.update(id, "abc", "note", AuthMode.BIOMETRIC, ""))
        assertEquals(AuthMode.KEY_ONLY, repository.entries.value.single().authMode)
    }

    @Test
    fun addAllEncryptsEveryEntryAndPersists() {
        val crypto = FakeCrypto()
        val dir = temporary.newFolder()
        val store = PasswordStore(File(dir, "vault.json"))
        val repository = PasswordRepository(store, crypto)
        val count = repository.addAll(
            listOf(
                NewEntry("a", "", AuthMode.NONE, "one"),
                NewEntry("b", "", AuthMode.KEY_ONLY, "two"),
                NewEntry("bad1", "", AuthMode.NONE, "invalid")
            )
        )
        assertEquals(2, count)
        assertEquals(2, repository.entries.value.size)
        assertNull(repository.entries.value[1].plaintext)
        assertNotNull(repository.entries.value[1].cipher)
        assertEquals(2, store.load().size)
    }

    @Test
    fun biometricAuthenticationNeededDelegatesToCrypto() {
        val crypto = FakeCrypto().apply { biometricNeeded = true }
        assertTrue(repository(crypto).biometricAuthenticationNeeded())
        crypto.biometricNeeded = false
        assertFalse(repository(crypto).biometricAuthenticationNeeded())
    }

    /** 可注入失败与状态的假加密实现。 */
    private class FakeCrypto : PasswordCrypto {
        var encryptFailure: PasswordCryptoException? = null
        var decryptFailure: PasswordCryptoException? = null
        var biometricNeeded = false
        var lastMode: AuthMode? = null

        override fun encrypt(mode: AuthMode, plaintext: ByteArray): PasswordEntry.CipherBlob {
            encryptFailure?.let { throw it }
            lastMode = mode
            return PasswordEntry.CipherBlob(
                iv = "iv",
                data = Base64.getEncoder().encodeToString(plaintext.reversedArray())
            )
        }

        override fun decrypt(mode: AuthMode, blob: PasswordEntry.CipherBlob): ByteArray {
            decryptFailure?.let { throw it }
            return Base64.getDecoder().decode(blob.data).reversedArray()
        }

        override fun biometricAuthenticationNeeded(): Boolean = biometricNeeded
    }
}
