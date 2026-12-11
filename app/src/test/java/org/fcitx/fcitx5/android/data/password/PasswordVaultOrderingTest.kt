/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordVaultOrderingTest {

    private fun entry(
        id: String,
        alias: String,
        note: String = "",
        plaintext: String? = null,
        pinned: Boolean = false
    ) = PasswordEntry(
        id = id,
        alias = alias,
        note = note,
        authMode = if (plaintext == null) AuthMode.KEY_ONLY else AuthMode.NONE,
        plaintext = plaintext,
        pinned = pinned
    )

    @Test
    fun pinnedEntriesComeFirstInInsertionOrder() {
        val entries = listOf(
            entry("1", "bravo"),
            entry("2", "alpha", pinned = true),
            entry("3", "charlie")
        )
        assertEquals(
            listOf("2", "1", "3"),
            PasswordVaultOrdering.apply(entries, sortByAlias = false).map { it.id }
        )
    }

    @Test
    fun aliasOrderIgnoresCaseAndKeepsPinnedFirst() {
        val entries = listOf(
            entry("1", "Banana"),
            entry("2", "apple"),
            entry("3", "Avocado", pinned = true)
        )
        assertEquals(
            listOf("3", "2", "1"),
            PasswordVaultOrdering.apply(entries, sortByAlias = true).map { it.id }
        )
    }

    @Test
    fun duplicateAliasesKeepInsertionOrder() {
        val entries = listOf(entry("1", "pw"), entry("2", "pw"), entry("3", "pw"))
        assertEquals(
            listOf("1", "2", "3"),
            PasswordVaultOrdering.apply(entries, sortByAlias = true).map { it.id }
        )
    }

    @Test
    fun queryMatchesAliasNoteAndPlaintext() {
        val entries = listOf(
            entry("1", "gmail", note = "邮箱"),
            entry("2", "bank", note = "my note"),
            entry("3", "code", plaintext = "secret-value")
        )
        assertEquals(
            listOf("1"),
            PasswordVaultOrdering.apply(entries, sortByAlias = false, query = "MAIL").map { it.id }
        )
        assertEquals(
            listOf("1"),
            PasswordVaultOrdering.apply(entries, sortByAlias = false, query = "邮箱").map { it.id }
        )
        assertEquals(
            listOf("3"),
            PasswordVaultOrdering.apply(entries, sortByAlias = false, query = "secret").map { it.id }
        )
        assertEquals(
            emptyList<String>(),
            PasswordVaultOrdering.apply(entries, sortByAlias = false, query = "nothing").map { it.id }
        )
    }
}
