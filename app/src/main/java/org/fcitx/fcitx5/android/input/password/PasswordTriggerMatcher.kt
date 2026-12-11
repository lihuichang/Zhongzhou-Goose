/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.password

import org.fcitx.fcitx5.android.data.password.PasswordEntry

/**
 * 别名与预编辑文本的匹配。
 *
 * 别名允许重复；比较时忽略大小写、空白与拼音分隔符（如 `a b c` / `a'b'c` 视为 `abc`）。
 * 部分方案会在预编辑后追加注释（表情/符号），因此按“预编辑以别名开头且后继不是字母”匹配，
 * 避免注释内容干扰。命中后键盘上方展示备注 chip，点按即触发该条目。
 * 最多同时展示 [MAX_SUGGESTIONS] 条，避免重复别名无限占位；chip 条可横向滚动。
 */
object PasswordTriggerMatcher {

    const val MAX_SUGGESTIONS = 8

    /** 预先归一化别名的索引项，避免每次按键都为全部条目构造字符串。 */
    class IndexedEntry internal constructor(
        val alias: String,
        val entry: PasswordEntry
    )

    fun buildIndex(entries: List<PasswordEntry>): List<IndexedEntry> =
        entries.mapNotNull { entry ->
            val alias = normalize(entry.alias)
            if (alias.isEmpty()) null else IndexedEntry(alias, entry)
        }

    fun matchIndex(
        index: List<IndexedEntry>,
        preedit: String,
        include: (PasswordEntry) -> Boolean = { true }
    ): List<PasswordEntry> {
        val key = normalize(preedit)
        if (key.isEmpty()) return emptyList()
        return index.asSequence()
            .filter {
                key.startsWith(it.alias) &&
                    (key.length == it.alias.length || !key[it.alias.length].isAsciiLetter())
            }
            .map { it.entry }
            // 先过滤再截断：密码框内只保留加密条目时，不能被前面的明文条目占满名额。
            .filter(include)
            .take(MAX_SUGGESTIONS)
            .toList()
    }

    fun match(entries: List<PasswordEntry>, preedit: String): List<PasswordEntry> =
        matchIndex(buildIndex(entries), preedit)

    private fun normalize(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch.isWhitespace() || ch == '\'' || ch == '’') continue
            append(ch.lowercaseChar())
        }
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
}
