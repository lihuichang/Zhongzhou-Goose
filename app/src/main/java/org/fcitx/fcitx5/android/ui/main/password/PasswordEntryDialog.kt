/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.password

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.password.AuthMode
import org.fcitx.fcitx5.android.data.password.PasswordCryptoException
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordRepository
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.password.PasswordBiometricBridge
import org.fcitx.fcitx5.android.utils.settingsColor

/**
 * 条目编辑小窗：新建与编辑共用，支持三种认证模式。
 *
 * 加密条目未切换认证模式时不会解密回显；编辑时内容留空表示保留原密文，输入新内容则重新加密。
 * 切换认证模式后可选解密回显，新模式下保存时内容不得为空，切回原模式内容允许为空。
 * 保存「生物认证」条目时，如密钥 B 已超出 60 秒认证窗口，会先弹一次 BiometricPrompt。
 *
 * 安全注意事项：
 * - 内容输入框关闭 autofill / 保存实例，避免明文进入系统 autofill 缓存。
 * - 对话框关闭时清空内容框，缩短明文在 Editable 中的驻留窗口。
 * - 协程内不再使用 requireActivity()/requireContext()，避免 Fragment 已销毁时抛异常导致标志位卡死。
 */
class PasswordEntryDialog : DialogFragment() {

    private val repository by lazy { PasswordRepository.get(requireContext()) }
    private var target: PasswordEntry? = null
    private lateinit var aliasLayout: TextInputLayout
    private lateinit var aliasField: TextInputEditText
    private lateinit var noteField: TextInputEditText
    private lateinit var contentLayout: TextInputLayout
    private lateinit var contentField: TextInputEditText
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeDescription: MaterialTextView

    /** 「修切换认证类型回显密码」开关 */
    private val showPassword = AppPrefs.getInstance().internal.passwordVaultShowOnModifiedTypeFields.getValue()
    /** 「回显密码包含加密类型」开关 */
    private val showEncrypt = AppPrefs.getInstance().internal.passwordVaultShowIncludeEncryptFields.getValue()
    /** 当前已确认的模式（初始为条目模式，切换成功后更新，失败不变）。 */
    private var confirmedMode: AuthMode = AuthMode.NONE
    /** 抑制程序化恢复选中项触发的监听回调。 */
    private var suppressModeCallback = false
    /** 切换处理中，防止并发切换。 */
    private var switching = false

    /** 安全获取宿主 Activity；Fragment 未附加时返回 null。 */
    private val safeActivity: FragmentActivity?
        get() = if (isAdded) activity else null

