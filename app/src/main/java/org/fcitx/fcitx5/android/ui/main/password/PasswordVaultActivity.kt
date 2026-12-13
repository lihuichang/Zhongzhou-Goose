/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.password

import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.password.AuthMode
import org.fcitx.fcitx5.android.data.password.NewEntry
import org.fcitx.fcitx5.android.data.password.PasswordCryptoException
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordRepository
import org.fcitx.fcitx5.android.data.password.PasswordVaultCodec
import org.fcitx.fcitx5.android.data.password.PasswordVaultOrdering
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.password.PasswordBiometricBridge
import org.fcitx.fcitx5.android.ui.common.OperationStatusView
import org.fcitx.fcitx5.android.ui.common.SettingsUiActivity
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorUi
import org.fcitx.fcitx5.android.utils.settingsColor

/**
 * 加密短语库管理页：搜索 + 列表 + 新建 / 编辑 / 删除 + 置顶 / 排序 / 清空 + 导入导出。
 *
 * 纯代码构建，沿用 [SettingsUiActivity] 的 Material 主题和键盘测试入口，
 * 布局方式与 [org.fcitx.fcitx5.android.ui.main.stats.InputStatsActivity] 一致。
 * 加密条目只保存 Keystore 密文，列表不解密展示。
 */
class PasswordVaultActivity : SettingsUiActivity() {

