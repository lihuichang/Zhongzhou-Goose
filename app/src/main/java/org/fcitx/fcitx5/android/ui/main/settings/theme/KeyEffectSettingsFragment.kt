/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.graphics.Color
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import java.util.Locale

/**
 * 「按键特效」页：按键反馈（水波纹 + 柔性反馈）与打字特效。
 *
 * 分组沿用上游主题设置的结构，页面本身仍走本仓库的 ManagedPreference 渲染管线：
 * 基础平铺的行先被清空，再按分组重新挂载，避免出现重复的 key。
 */
class KeyEffectSettingsFragment : ManagedPreferenceFragment(ThemeManager.prefs) {

    private val prefs = ThemeManager.prefs
    private var effectColorDialog: AlertDialog? = null

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val context = screen.context
        val rows = prefs.managedPreferencesUi.associateBy { it.key }
        val allowed = prefs.effectPagePrefNames
        while (screen.preferenceCount > 0) {
            screen.removePreference(screen.getPreference(0))
        }

        fun addCategory(title: Int, keys: List<String>) {
            val category = PreferenceCategory(context).apply {
                setTitle(title)
                isIconSpaceReserved = false
                isSingleLineTitle = false
            }
            screen.addPreference(category)
            keys.filter { it in allowed }.forEach { key ->
                rows[key]?.let { ui ->
                    category.addPreference(ui.createUi(context).apply { isEnabled = ui.isEnabled() })
                }
            }
        }

        addCategory(
            R.string.keyboard_category_feedback,
            listOf(
                prefs.keyRippleMode.key,
                prefs.keyJellyEnabled.key,
                prefs.keyJellyScale.key,
                prefs.keyJellyDuration.key,
                prefs.keyJellyTilt.key,
                prefs.keyJellyBgSquash.key,
            ),
        )
        addCategory(
            R.string.theme_style_typing_effects,
            listOf(
                prefs.keyEffectEnabled.key,
                prefs.keyEffectStyle.key,
                prefs.keyEffectSpeed.key,
                prefs.keyEffectDensity.key,
                prefs.keyEffectCustomColorEnabled.key,
                prefs.keyEffectCustomColor.key,
            ),
        )

        screen.findPreference<Preference>(prefs.keyEffectCustomColor.key)?.let { row ->
            refreshEffectColor(row)
            row.setOnPreferenceClickListener {
                showEffectColorPicker(row)
                true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        findPreference<Preference>(prefs.keyEffectCustomColor.key)?.let(::refreshEffectColor)
    }

    override fun onDestroyView() {
        effectColorDialog?.dismiss()
        effectColorDialog = null
        super.onDestroyView()
    }

    private fun refreshEffectColor(preference: Preference) {
        val stored = prefs.keyEffectCustomColor.getValue().trim()
        val selected = parseEffectColor(stored)
        preference.summary = when {
            stored.isEmpty() -> getString(R.string.key_effect_color_random)
            selected != null -> formatEffectColor(selected)
            else -> getString(R.string.key_effect_color_theme)
        }
    }

    private fun showEffectColorPicker(preference: Preference) {
        val builder = MaterialAlertDialogBuilder(preference.context)
        val savedColor = parseEffectColor(prefs.keyEffectCustomColor.getValue().trim())
        val picker = EffectColorPickerView(
            builder.context,
            savedColor ?: ThemeManager.activeTheme.accentKeyBackgroundColor,
        )
        fun saveColor(value: String) {
            prefs.keyEffectCustomColor.setValue(value)
            refreshEffectColor(preference)
        }
        effectColorDialog = builder
            .setTitle(R.string.key_effect_custom_color)
            .setView(ScrollView(builder.context).apply { addView(picker) })
            .setNeutralButton(R.string.key_effect_color_random) { _, _ -> saveColor("") }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ -> saveColor(formatEffectColor(picker.color)) }
            .setOnDismissListener { effectColorDialog = null }
            .show()
    }

    private fun parseEffectColor(value: String): Int? {
        if (value.isEmpty()) return null
        return try {
            Color.parseColor(value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun formatEffectColor(color: Int) = String.format(Locale.ROOT, "#%08X", color)
}
