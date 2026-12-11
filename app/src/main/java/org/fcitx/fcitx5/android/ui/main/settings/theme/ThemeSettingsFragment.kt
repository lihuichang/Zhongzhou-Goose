/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.theme.ThemeManager

class ThemeSettingsFragment : ManagedPreferenceFragment(ThemeManager.prefs) {

    private val followSystemDayNightTheme = ThemeManager.prefs.followSystemDayNightTheme

    private lateinit var switchPreference: SwitchPreferenceCompat

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        switchPreference = findPreference(followSystemDayNightTheme.key)!!
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val prefs = ThemeManager.prefs
        val effectKeys = prefs.effectPagePrefNames
        val rows = prefs.managedPreferencesUi.associateBy { it.key }
        // 「按键水波纹」「柔性反馈」「打字特效」已移到「按键特效」页，这里只保留键盘样式项。
        val pending = rows.filterKeys { it !in effectKeys }.toMutableMap()
        val context = screen.context

        // 基础渲染是平铺的，先清空再按分组重排。
        while (screen.preferenceCount > 0) {
            screen.removePreference(screen.getPreference(0))
        }
        // 「对所有键盘主题生效」的说明行放在最顶部：PreferenceScreen 采用插入顺序排序，
        // 必须作为第一项加入，设置 order 不生效。
        screen.addPreference(Preference(context).apply {
            key = "theme_global_settings_scope"
            isSelectable = false
            isIconSpaceReserved = false
            setSummary(R.string.theme_global_settings_summary)
        })

        fun addCategory(title: Int, keys: List<String>) {
            val visible = keys.filter { it in pending }
            if (visible.isEmpty()) return
            val category = PreferenceCategory(context).apply {
                setTitle(title)
                isIconSpaceReserved = false
                isSingleLineTitle = false
            }
            screen.addPreference(category)
            visible.forEach { key ->
                val ui = pending.remove(key) ?: return@forEach
                category.addPreference(ui.createUi(context).apply { isEnabled = ui.isEnabled() })
            }
        }

        addCategory(
            R.string.theme_style_skin_appearance,
            listOf(followSystemDayNightTheme.key, prefs.lightModeTheme.key, prefs.darkModeTheme.key),
        )
        addCategory(
            R.string.theme_style_key_shapes,
            listOf(
                prefs.keyBorder.key, prefs.keyBorderStroke.key, prefs.specialKeyOvalShape.key,
                prefs.keyRadius.key, prefs.keyHorizontalMargin.key, prefs.keyVerticalMargin.key,
            ),
        )
        addCategory(
            R.string.theme_style_key_labels,
            listOf(
                prefs.showKeyAltLabels.key, prefs.punctuationPosition.key,
                prefs.moveMainTextForAltLabel.key, prefs.altLabelOnSide.key,
                prefs.altLabelSide.key, prefs.wideKeyFaceIcons.key,
            ),
        )
        addCategory(
            R.string.theme_style_candidate_area,
            listOf(
                prefs.toolbarRadius.key, prefs.preeditRadius.key, prefs.auxBarRadius.key,
                prefs.candidateBarHighlightRadius.key, prefs.candidateBarHighlightInset.key,
            ),
        )
        addCategory(
            R.string.theme_style_panels,
            listOf(
                prefs.textEditingButtonRadius.key, prefs.clipboardEntryRadius.key,
                prefs.navbarBackground.key,
            ),
        )

        // 以后新增但未归类的项仍按注册顺序追加，避免静默不出现在页面上。
        pending.values.forEach { ui ->
            screen.addPreference(ui.createUi(context).apply { isEnabled = ui.isEnabled() })
        }
    }

    override fun onResume() {
        super.onResume()
        switchPreference.isChecked = followSystemDayNightTheme.getValue()
    }
}
