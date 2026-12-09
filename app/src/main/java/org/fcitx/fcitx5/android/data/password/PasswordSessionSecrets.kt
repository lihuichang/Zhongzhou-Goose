/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

/**
 * 「密钥认证」条目在本次 IME 会话内解密后的明文缓存。
 *
 * - 只缓存 [CharArray]，不缓存 String，避免明文以不可清理的字符串常驻。
 * - 换输入框、库内容变化或服务销毁时整体清零。
 * - 「生物认证」条目永不进入缓存，每次触发都重新认证。
 */
object PasswordSessionSecrets {

    private val cache = LinkedHashMap<String, CharArray>()

    @Synchronized
    fun get(entryId: String): CharArray? = cache[entryId]?.copyOf()

    @Synchronized
    fun put(entryId: String, secret: CharArray) {
        cache.remove(entryId)?.fill('\u0000')
        cache[entryId] = secret.copyOf()
        secret.fill('\u0000')
    }

    @Synchronized
    fun clear() {
        cache.values.forEach { it.fill('\u0000') }
        cache.clear()
    }
}
