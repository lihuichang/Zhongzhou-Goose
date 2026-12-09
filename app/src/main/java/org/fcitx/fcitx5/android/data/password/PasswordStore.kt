/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.password

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 库文件读写层。只负责「把库文件序列化到磁盘 / 从磁盘反序列化」，不做业务逻辑。
 *
 * 库文件位置（生产路径）：`context.noBackupFilesDir/password_vault/vault.json`
 * - `noBackupFilesDir` 天然不参与云备份（Android 白名单备份策略下也不参与 full-backup）。
 * - 文件存在但无法解析时抛 [CorruptedException]，由上层决定是否禁用写入，不能当作空库覆盖。
 *
 * 文件路径由构造器注入，便于 JVM 单测用 `TemporaryFolder` 替换生产目录。
 */
class PasswordStore(private val vaultFile: File) {

    @Serializable
    private data class VaultFile(
        val version: Int = CURRENT_VERSION,
        val entries: List<PasswordEntry> = emptyList()
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    /** 库文件存在但无法读取或解析时抛出；调用方不得把它当作空库覆盖写入。 */
    class CorruptedException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    /** 读取整个库。文件不存在返回空库；内容损坏抛 [CorruptedException]。 */
    fun load(): List<PasswordEntry> {
        if (!vaultFile.exists()) return emptyList()
        val text = try {
            vaultFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw CorruptedException("cannot read vault file", e)
        }
        return try {
            json.decodeFromString<VaultFile>(text).entries
        } catch (e: Exception) {
            throw CorruptedException("cannot parse vault file", e)
        }
    }

    /**
     * 原子写入整个库：先写临时文件，再 rename 覆盖原文件。
     * Linux 上 rename 会原子替换已存在的目标，因此不能先删除原文件。
     */
    fun save(entries: List<PasswordEntry>) {
        vaultFile.parentFile?.mkdirs()
        val tmp = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        val payload = VaultFile(entries = entries)
        tmp.writeText(json.encodeToString(VaultFile.serializer(), payload), Charsets.UTF_8)
        if (!tmp.renameTo(vaultFile)) {
            // 个别文件系统不支持覆盖式 rename（如 Windows 测试环境），兜底为复制覆盖。
            // 复制不是原子替换，先保留一份 .bak，避免复制中断后正式库只剩半截。
            if (vaultFile.exists()) {
                vaultFile.copyTo(File(vaultFile.parentFile, "${vaultFile.name}.bak"), overwrite = true)
            }
            tmp.copyTo(vaultFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val VAULT_DIR = "password_vault"
        private const val VAULT_FILE_NAME = "vault.json"
        const val CURRENT_VERSION = 1

        /** 生产路径构造：绑定到 Context 的 noBackupFilesDir。 */
        fun production(context: Context): PasswordStore {
            val dir = File(context.noBackupFilesDir, VAULT_DIR)
            return PasswordStore(File(dir, VAULT_FILE_NAME))
        }
    }
}