    private val repository by lazy { PasswordRepository.get(this) }
    private val prefs by lazy { AppPrefs.getInstance().internal }
    private lateinit var list: LinearLayout
    private var query = ""

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> uri?.let(::runExport) }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(::runImport) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            // 读盘放到后台，避免首次进入库页面时阻塞界面。
            withContext(Dispatchers.IO) { repository.load() }
            if (repository.loadFailed.value) {
                showCorruptedVaultDialog()
            }
        }

        val toolbar = MaterialToolbar(this).apply {
            setTitle(R.string.password_vault_title)
            setNavigationIcon(R.drawable.ic_baseline_arrow_back_24)
        }
        val searchLayout = TextInputLayout(this).apply {
            hint = getString(R.string.password_vault_search_hint)
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val searchField = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        searchLayout.addView(searchField, LinearLayout.LayoutParams(-1, -2))
        searchField.doAfterTextChanged {
            query = it?.toString().orEmpty()
            render()
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(-1, -2))
            addView(searchLayout, LinearLayout.LayoutParams(-1, -2))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.entries.collect { render() }
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_ADD, 0, R.string.password_vault_add)
            .setIcon(R.drawable.ic_baseline_plus_24)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, MENU_ABOUT, 1, R.string.password_vault_about)
        menu.add(0, MENU_IMPORT, 2, R.string.password_vault_import)
        menu.add(0, MENU_EXPORT, 3, R.string.password_vault_export)
        val sortByAlias = prefs.passwordVaultSortByAlias.getValue()
        val sort = menu.addSubMenu(0, MENU_SORT, 4, R.string.password_vault_sort)
        sort.add(0, MENU_SORT_ADDED, 0, R.string.password_vault_sort_added).apply {
            isCheckable = true
            isChecked = !sortByAlias
        }
        sort.add(0, MENU_SORT_ALIAS, 1, R.string.password_vault_sort_alias).apply {
            isCheckable = true
            isChecked = sortByAlias
        }
        val options: SubMenu = menu.addSubMenu(0, MENU_OPTIONS, 5, R.string.password_vault_options)
        options.add(0, MENU_SHOW_PASSWORD_ON_MODIFIED_TYPE, 0, R.string.password_vault_show_password_on_modified_type).apply {
            isCheckable = true
            isChecked = prefs.passwordVaultShowOnModifiedTypeFields.getValue()
        }
        options.add(0, MENU_SHOW_PASSWORD_INCLUDE_ENCRYPT, 1, R.string.password_vault_show_password_include_encrypt).apply {
            isCheckable = true
            isChecked = prefs.passwordVaultShowIncludeEncryptFields.getValue()
        }
        options.add(0, MENU_SHOW_IN_PASSWORD, 2, R.string.password_vault_show_in_password_fields).apply {
            isCheckable = true
            isChecked = prefs.passwordVaultShowInPasswordFields.getValue()
        }
        menu.add(0, MENU_CLEAR_ALL, 6, R.string.password_vault_clear_all)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_ADD -> {
            if (repository.loadFailed.value) {
                toast(R.string.password_vault_corrupted_message)
            } else {
                showEditor(null)
            }
            true
        }

        MENU_IMPORT -> {
            importLauncher.launch(arrayOf("*/*"))
            true
        }

        MENU_EXPORT -> {
            if (repository.entries.value.isEmpty()) {
                toast(R.string.password_vault_export_empty)
            } else {
                exportLauncher.launch(EXPORT_FILE_NAME)
            }
            true
        }

        MENU_SORT_ADDED, MENU_SORT_ALIAS -> {
            prefs.passwordVaultSortByAlias.setValue(item.itemId == MENU_SORT_ALIAS)
            invalidateOptionsMenu()
            render()
            true
        }
        
        MENU_SHOW_PASSWORD_ON_MODIFIED_TYPE -> {
            val enabled = !prefs.passwordVaultShowOnModifiedTypeFields.getValue()
            prefs.passwordVaultShowOnModifiedTypeFields.setValue(enabled)
            item.isChecked = enabled
            item.subMenu?.close()
            true
        }
        
        MENU_SHOW_PASSWORD_INCLUDE_ENCRYPT -> {
            val enabled = !prefs.passwordVaultShowIncludeEncryptFields.getValue()
            prefs.passwordVaultShowIncludeEncryptFields.setValue(enabled)
            item.isChecked = enabled
            item.subMenu?.close()
            true
        }

        MENU_SHOW_IN_PASSWORD -> {
            val enabled = !prefs.passwordVaultShowInPasswordFields.getValue()
            prefs.passwordVaultShowInPasswordFields.setValue(enabled)
            item.isChecked = enabled
            item.subMenu?.close()
            true
        }

        MENU_CLEAR_ALL -> {
            confirmClearAll()
            true
        }

        MENU_ABOUT -> {
            showAbout()
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private fun render() {
        list.removeAllViews()
        val entries = repository.entries.value
        if (entries.isEmpty()) {
            list.addView(OperationStatusView(this).apply {
                show(getString(R.string.password_vault_empty))
            }, cardParams())
            return
        }
        val visible = PasswordVaultOrdering.apply(
            entries = entries,
            sortByAlias = prefs.passwordVaultSortByAlias.getValue(),
            query = query
        )
        if (visible.isEmpty()) {
            list.addView(OperationStatusView(this).apply {
                show(getString(R.string.password_vault_search_empty))
            }, cardParams())
            return
        }
        visible.forEachIndexed { index, entry ->
            list.addView(entryRow(index, entry), cardParams())
        }
    }

    private fun entryRow(index: Int, entry: PasswordEntry): View {
        val summary = if (entry.authMode == AuthMode.NONE) {
            // 不加密条目备注为空时直接展示内容。
            entry.note.ifEmpty { entry.plaintext.orEmpty() }
        } else {
            // 加密条目备注为空时用四个星号占位。
            entry.note.ifEmpty { "****" }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(4), dp(6))
            // 序号只用于条目多时对照翻页，不参与匹配或存储；
            addView(MaterialTextView(this@PasswordVaultActivity).apply {
                text = "${index + 1}."
                textSize = 20f
                setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
            addView(ImageView(this@PasswordVaultActivity).apply {
                setImageResource(authIcon(entry.authMode))
                imageTintList = ColorStateList.valueOf(
                    settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                contentDescription = getString(authLabel(entry.authMode))
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            addView(LinearLayout(this@PasswordVaultActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(MaterialTextView(this@PasswordVaultActivity).apply {
                    text = entry.alias
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                    setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurface))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-2, -2))
                addView(MaterialTextView(this@PasswordVaultActivity).apply {
                    text = "|"
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    maxLines = 1
                }, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(8)
                    marginEnd = dp(8)
                })
                addView(MaterialTextView(this@PasswordVaultActivity).apply {
                    text = summary
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(EditorUi.icon(
                this@PasswordVaultActivity,
                if (entry.pinned) R.drawable.ic_baseline_push_pin_24
                else R.drawable.ic_outline_push_pin_24,
                if (entry.pinned) R.string.password_vault_unpin else R.string.password_vault_pin
            ) { setPinned(entry, !entry.pinned) })
            addView(EditorUi.icon(
                this@PasswordVaultActivity,
                R.drawable.ic_baseline_delete_24,
                R.string.password_vault_delete
            ) { confirmDelete(entry) })
        }
        return EditorUi.card(this, row).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { showEditor(entry) }
        }
    }

    private fun showEditor(entry: PasswordEntry?) {
        PasswordEntryDialog.newInstance(entry?.id)
            .show(supportFragmentManager, PasswordEntryDialog.TAG)
    }

    private fun confirmDelete(entry: PasswordEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_vault_delete)
            .setMessage(getString(R.string.password_vault_delete_confirm, entry.alias))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) { repository.delete(entry.id) }
                    if (!deleted) showSaveFailed()
                }
            }
            .show()
    }

    private fun setPinned(entry: PasswordEntry, pinned: Boolean) {
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { repository.setPinned(entry.id, pinned) }
            if (!saved) showSaveFailed()
        }
    }

    /**
     * 清空全部：先二次确认，再（设备支持时）要求生物认证，避免误触或他人直接抹掉整库。
     * 无可用生物识别时按普通确认处理。
     */
    private fun confirmClearAll() {
        if (repository.loadFailed.value) {
            toast(R.string.password_vault_corrupted_message)
            return
        }
        val count = repository.entries.value.size
        if (count == 0) {
            toast(R.string.password_vault_clear_empty)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_vault_clear_all)
            .setMessage(getString(R.string.password_vault_clear_confirm, count))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.password_vault_clear_all) { _, _ ->
                clearAllWithAuthentication()
            }
            .show()
    }

    private fun clearAllWithAuthentication() {
        lifecycleScope.launch {
            if (PasswordBiometricBridge.isAvailable(this@PasswordVaultActivity)) {
                val ok = PasswordBiometricBridge.authenticate(
                    this@PasswordVaultActivity,
                    getString(R.string.password_vault_biometric_title),
                    getString(R.string.password_vault_clear_biometric_subtitle)
                )
                if (!ok) {
                    toast(R.string.password_vault_biometric_cancelled)
                    return@launch
                }
            }
            val cleared = withContext(Dispatchers.IO) { repository.clearAll() }
            if (cleared) {
                toast(R.string.password_vault_clear_success)
            } else {
                showSaveFailed()
            }
        }
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_vault_about)
            .setMessage(R.string.password_vault_about_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showSaveFailed() {
        Toast.makeText(this, R.string.password_vault_save_failed, Toast.LENGTH_SHORT).show()
    }

    // region 导出 / 导入

    /**
     * 导出：本机 Keystore 逐条解密成明文，再用主密码 + PBKDF2 外层 AES-GCM 加密写出。
     * 原 Keystore 密文不可跨设备解密，因此绝不打包原密文。
     */
    private fun runExport(uri: Uri) {
        val entries = repository.entries.value
        if (entries.isEmpty()) {
            toast(R.string.password_vault_export_empty)
            return
        }
        promptMasterPassword(confirm = true) { password ->
            lifecycleScope.launch {
                try {
                    val exportEntries = decryptForExport(entries)
                    // KDF 与加解密开销大，放到后台线程执行。
                    val text = withContext(Dispatchers.Default) {
                        PasswordVaultCodec.encode(exportEntries, password)
                    }
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use {
                            it.write(text.toByteArray(Charsets.UTF_8))
                        } ?: throw IllegalStateException("cannot open export destination")
                    }
                    toast(
                        getString(R.string.password_vault_export_success, exportEntries.size)
                    )
                } catch (e: PasswordCryptoException) {
                    toast(e.messageRes())
                } catch (_: Exception) {
                    toast(R.string.password_vault_io_failed)
                } finally {
                    password.fill('\u0000')
                }
            }
        }
    }

    /**
     * 导入：用主密码解开外层，再在本机 Keystore 生成/使用密钥 A、B 重新加密落盘。
     * 已有条目保留，新条目追加（别名允许重复）。
     */
    private fun runImport(uri: Uri) {
        promptMasterPassword(confirm = false) { password ->
            lifecycleScope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)
                            ?.use { it.readText() }
                    } ?: throw IllegalStateException("cannot open import source")
                    val imported = withContext(Dispatchers.Default) {
                        PasswordVaultCodec.decode(text, password)
                    }
                    if (imported.isEmpty()) {
                        toast(R.string.password_vault_import_empty)
                        return@launch
                    }
                    val count = importEntries(imported)
                    if (count > 0) {
                        toast(getString(R.string.password_vault_import_success, count))
                    } else {
                        showSaveFailed()
                    }
                } catch (_: PasswordVaultCodec.FormatException) {
                    toast(R.string.password_vault_import_invalid)
                } catch (e: PasswordCryptoException) {
                    toast(e.messageRes())
                } catch (_: Exception) {
                    toast(R.string.password_vault_io_failed)
                } finally {
                    password.fill('\u0000')
                }
            }
        }
    }

    private suspend fun decryptForExport(
        entries: List<PasswordEntry>
    ): List<PasswordVaultCodec.ExportEntry> {
        if (entries.any { it.authMode == AuthMode.BIOMETRIC } &&
            withContext(Dispatchers.IO) { repository.biometricAuthenticationNeeded() }
        ) {
            authenticateOrThrow()
        }
        val result = ArrayList<PasswordVaultCodec.ExportEntry>(entries.size)
        for (entry in entries) {
            val bytes = decryptWithRetry(entry)
            val content = try {
                String(bytes, Charsets.UTF_8)
            } finally {
                bytes.fill(0)
            }
            result += PasswordVaultCodec.ExportEntry(
                alias = entry.alias,
                note = entry.note,
                authMode = entry.authMode,
                content = content
            )
        }
        return result
    }

    private suspend fun decryptWithRetry(entry: PasswordEntry): ByteArray {
        return try {
            withContext(Dispatchers.IO) { repository.decryptBytes(entry) }
        } catch (e: PasswordCryptoException) {
            if (e.kind == PasswordCryptoException.Kind.NEEDS_AUTHENTICATION) {
                authenticateOrThrow()
                withContext(Dispatchers.IO) { repository.decryptBytes(entry) }
            } else {
                throw e
            }
        }
    }

    private suspend fun importEntries(
        imported: List<PasswordVaultCodec.ExportEntry>
    ): Int {
        val items = imported.map {
            NewEntry(it.alias, it.note, it.authMode, it.content)
        }
        val needsBiometric = items.any { it.authMode == AuthMode.BIOMETRIC }
        if (needsBiometric) {
            runCatching {
                withContext(Dispatchers.IO) { repository.biometricAuthenticationNeeded() }
            }.getOrNull()?.let { if (it) authenticateOrThrow() }
        }
        return try {
            withContext(Dispatchers.IO) { repository.addAll(items) }
        } catch (e: PasswordCryptoException) {
            if (e.kind == PasswordCryptoException.Kind.NEEDS_AUTHENTICATION) {
                authenticateOrThrow()
                withContext(Dispatchers.IO) { repository.addAll(items) }
            } else {
                throw e
            }
        }
    }

    private suspend fun authenticateOrThrow() {
        val ok = PasswordBiometricBridge.authenticate(
            this,
            getString(R.string.password_vault_biometric_title),
            getString(R.string.password_vault_export_biometric_subtitle)
        )
        if (!ok) {
            throw PasswordCryptoException(PasswordCryptoException.Kind.NEEDS_AUTHENTICATION)
        }
    }

    private fun promptMasterPassword(confirm: Boolean, onConfirm: (CharArray) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val passwordLayout = TextInputLayout(this).apply {
            hint = getString(R.string.password_vault_master_password)
        }
        val passwordField = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        passwordLayout.addView(passwordField, LinearLayout.LayoutParams(-1, -2))
        container.addView(passwordLayout, LinearLayout.LayoutParams(-1, -2))

        var confirmField: TextInputEditText? = null
        if (confirm) {
            val confirmLayout = TextInputLayout(this).apply {
                hint = getString(R.string.password_vault_master_password_confirm)
            }
            confirmField = TextInputEditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            confirmLayout.addView(confirmField, LinearLayout.LayoutParams(-1, -2))
            container.addView(
                confirmLayout,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            )
            container.addView(MaterialTextView(this).apply {
                text = getString(R.string.password_vault_master_password_warning)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(
                if (confirm) R.string.password_vault_export else R.string.password_vault_import
            )
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // 直接从 Editable 逐字符复制，避免产生不可清零的 String 副本。
                val editable = passwordField.text ?: return@setOnClickListener
                if (editable.isEmpty()) {
                    passwordLayout.error = getString(R.string.password_vault_master_password_empty)
                    return@setOnClickListener
                }
                if (confirm && !editable.sameText(confirmField?.text)) {
                    passwordLayout.error =
                        getString(R.string.password_vault_master_password_mismatch)
                    return@setOnClickListener
                }
                passwordLayout.error = null
                dialog.dismiss()
                onConfirm(CharArray(editable.length) { editable[it] })
            }
        }
        dialog.show()
    }

    private fun CharSequence.sameText(other: CharSequence?): Boolean {
        if (other == null || length != other.length) return false
        for (i in indices) {
            if (this[i] != other[i]) return false
        }
        return true
    }

    private fun showCorruptedVaultDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_vault_corrupted_title)
            .setMessage(R.string.password_vault_corrupted_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.password_vault_reload) { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { repository.reload() }
                    if (ok) {
                        toast(R.string.password_vault_reload_success)
                    } else {
                        // 仍是损坏文件，继续提示并保留禁止写入状态。
                        showCorruptedVaultDialog()
                    }
                }
            }
            .show()
    }

    // endregion

    private fun authIcon(mode: AuthMode) = when (mode) {
        AuthMode.NONE -> R.drawable.ic_baseline_article_24
        AuthMode.KEY_ONLY -> R.drawable.ic_baseline_vpn_key_24
        AuthMode.BIOMETRIC -> R.drawable.ic_baseline_fingerprint_24
    }

    private fun authLabel(mode: AuthMode) = when (mode) {
        AuthMode.NONE -> R.string.password_vault_auth_none
        AuthMode.KEY_ONLY -> R.string.password_vault_auth_key_only
        AuthMode.BIOMETRIC -> R.string.password_vault_auth_biometric
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    private fun cardParams() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MENU_ADD = 0x505701
        const val MENU_ABOUT = MENU_ADD + 1
        const val MENU_IMPORT = MENU_ADD + 2
        const val MENU_EXPORT = MENU_ADD + 3
        const val MENU_SORT = MENU_ADD + 4
        const val MENU_SORT_ADDED = MENU_ADD + 5
        const val MENU_SORT_ALIAS = MENU_ADD + 6
        const val MENU_OPTIONS = MENU_ADD + 7
        const val MENU_SHOW_PASSWORD_ON_MODIFIED_TYPE = MENU_ADD + 8
        const val MENU_SHOW_PASSWORD_INCLUDE_ENCRYPT = MENU_ADD + 9
        const val MENU_SHOW_IN_PASSWORD = MENU_ADD + 10
        const val MENU_CLEAR_ALL = MENU_ADD + 11
        const val EXPORT_FILE_NAME = "password-vault.enc"
    }
}