    /** 安全获取 Context；Fragment 未附加时返回 null。 */
    private val safeContext: Context?
        get() = if (isAdded) context else null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        target = arguments?.getString(ARG_ENTRY_ID)
            ?.let { id -> repository.entries.value.firstOrNull { it.id == id } }
        val entry = target
        confirmedMode = entry?.authMode ?: AuthMode.NONE

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }

        aliasLayout = TextInputLayout(context).apply {
            hint = getString(R.string.password_vault_alias)
            helperText = getString(R.string.password_vault_alias_hint)
        }
        aliasField = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(entry?.alias.orEmpty())
            setSelection(text?.length ?: 0)
        }
        aliasField.doAfterTextChanged { aliasLayout.error = null }
        aliasLayout.addView(aliasField, LinearLayout.LayoutParams(-1, -2))
        container.addView(aliasLayout, LinearLayout.LayoutParams(-1, -2))

        container.addView(TextInputLayout(context).apply {
            hint = getString(R.string.password_vault_note)
            helperText = getString(R.string.password_vault_note_hint)
            noteField = TextInputEditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                setText(entry?.note.orEmpty())
            }
            addView(noteField, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        container.addView(MaterialTextView(context).apply {
            text = getString(R.string.password_vault_auth_mode)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })

        modeGroup = RadioGroup(context).apply { orientation = RadioGroup.VERTICAL }
        addAuthMode(modeGroup, AuthMode.NONE, R.string.password_vault_auth_none, enabled = true)
        addAuthMode(modeGroup, AuthMode.KEY_ONLY, R.string.password_vault_auth_key_only, enabled = true)
        addAuthMode(
            modeGroup,
            AuthMode.BIOMETRIC,
            R.string.password_vault_auth_biometric,
            enabled = PasswordBiometricBridge.isAvailable(context)
        )
        container.addView(modeGroup, LinearLayout.LayoutParams(-1, -2))

        modeDescription = MaterialTextView(context).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setTextColor(settingsColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        container.addView(modeDescription, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        contentLayout = TextInputLayout(context)
        contentField = TextInputEditText(context).apply {
            // 默认多行文本；renderMode 会按认证模式再次调整（NONE 允许 CAP_SENTENCES，
            // 加密模式使用 PASSWORD variation，避免输入法自动大写破坏密文）。
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            // 关闭 autofill / 实例保存，避免明文进入系统缓存。
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        contentField.doAfterTextChanged { contentLayout.error = null }
        contentLayout.addView(contentField, LinearLayout.LayoutParams(-1, -2))
        container.addView(contentLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            val targetMode = modeOf(checkedId)
            handleModeSwitch(targetMode, confirmedMode)
        }
        // 初始化选中项：程序化设置需抑制回调，避免触发切换解密。
        suppressModeCallback = true
        if (modeGroup.checkedRadioButtonId == View.NO_ID) {
            (modeGroup.getChildAt(0) as RadioButton).isChecked = true
        }
        suppressModeCallback = false
        // 初始只渲染：NONE 条目回填明文，加密条目留空。
        if (entry != null && entry.authMode == AuthMode.NONE) {
            contentField.setText(entry.plaintext.orEmpty())
        }
        renderMode(selectedMode())

        return MaterialAlertDialogBuilder(context)
            .setTitle(if (entry == null) R.string.password_vault_add else R.string.password_vault_edit)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.password_vault_save, null)
            .apply { if (entry != null) setNeutralButton(R.string.password_vault_delete, null) }
            .create()
            .apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
                    if (entry != null) {
                        getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { confirmDelete(entry) }
                    }
                }
            }
    }

    /** 对话框关闭时清空内容框，缩短明文驻留窗口（String/Editable 不可擦除，只能缩短窗口）。 */
    override fun onDismiss(dialog: DialogInterface) {
        if (::contentField.isInitialized) {
            contentField.text?.clear()
        }
        super.onDismiss(dialog)
    }

    private fun addAuthMode(group: RadioGroup, mode: AuthMode, label: Int, enabled: Boolean) {
        val checked = target?.authMode?.let { it == mode } ?: (mode == AuthMode.NONE)
        group.addView(RadioButton(requireContext()).apply {
            id = MODE_ID_BASE + mode.ordinal
            tag = mode
            setText(label)
            isEnabled = enabled
            isChecked = checked && enabled
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun modeOf(checkedId: Int): AuthMode = when (checkedId) {
        MODE_ID_BASE + AuthMode.KEY_ONLY.ordinal -> AuthMode.KEY_ONLY
        MODE_ID_BASE + AuthMode.BIOMETRIC.ordinal -> AuthMode.BIOMETRIC
        else -> AuthMode.NONE
    }

    private fun selectedMode(): AuthMode = modeOf(modeGroup.checkedRadioButtonId)

    /**
     * 纯 UI 渲染：只根据模式更新提示、helper 与回填显示，不做解密/指纹。
     * 初始化与切换成功后都调用这里。
     */
    private fun renderMode(mode: AuthMode) {
        contentLayout.error = null
        // 按模式调整 inputType：加密内容禁止输入法自动大写/联想。
        contentField.inputType = when (mode) {
            AuthMode.NONE -> InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES

            AuthMode.KEY_ONLY, AuthMode.BIOMETRIC -> if (showEncrypt) InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES else InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        // 重设 inputType 会重置光标，恢复选中位置。
        contentField.setSelection(contentField.text?.length ?: 0)

        val editingEncrypted = target != null && target?.authMode != AuthMode.NONE
        when (mode) {
            AuthMode.NONE -> {
                modeDescription.setText(R.string.password_vault_auth_none_desc)
                contentLayout.hint = getString(R.string.password_vault_content)
                contentLayout.helperText = if (target == null) getString(R.string.password_vault_content_hint) else getString(R.string.password_vault_content_none_hint)
            }

            AuthMode.KEY_ONLY, AuthMode.BIOMETRIC -> {
                modeDescription.setText(
                    if (mode == AuthMode.KEY_ONLY) {
                        R.string.password_vault_auth_key_only_desc
                    } else {
                        R.string.password_vault_auth_biometric_desc
                    }
                )
                if (mode == AuthMode.BIOMETRIC &&
                    !PasswordBiometricBridge.isAvailable(requireContext())
                ) {
                    modeDescription.append(
                        "\n" + getString(R.string.password_vault_biometric_unavailable)
                    )
                }
                contentLayout.hint = getString(R.string.password_vault_content)
                contentLayout.helperText = getString(
                    if (editingEncrypted && contentField.text.isNullOrEmpty()) {
                        R.string.password_vault_content_hint_encrypted_keep
                    } else {
                        R.string.password_vault_content_hint_encrypted_new
                    }
                )
            }
        }
    }

    /**
     * 用户切换认证模式。
     *
     * 内容区为空且条目为加密条目时，按切换前模式决定解密方式：
     * 从 BIOMETRIC 切出先指纹再解密，从 KEY_ONLY 切出静默解密。
     * 失败 toast 并恢复原选中项，内容区不动；成功回填并更新 [confirmedMode]。
     * NONE 条目明文已在框里，内容区已有明文时也只需更新提示。
     */
    private fun handleModeSwitch(targetMode: AuthMode, previousMode: AuthMode) {
        if (suppressModeCallback) return
        if (targetMode == previousMode) return
        if (switching) {
            restoreMode(previousMode)
            return
        }
        val entry = target
        if (entry == null || entry.authMode == AuthMode.NONE ||
            !contentField.text.isNullOrEmpty()
        ) {
            confirmedMode = targetMode
            renderMode(targetMode)
            return
        }
        switching = true
        lifecycleScope.launch {
            try {
                val activity = safeActivity ?: run {
                    restoreMode(previousMode)
                    return@launch
                }
                val ctx = safeContext ?: run {
                    restoreMode(previousMode)
                    return@launch
                }
                val needsAuth = withContext(Dispatchers.IO) { needsBiometricAuthentication() }
                if (needsAuth && previousMode == AuthMode.BIOMETRIC && entry.authMode == AuthMode.BIOMETRIC) {
                    val ok = PasswordBiometricBridge.authenticate(
                        activity,
                        getString(R.string.password_vault_biometric_title),
                        getString(R.string.password_vault_biometric_subtitle, entry.alias)
                    )
                    if (!ok) {
                        toastOn(ctx, R.string.password_vault_biometric_cancelled)
                        restoreMode(previousMode)
                        return@launch
                    }
                }
                if (showPassword) {
                    // decryptBytes 返回 ByteArray，由这里转为 String（String 不可擦除，只能缩短窗口）。
                    val plaintext = withContext(Dispatchers.IO) {
                        val bytes = repository.decryptBytes(entry)
                        try {
                            String(bytes, Charsets.UTF_8)
                        } finally {
                            bytes.fill(0)
                        }
                    }
                    contentField.setText(plaintext)
                }
                confirmedMode = targetMode
                renderMode(targetMode)
            } catch (e: PasswordCryptoException) {
                safeContext?.let { toastOn(it, e.messageRes()) } ?: run {
                    Toast.makeText(requireContext(), e.messageRes(), Toast.LENGTH_SHORT).show()
                }
                restoreMode(previousMode)
            } catch (_: IllegalStateException) {
                // Fragment 已销毁，静默退出；finally 会复位 switching。
            } catch (_: Exception) {
                safeContext?.let { Toast.makeText(it, R.string.password_vault_save_failed, Toast.LENGTH_SHORT).show() }
                restoreMode(previousMode)
            } finally {
                switching = false
            }
        }
    }

    /** 恢复选中项到 [mode]（抑制回调），内容区保持不动。 */
    private fun restoreMode(mode: AuthMode) {
        suppressModeCallback = true
        modeGroup.check(MODE_ID_BASE + mode.ordinal)
        suppressModeCallback = false
        renderMode(mode)
    }

    private var saving = false

    private fun save() {
        if (saving) return
        val alias = aliasField.text?.toString().orEmpty().trim()
        if (!PasswordEntry.isAliasValid(alias)) {
            aliasLayout.error = getString(R.string.password_vault_alias_invalid)
            return
        }
        val note = noteField.text?.toString().orEmpty().trim()
        val mode = selectedMode()
        val content = contentField.text?.toString().orEmpty()
        val entry = target
        if (entry == null && content.isEmpty()) {
            // 新建条目，内容不能为空。
            contentLayout.error = getString(R.string.password_vault_content_required)
            return
        }
        // 保存期间禁用确认按钮，避免连点产生并发写盘。
        saving = true
        val alert = dialog as? AlertDialog
        alert?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        lifecycleScope.launch {
            try {
                val activity = safeActivity ?: return@launch
                val ctx = safeContext ?: return@launch
                // Keystore 加密与库文件写入都放到后台线程，避免阻塞界面。
                val needsAuth = mode == AuthMode.BIOMETRIC &&
                    withContext(Dispatchers.IO) { needsBiometricAuthentication() }
                if (needsAuth) {
                    val ok = PasswordBiometricBridge.authenticate(
                        activity,
                        getString(R.string.password_vault_biometric_title),
                        getString(R.string.password_vault_biometric_subtitle, alias)
                    )
                    if (!ok) {
                        toastOn(ctx, R.string.password_vault_biometric_cancelled)
                        return@launch
                    }
                }
                val saved = withContext(Dispatchers.IO) {
                    if (entry != null) {
                        repository.update(entry.id, alias, note, mode, content)
                    } else {
                        repository.add(alias, note, mode, content) != null
                    }
                }
                if (saved) {
                    dialog?.dismiss()
                } else {
                    aliasLayout.error = getString(R.string.password_vault_save_failed)
                }
            } catch (e: PasswordCryptoException) {
                safeContext?.let { toastOn(it, e.messageRes()) }
            } catch (_: IllegalStateException) {
                // Fragment 已销毁，静默退出；finally 复位按钮状态。
            } catch (_: Exception) {
                safeContext?.let { Toast.makeText(it, R.string.password_vault_save_failed, Toast.LENGTH_SHORT).show() }
            } finally {
                // 保存失败或取消认证时恢复按钮；成功后对话框已关闭，无需恢复。
                if (alert?.isShowing == true) {
                    saving = false
                    alert.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                }
            }
        }
    }

    private fun needsBiometricAuthentication(): Boolean = try {
        repository.biometricAuthenticationNeeded()
    } catch (_: PasswordCryptoException) {
        // 认证状态未知时交给保存流程报错，避免在这里吞掉密钥失效等错误。
        true
    }

    private fun toast(resId: Int) {
        Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
    }

    private fun toastOn(context: Context, resId: Int) {
        Toast.makeText(context, resId, Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(entry: PasswordEntry) {
        val context = requireContext()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.password_vault_delete)
            .setMessage(getString(R.string.password_vault_delete_confirm, entry.alias))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                // 删除期间禁用保存，避免与保存并发写盘。
                saving = true
                dialog?.let { d ->
                    (d as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
                }
                lifecycleScope.launch {
                    try {
                        val deleted = withContext(Dispatchers.IO) { repository.delete(entry.id) }
                        if (deleted) {
                            dialog?.dismiss()
                        } else {
                            safeContext?.let { ctx ->
                                MaterialAlertDialogBuilder(ctx)
                                    .setMessage(R.string.password_vault_save_failed)
                                    .setPositiveButton(android.R.string.ok, null)
                                    .show()
                            }
                        }
                    } catch (_: IllegalStateException) {
                        // Fragment 已销毁，静默退出。
                    } finally {
                        if (dialog?.isShowing == true) {
                            saving = false
                            (dialog as? AlertDialog)
                                ?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                        }
                    }
                }
            }
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val TAG = "password_entry_dialog"
        private const val ARG_ENTRY_ID = "entry_id"
        private const val MODE_ID_BASE = 0x501100

        fun newInstance(entryId: String?) = PasswordEntryDialog().apply {
            arguments = Bundle().apply {
                if (entryId != null) putString(ARG_ENTRY_ID, entryId)
            }
        }
    }
}

/** 加解密错误对应的用户提示。 */
internal fun PasswordCryptoException.messageRes(): Int = when (kind) {
    PasswordCryptoException.Kind.NEEDS_AUTHENTICATION -> R.string.password_vault_biometric_required
    PasswordCryptoException.Kind.KEY_INVALIDATED -> R.string.password_vault_key_invalidated
    PasswordCryptoException.Kind.CORRUPTED -> R.string.password_vault_cipher_corrupted
    PasswordCryptoException.Kind.UNAVAILABLE -> R.string.password_vault_crypto_unavailable
}
