/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PasswordStoreTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun store(): PasswordStore {
        val dir = temporary.newFolder("password_vault")
        return PasswordStore(File(dir, "vault.json"))
    }

    @Test
    fun emptyStoreReturnsEmptyList() {
        val s = store()
        assertTrue(s.load().isEmpty())
    }

    @Test
    fun saveAndLoadRoundTripsEntries() {
        val s = store()
        val entries = listOf(
            PasswordEntry(
                id = "id-1",
                alias = "gmail",
                note = "邮箱",
                authMode = AuthMode.NONE,
                plaintext = "my-password"
            ),
            PasswordEntry(
                id = "id-2",
                alias = "Bank",
                note = "银行",
                authMode = AuthMode.NONE,
                plaintext = "other"
            )
        )
        s.save(entries)
        val loaded = s.load()
        assertEquals(2, loaded.size)
        assertEquals("gmail", loaded[0].alias)
        assertEquals("邮箱", loaded[0].note)
        assertEquals(AuthMode.NONE, loaded[0].authMode)
        assertEquals("my-password", loaded[0].plaintext)
        assertEquals("Bank", loaded[1].alias)
    }

    @Test(expected = PasswordStore.CorruptedException::class)
    fun corruptedFileThrows() {
        val dir = temporary.newFolder("corrupted")
        val file = File(dir, "vault.json")
        file.writeText("this is not valid json {{{", Charsets.UTF_8)
        val s = PasswordStore(file)
        s.load()
    }

    @Test
    fun saveOverwritesPreviousContent() {
        val s = store()
        s.save(listOf(PasswordEntry("a", "one", "n1", AuthMode.NONE, "p1")))
        s.save(listOf(PasswordEntry("b", "two", "n2", AuthMode.NONE, "p2")))
        val loaded = s.load()
        assertEquals(1, loaded.size)
        assertEquals("two", loaded[0].alias)
    }

    @Test
    fun aliasValidationRejectsNonLetters() {
        assertFalse(PasswordEntry.isAliasValid(""))
        assertFalse(PasswordEntry.isAliasValid("gmail1"))
        assertFalse(PasswordEntry.isAliasValid("my alias"))
        assertFalse(PasswordEntry.isAliasValid("alias-"))
        assertTrue(PasswordEntry.isAliasValid("gmail"))
        assertTrue(PasswordEntry.isAliasValid("Bank"))
        assertTrue(PasswordEntry.isAliasValid("ABCdef"))
    }
}
