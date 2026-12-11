/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

/**
 * 库管理页的展示顺序与筛选。
 *
 * - 置顶条目固定排在最前，其余按所选方式排序。
 * - [sortByAlias] 为 true 时按别名忽略大小写升序，同别名保持添加顺序（稳定排序）。
 * - [query] 非空时按别名、备注与不加密条目的内容过滤。
 *
 * 只影响列表显示，不改写存储顺序，也不影响输入法 chip 的匹配顺序。
 */
object PasswordVaultOrdering {

    fun apply(
        entries: List<PasswordEntry>,
        sortByAlias: Boolean,
        query: String = ""
    ): List<PasswordEntry> {
        val keyword = query.trim()
        val visible = if (keyword.isEmpty()) {
            entries
        } else {
            entries.filter { entry ->
                entry.alias.contains(keyword, ignoreCase = true) ||
                    entry.note.contains(keyword, ignoreCase = true) ||
                    entry.plaintext?.contains(keyword, ignoreCase = true) == true
            }
        }
        val ordered = if (sortByAlias) {
            visible.sortedWith(compareBy { it.alias.lowercase() })
        } else {
            visible
        }
        return ordered.filter { it.pinned } + ordered.filterNot { it.pinned }
    }
}
