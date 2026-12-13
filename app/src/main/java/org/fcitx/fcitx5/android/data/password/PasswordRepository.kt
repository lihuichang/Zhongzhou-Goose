/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 加密短语库的内存模型 + 业务入口。
 *
 * - 单例持有当前条目列表（[entries]），通过 [StateFlow] 暴露给 UI。
 * - 所有写操作（[add]/[update]/[delete]）都同步刷到磁盘，再更新 [entries]。
 * - **不缓存任何解密后的明文**；加密条目在写入时调用 [PasswordCrypto] 加密，
 *   只在触发或导出时按需解密，且解密结果由调用方负责清零。
 *
 * 安全说明：
 * - [PasswordCrypto.decrypt] / [PasswordCrypto.encrypt] 之间流转的 **ByteArray**
 *   会在本类内 `fill(0)` 清零。
 * - [PasswordEntry.CipherBlob.iv] / [CipherBlob.data] 与 [PasswordEntry.plaintext]
 *   均为 **String，Kotlin/Java 层面不可擦除**，只能缩短驻留窗口、随对象一起丢弃。
 *   这是 NONE 明文与 CipherBlob 编码的固有局限，无法通过 `fill(0)` 解决。
 */
class PasswordRepository internal constructor(
    private val store: PasswordStore,
    private val crypto: PasswordCrypto?
) {

    private val _entries = MutableStateFlow<List<PasswordEntry>>(emptyList())
    val entries: StateFlow<List<PasswordEntry>> = _entries.asStateFlow()

    private val _loadFailed = MutableStateFlow(false)

    /** 库文件存在但损坏时为 true；此时禁止写盘，避免覆盖原数据。 */
    val loadFailed: StateFlow<Boolean> = _loadFailed.asStateFlow()

    private val loadLock = Any()

    /** 串行化所有写操作，避免并发保存写同一个临时文件或互相覆盖内存列表。 */
    private val writeLock = Any()

    @Volatile
    private var loaded = false

    /** 从磁盘加载一次；并发调用会串行化，写操作前也会等待加载完成。 */
    fun load() {
        synchronized(loadLock) {
            if (loaded) return
            _entries.value = try {
                store.load()
            } catch (_: PasswordStore.CorruptedException) {
                _loadFailed.value = true
                emptyList()
            }
            loaded = true
        }
    }

    private fun ensureLoaded() {
        if (!loaded) load()
    }

    /**
     * 库文件修复后重新读取；成功返回 true。
     *
     * 全程持有 loadLock，避免与并发 [load] 的重置/读取产生竞态。
     */
    fun reload(): Boolean = synchronized(writeLock) {
        synchronized(loadLock) {
            loaded = false
            _loadFailed.value = false
            _entries.value = try {
                store.load()
            } catch (_: PasswordStore.CorruptedException) {
                _loadFailed.value = true
                emptyList()
            }
            loaded = true
        }
        !_loadFailed.value
    }

    /**
     * 新增一条条目。返回新条目 id；别名非法或写盘失败返回 null。
     *
     * [content] 对 [AuthMode.NONE] 是明文，对加密模式是待加密原文。
     * 加密失败（如生物认证未完成）会抛 [PasswordCryptoException]，由 UI 处理。
     */
    @Throws(PasswordCryptoException::class)
    fun add(alias: String, note: String, authMode: AuthMode, content: String?): String? =
        synchronized(writeLock) {
            ensureLoaded()
            if (!PasswordEntry.isAliasValid(alias)) return@synchronized null
            // 新建任何模式的条目都不允许空内容。
            if (content.isNullOrEmpty()) return@synchronized null
            val entry = buildEntry(PasswordEntry.newId(), alias, note, authMode, content)
            val next = _entries.value + entry
            if (!persist(next)) return@synchronized null
            _entries.value = next
            entry.id
        }

    /**
     * 更新一条条目。
     *
     * - 同模式、加密条目、[content] 为空：保留原密文（复用同一 [PasswordEntry.CipherBlob] 引用）。
     * - 切换模式、[content] 为空：解密原密文（或取 NONE 条目原明文）作源，按新模式重新加密；
     *   解密失败抛 [PasswordCryptoException]，条目不变。
     * - [content] 非空：用新内容重新加密（或作 NONE 明文）。
     * - NONE -> NONE 且内容为空：保留原内容。
     */
    @Throws(PasswordCryptoException::class)
    fun update(
        id: String,
        alias: String,
        note: String,
        authMode: AuthMode,
        content: String?
    ): Boolean = synchronized(writeLock) {
        ensureLoaded()
        if (!PasswordEntry.isAliasValid(alias)) return@synchronized false
        val current = _entries.value.firstOrNull { it.id == id } ?: return@synchronized false
        val empty = content.isNullOrEmpty()

        val updated = when (authMode) {
            AuthMode.NONE -> when {
                // NONE -> NONE
                current.authMode == AuthMode.NONE && empty -> current.copy(
                    alias = alias,
                    note = note
                )
                // 加密 -> NONE，空内容：解密原密文作明文。
                empty -> {
                    val plaintext = decryptCurrentString(current)
                    current.copy(
                        alias = alias,
                        note = note,
                        authMode = authMode,
                        plaintext = plaintext,
                        cipher = null
                    )
                }
                // 内容不为空 -> NONE
                else -> current.copy(
                    alias = alias,
                    note = note,
                    authMode = authMode,
                    plaintext = content.orEmpty(),
                    cipher = null
                )
            }

            else -> {
                val keepCipher = current.authMode == authMode &&
                    current.cipher != null && empty
                if (keepCipher) {
                    // 复用原密文引用（CipherBlob 为 String，不可变，共享引用安全）。
                    current.copy(alias = alias, note = note, authMode = authMode)
                } else {
                    // 换模式或填新内容时优先用 ByteArray 作源，避免 String 中间态（NONE 源除外）。
                    val sourceBytes: ByteArray? = when {
                        !empty -> null
                        current.authMode == AuthMode.NONE -> null
                        else -> decryptCurrentBytes(current)
                    }
                    try {
                        if (sourceBytes != null) {
                            buildEntryBytes(id, alias, note, authMode, sourceBytes)
                                .copy(pinned = current.pinned)
                        } else {
                            val source: String = when {
                                !empty -> content.orEmpty()
                                else -> current.plaintext.orEmpty()
                            }
                            buildEntry(id, alias, note, authMode, source)
                                .copy(pinned = current.pinned)
                        }
                    } finally {
                        sourceBytes?.fill(0)
                    }
                }
            }
        }
        val next = _entries.value.map { if (it.id == id) updated else it }
        if (!persist(next)) return@synchronized false
        _entries.value = next
        true
    }

    /** 按条目原认证模式解密其密文，返回明文 String（NONE 目标使用）。 */
    @Throws(PasswordCryptoException::class)
    private fun decryptCurrentString(entry: PasswordEntry): String {
        val bytes = decryptCurrentBytes(entry)
        return try {
            String(bytes, Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    /** 按条目原认证模式解密其密文，返回 ByteArray；调用方负责 fill(0)。 */
    @Throws(PasswordCryptoException::class)
    private fun decryptCurrentBytes(entry: PasswordEntry): ByteArray {
        val blob = entry.cipher ?: throw PasswordCryptoException(
            PasswordCryptoException.Kind.CORRUPTED,
            IllegalStateException("encrypted entry has no cipher")
        )
        return cryptoOrThrow().decrypt(entry.authMode, blob)
    }

    /** 删除一条条目。写盘失败时保留原状态并返回 false。 */
    fun delete(id: String): Boolean = synchronized(writeLock) {
        ensureLoaded()
        val next = _entries.value.filterNot { it.id == id }
        if (next.size == _entries.value.size) return@synchronized true
        if (!persist(next)) return@synchronized false
        _entries.value = next
        true
    }

    /** 置顶 / 取消置顶。写盘失败时保留原状态并返回 false。 */
    fun setPinned(id: String, pinned: Boolean): Boolean = synchronized(writeLock) {
        ensureLoaded()
        val current = _entries.value.firstOrNull { it.id == id } ?: return@synchronized false
        if (current.pinned == pinned) return@synchronized true
        val next = _entries.value.map { if (it.id == id) it.copy(pinned = pinned) else it }
        if (!persist(next)) return@synchronized false
        _entries.value = next
        true
    }

    /** 清空全部条目。损坏库或写盘失败时保留原状态并返回 false。 */
    fun clearAll(): Boolean = synchronized(writeLock) {
        ensureLoaded()
        if (_loadFailed.value) return@synchronized false
        if (_entries.value.isEmpty()) return@synchronized true
        if (!persist(emptyList())) return@synchronized false
        _entries.value = emptyList()
        true
    }

    /**
     * 批量导入。先全部加密再一次性落盘，避免中途失败留下半批条目。
     * 返回成功导入条数；别名全部非法或写盘失败返回 0。
     *
     * 加密中途失败时，已生成的 [PasswordEntry.CipherBlob] 为 String，无法擦除；
     * 但 encrypt 的入参 ByteArray 已在 [buildEntry] 内 `fill(0)`。
     */
    @Throws(PasswordCryptoException::class)
    fun addAll(items: List<NewEntry>): Int = synchronized(writeLock) {
        ensureLoaded()
        val valid = items.filter {
            PasswordEntry.isAliasValid(it.alias) && it.content.isNotEmpty()
        }
        if (valid.isEmpty()) return@synchronized 0
        val created = valid.map {
            buildEntry(PasswordEntry.newId(), it.alias, it.note, it.authMode, it.content)
        }
        val next = _entries.value + created
        if (!persist(next)) return@synchronized 0
        _entries.value = next
        created.size
    }

    /**
     * 读取条目明文。调用方用完后必须把返回数组清零。
     * 加密条目解密失败会抛 [PasswordCryptoException]。
     *
     * NONE 条目返回的是 `plaintext.toByteArray()` 的拷贝，调用方清零即可；
     * 原 plaintext String 不受影响（String 不可变，属 NONE 模式固有局限）。
     */
    @Throws(PasswordCryptoException::class)
    fun decryptBytes(entry: PasswordEntry): ByteArray = when (entry.authMode) {
        AuthMode.NONE -> entry.plaintext.orEmpty().toByteArray(Charsets.UTF_8)
        else -> {
            val blob = entry.cipher ?: throw PasswordCryptoException(
                PasswordCryptoException.Kind.CORRUPTED,
                IllegalStateException("encrypted entry has no cipher")
            )
            cryptoOrThrow().decrypt(entry.authMode, blob)
        }
    }

    /** 密钥 B 当前是否需要生物认证；无加密条目或未接入加密时返回 false。 */
    @Throws(PasswordCryptoException::class)
    fun biometricAuthenticationNeeded(): Boolean =
        crypto?.biometricAuthenticationNeeded() ?: false

    /** 用 String 内容构建条目（NONE 明文 / 加密模式先转 ByteArray 再加密）。 */
    @Throws(PasswordCryptoException::class)
    private fun buildEntry(
        id: String,
        alias: String,
        note: String,
        authMode: AuthMode,
        content: String?
    ): PasswordEntry = when (authMode) {
        AuthMode.NONE -> PasswordEntry(
            id = id,
            alias = alias,
            note = note,
            authMode = authMode,
            plaintext = content.orEmpty(),
            cipher = null
        )

        else -> {
            val bytes = content.orEmpty().toByteArray(Charsets.UTF_8)
            try {
                buildEntryBytes(id, alias, note, authMode, bytes)
            } finally {
                bytes.fill(0)
            }
        }
    }

    /**
     * 用 ByteArray 内容构建条目，避免 String 中间态。
     * 调用方负责在返回后清零 [contentBytes]（本方法不修改入参）。
     */
    @Throws(PasswordCryptoException::class)
    private fun buildEntryBytes(
        id: String,
        alias: String,
        note: String,
        authMode: AuthMode,
        contentBytes: ByteArray
    ): PasswordEntry = when (authMode) {
        AuthMode.NONE -> PasswordEntry(
            id = id,
            alias = alias,
            note = note,
            authMode = authMode,
            plaintext = String(contentBytes, Charsets.UTF_8),
            cipher = null
        )

        else -> PasswordEntry(
            id = id,
            alias = alias,
            note = note,
            authMode = authMode,
            plaintext = null,
            cipher = cryptoOrThrow().encrypt(authMode, contentBytes)
        )
    }

    private fun cryptoOrThrow(): PasswordCrypto = crypto ?: throw PasswordCryptoException(
        PasswordCryptoException.Kind.UNAVAILABLE,
        IllegalStateException("password crypto is unavailable")
    )

    /** 先落盘再更新内存，避免界面显示已保存但磁盘仍是旧内容。 */
    private fun persist(entries: List<PasswordEntry>): Boolean {
        // 原库文件解析失败时禁止写盘，否则会覆盖仍可能可恢复的数据。
        if (_loadFailed.value) return false
        val saved = runCatching { store.save(entries) }.isSuccess
        if (saved) PasswordSessionSecrets.clear()
        return saved
    }

    companion object {
        @Volatile
        private var instance: PasswordRepository? = null

        fun get(context: Context): PasswordRepository =
            instance ?: synchronized(this) {
                instance ?: PasswordRepository(
                    PasswordStore.production(context.applicationContext),
                    KeystoreManager()
                ).also { instance = it }
            }
    }
}

/** 批量导入用的明文条目。 */
data class NewEntry(
    val alias: String,
    val note: String,
    val authMode: AuthMode,
    val content: String
)
