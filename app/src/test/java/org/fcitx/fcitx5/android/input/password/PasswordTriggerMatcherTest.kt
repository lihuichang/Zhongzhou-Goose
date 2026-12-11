/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.password

import org.fcitx.fcitx5.android.data.password.AuthMode
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordTriggerMatcherTest {

    private fun entry(id: String, alias: String) = PasswordEntry(
        id = id,
        alias = alias,
        note = "note-$id",
        authMode = AuthMode.NONE,
        plaintext = "text"
    )

    @Test
    fun matchesAliasIgnoringCaseAndSeparators() {
        val entries = listOf(entry("1", "gmail"), entry("2", "Bank"))
        assertEquals(listOf("1"), PasswordTriggerMatcher.match(entries, "Gmail").map { it.id })
        assertEquals(listOf("1"), PasswordTriggerMatcher.match(entries, "g m a i l").map { it.id })
        assertEquals(listOf("1"), PasswordTriggerMatcher.match(entries, "g'mail").map { it.id })
        assertEquals(listOf("2"), PasswordTriggerMatcher.match(entries, "bank").map { it.id })
        assertTrue(PasswordTriggerMatcher.match(entries, "gmailx").isEmpty())
    }

    @Test
    fun matchesAliasBeforeTrailingAnnotation() {
        val entries = listOf(entry("1", "abc"), entry("2", "gzc"))
        // 部分方案的 lua 会在预编辑后追加注释/表情。
        assertEquals(listOf("1"), PasswordTriggerMatcher.match(entries, "abc😊").map { it.id })
        assertEquals(listOf("2"), PasswordTriggerMatcher.match(entries, "gzc 注释").map { it.id })
        assertTrue(PasswordTriggerMatcher.match(entries, "abcd").isEmpty())
    }

    @Test
    fun duplicateAliasesAreAllReturnedUpToLimit() {
        val entries = (1..PasswordTriggerMatcher.MAX_SUGGESTIONS + 1).map {
            entry(it.toString(), "pw")
        }
        val matched = PasswordTriggerMatcher.match(entries, "pw")
        assertEquals(PasswordTriggerMatcher.MAX_SUGGESTIONS, matched.size)
        assertEquals(
            (1..PasswordTriggerMatcher.MAX_SUGGESTIONS).map { it.toString() },
            matched.map { it.id }
        )
    }

    @Test
    fun emptyPreeditNeverMatches() {
        assertTrue(PasswordTriggerMatcher.match(listOf(entry("1", "a")), "").isEmpty())
    }

    @Test
    fun includeFilterRunsBeforeSuggestionLimit() {
        val plaintext = (1..PasswordTriggerMatcher.MAX_SUGGESTIONS).map {
            entry(it.toString(), "pw")
        }
        val encrypted = PasswordEntry(
            id = "enc",
            alias = "pw",
            note = "",
            authMode = AuthMode.KEY_ONLY,
            cipher = PasswordEntry.CipherBlob("iv", "data")
        )
        val matched = PasswordTriggerMatcher.matchIndex(
            PasswordTriggerMatcher.buildIndex(plaintext + encrypted),
            "pw"
        ) { it.authMode != AuthMode.NONE }
        assertEquals(listOf("enc"), matched.map { it.id })
    }
}
