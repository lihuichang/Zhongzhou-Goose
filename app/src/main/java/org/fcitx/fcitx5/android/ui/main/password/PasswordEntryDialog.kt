/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.password

import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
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
import org.fcitx.fcitx5.android.input.password.PasswordBiometricBridge
import org.fcitx.fcitx5.android.utils.settingsColor

/**
 * 条目编辑小窗：新建与编辑共用，支持三种认证模式。
 *
 * 加密条目不会解密回显；编辑时内容留空表示保留原密文，输入新内容则重新加密。
 * 保存「生物认证」条目时，如密钥 B 已超出 60 秒认证窗口，会先弹一次 BiometricPrompt。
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

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        target = arguments?.getString(ARG_ENTRY_ID)
            ?.let { id -> repository.entries.value.firstOrNull { it.id == id } }
        val entry = target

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
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
        }
        contentLayout.addView(contentField, LinearLayout.LayoutParams(-1, -2))
        container.addView(contentLayout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        modeGroup.setOnCheckedChangeListener { _, _ -> applyMode(selectedMode()) }
        if (modeGroup.checkedRadioButtonId == View.NO_ID) {
            (modeGroup.getChildAt(0) as RadioButton).isChecked = true
        }
        applyMode(selectedMode())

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

    private fun addAuthMode(group: RadioGroup, mode: AuthMode, label: Int, enabled: Boolean) {
        val checked = target?.authMode?.let { it == mode } ?: (mode == AuthMode.NONE)
        group.addView(RadioButton(requireContext()).apply {
            id = MODE_ID_BASE + mode.ordinal
            setText(label)
            isEnabled = enabled
            isChecked = checked && enabled
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun selectedMode(): AuthMode = when (modeGroup.checkedRadioButtonId) {
        MODE_ID_BASE + AuthMode.KEY_ONLY.ordinal -> AuthMode.KEY_ONLY
        MODE_ID_BASE + AuthMode.BIOMETRIC.ordinal -> AuthMode.BIOMETRIC
        else -> AuthMode.NONE
    }

    /**
     * 根据认证模式切换内容输入区的提示。
     *
     * 加密条目不解密回显：编辑时留空 = 保留原密文；输入新内容 = 重新加密。
     */
    private fun applyMode(mode: AuthMode) {
        contentLayout.error = null
        val editingEncrypted = target != null && target?.authMode != AuthMode.NONE
        when (mode) {
            AuthMode.NONE -> {
                modeDescription.setText(R.string.password_vault_auth_none_desc)
                contentLayout.hint = getString(R.string.password_vault_content)
                contentLayout.helperText = getString(R.string.password_vault_content_hint)
                if (contentField.text.isNullOrEmpty() && target?.authMode == AuthMode.NONE) {
                    contentField.setText(target?.plaintext.orEmpty())
                }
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
                    if (editingEncrypted) {
                        R.string.password_vault_content_hint_encrypted_keep
                    } else {
                        R.string.password_vault_content_hint_encrypted_new
                    }
                )
            }
        }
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
            // 新建条目（含加密条目）内容不能为空。
            contentLayout.error = getString(R.string.password_vault_content_required)
            return
        }
        if (mode == AuthMode.NONE && content.isEmpty()) {
            // 不加密条目直接展示/上屏明文，内容不能为空。
            contentLayout.error = getString(R.string.password_vault_content_required)
            return
        }
        if (entry != null && entry.authMode != mode && content.isEmpty()) {
            // 切换认证模式时必须重新输入内容：加密条目不能解密回显，留空会静默清空原内容。
            contentLayout.error = getString(R.string.password_vault_content_required_for_mode)
            return
        }
        // 保存期间禁用确认按钮，避免连点产生并发写盘。
        saving = true
        val alert = dialog as? AlertDialog
        alert?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        lifecycleScope.launch {
            try {
                // Keystore 加密与库文件写入都放到后台线程，避免阻塞界面。
                val needsAuth = mode == AuthMode.BIOMETRIC &&
                    withContext(Dispatchers.IO) { needsBiometricAuthentication() }
                if (needsAuth) {
                    val activity = requireActivity()
                    val ok = PasswordBiometricBridge.authenticate(
                        activity,
                        getString(R.string.password_vault_biometric_title),
                        getString(R.string.password_vault_biometric_subtitle, alias)
                    )
                    if (!ok) {
                        toast(R.string.password_vault_biometric_cancelled)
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
                toast(e.messageRes())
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

    private fun confirmDelete(entry: PasswordEntry) {
        val context = requireContext()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.password_vault_delete)
            .setMessage(getString(R.string.password_vault_delete_confirm, entry.alias))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) { repository.delete(entry.id) }
                    if (deleted) {
                        dialog?.dismiss()
                    } else {
                        MaterialAlertDialogBuilder(context)
                            .setMessage(R.string.password_vault_save_failed)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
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
