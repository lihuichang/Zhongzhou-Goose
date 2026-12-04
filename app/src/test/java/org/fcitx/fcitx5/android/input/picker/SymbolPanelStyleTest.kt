/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.picker

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.RecentlyUsed
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.input.popup.PopupActionListener
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import splitties.dimensions.dp

/**
 * 钉住符号面板风格的两个要点：
 *
 * 1. **默认风格是左侧分组栏**——老用户升级后外观不变；这条默认值若被改成
 *    BottomBar，所有人的符号面板会在一夜之间换样，而这在单测里是可见的。
 * 2. **设置改完后 [SymbolPanelUi.refresh] 真的换掉了结构**——面板窗口的视图是
 *    复用缓存的（`InputWindowManager` 为 EssentialWindow 保留 view），只在构造时读一次
 *    偏好就会导致「设置里换了风格，面板纹丝不动」。
 *
 * 断言用分组栏 recycler 的方向来区分两种风格：侧栏是纵向 `LinearLayoutManager`，
 * 底栏是横向；网格 recycler 两者都是 `GridLayoutManager`，不参与判定。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class SymbolPanelStyleTest {

    private fun panel(
        activity: Activity,
        catalog: SymbolCatalogType = SymbolCatalogType.Symbols,
        actions: (KeyAction) -> Unit = {},
        search: (SymbolPanelUi) -> Unit = {}
    ) = SymbolPanelUi(
        ctx = activity,
        theme = ThemeManager.DefaultTheme,
        catalogType = catalog,
        columns = if (catalog == SymbolCatalogType.Kaomoji) 1 else 6,
        textSize = 14f,
        policy = DefaultPickerPolicy(),
        keyActionListener = KeyActionListener { action, _ -> actions(action) },
        popupActionListener = PopupActionListener { },
        onSearchRequested = search
    )

    /**
     * 面板内纵向/横向 `LinearLayoutManager` 的方向。
     *
     * 必须排除 `GridLayoutManager`：它继承自 `LinearLayoutManager`，且 `orientation`
     * 恒为 `VERTICAL`；不排除的话两种风格都会「含有纵向」，断言会恒真。
     */
    private fun linearOrientations(panel: SymbolPanelUi): Set<Int> =
        (panel.root as android.view.ViewGroup).descendants
            .filterIsInstance<RecyclerView>()
            .mapNotNull { it.layoutManager }
            .filterNot { it is GridLayoutManager }
            .mapNotNull { (it as? LinearLayoutManager)?.orientation }
            .toSet()

    private fun grid(panel: SymbolPanelUi): RecyclerView =
        (panel.root as ViewGroup).descendants
            .filterIsInstance<RecyclerView>()
            .single { it.layoutManager is GridLayoutManager }

    private fun gridItemCount(panel: SymbolPanelUi) = grid(panel).adapter!!.itemCount

    private fun layout(panel: SymbolPanelUi, widthDp: Int, heightDp: Int = 260) =
        layout(panel.root, widthDp, heightDp)

    private fun layout(view: View, widthDp: Int, heightDp: Int = 260) {
        val width = view.context.dp(widthDp)
        val height = view.context.dp(heightDp)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }

    private fun assertFirstKeyRow(grid: RecyclerView, expectedColumns: Int) {
        assertEquals(expectedColumns, (grid.layoutManager as GridLayoutManager).spanCount)
        val keys = grid.children.filterIsInstance<TextKeyView>().toList()
        assertTrue("网格应至少有一行可见按键", keys.isNotEmpty())
        assertEquals(expectedColumns, keys.count { it.top == keys.first().top })
        assertTrue("表情和颜文字条目应继承主题键帽样式", keys.all { key ->
            key.def.border == KeyDef.Appearance.Border.Default && key.def.margin
        })
    }

    @Test fun unchangedRefreshDoesNotFilterTheCatalogAgain() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var calls = 0
        var key = 0
        val policy = object : PickerPolicy by DefaultPickerPolicy() {
            override fun filter(raw: String): Boolean { calls++; return true }
            override fun invalidateKey(): Any = key
        }
        val panel = SymbolPanelUi(activity, ThemeManager.DefaultTheme, SymbolCatalogType.Emoji, 6, 14f,
            policy, KeyActionListener { _, _ -> }, PopupActionListener {})
        val first = calls
        assertTrue(first > 1000)
        panel.refresh()
        assertEquals(first, calls)
        key++
        panel.refresh()
        assertEquals(first * 2, calls)
        SymbolCatalogs.invalidate()
        panel.refresh()
        assertEquals(first * 3, calls)
    }

    @Test
    fun defaultStyleIsSidebar() {
        assertEquals(
            SymbolPanelStyle.Sidebar,
            AppPrefs.getInstance().symbols.symbolPanelStyle.getValue()
        )
    }

    @Test
    fun sidebarStylePutsGroupColumnOnTheLeftAndBottomBarStylePutsItAtTheBottom() {
        val pref = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previous = pref.getValue()
        pref.setValue(SymbolPanelStyle.Sidebar)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val panel = panel(controller.get())

            assertTrue(
                "左侧分组栏风格应有一个纵向 LinearLayoutManager",
                linearOrientations(panel).contains(LinearLayoutManager.VERTICAL)
            )
            assertFalse(
                "左侧分组栏风格不应出现横向分组栏",
                linearOrientations(panel).contains(LinearLayoutManager.HORIZONTAL)
            )
            val gridCountBefore = gridItemCount(panel)
            assertTrue("符号面板应至少有一个分组有内容", gridCountBefore > 0)

            // 设置里切到 Gboard 式底栏，面板尚未重建
            pref.setValue(SymbolPanelStyle.BottomBar)
            panel.refresh()

            assertTrue(
                "底栏风格应有一个横向 LinearLayoutManager",
                linearOrientations(panel).contains(LinearLayoutManager.HORIZONTAL)
            )
            assertFalse(
                "底栏风格不应再出现纵向分组栏",
                linearOrientations(panel).contains(LinearLayoutManager.VERTICAL)
            )
            assertEquals(
                "换风格只改呈现，符号数据不该变",
                gridCountBefore,
                gridItemCount(panel)
            )

            pref.setValue(SymbolPanelStyle.Swan)
            panel.refresh()
            layout(panel, 320)
            val groupBar = (panel.root as ViewGroup).descendants.filterIsInstance<RecyclerView>()
                .single { it.layoutManager !is GridLayoutManager }
            val grid = (panel.root as ViewGroup).descendants.filterIsInstance<RecyclerView>()
                .single { it.layoutManager is GridLayoutManager }
            assertEquals(LinearLayoutManager.HORIZONTAL, (groupBar.layoutManager as LinearLayoutManager).orientation)
            assertTrue(grid.top > (groupBar.parent as View).top)
            assertEquals(gridCountBefore, grid.adapter!!.itemCount)

            // 再切回去也要能恢复
            pref.setValue(SymbolPanelStyle.Sidebar)
            panel.refresh()
            assertTrue(
                "切回左侧分组栏后应恢复纵向 LinearLayoutManager",
                linearOrientations(panel).contains(LinearLayoutManager.VERTICAL)
            )
        } finally {
            pref.setValue(previous)
            controller.pause().stop().destroy()
        }
    }

    @Test fun onlyHorizontalGroupBarsRespondToGridSwipes() {
        val pref = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previous = pref.getValue()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val actions = mutableListOf<KeyAction>()
            val panel = panel(activity, actions = { actions.add(it) })
            activity.setContentView(panel.root)

            fun selectedGroup(): Int {
                layout(panel, 360)
                val tabs = (panel.root as ViewGroup).descendants.filterIsInstance<RecyclerView>()
                    .single { it.layoutManager !is GridLayoutManager }
                return tabs.getChildAdapterPosition(tabs.children.single { it.isSelected })
            }

            fun swipe(left: Boolean, finish: Int = MotionEvent.ACTION_UP) {
                val grid = grid(panel)
                val center = grid.width / 2f
                val distance = activity.dp(96).toFloat() * if (left) -1 else 1
                val startX = center - distance / 2
                val endX = center + distance / 2
                val y = grid.getChildAt(0).height / 2f
                val downTime = SystemClock.uptimeMillis()
                val events = listOf(MotionEvent.ACTION_DOWN to startX, MotionEvent.ACTION_MOVE to endX, finish to endX)
                events.forEachIndexed { index, (action, x) ->
                    val event = MotionEvent.obtain(downTime, downTime + index * 16L, action, x, y, 0)
                    try {
                        grid.dispatchTouchEvent(event)
                    } finally {
                        event.recycle()
                    }
                }
            }

            for (style in listOf(SymbolPanelStyle.BottomBar, SymbolPanelStyle.Swan, SymbolPanelStyle.Sidebar)) {
                pref.setValue(style)
                panel.refresh()
                assertEquals(0, selectedGroup())
                swipe(left = false)
                assertEquals(0, selectedGroup())
                swipe(left = true, finish = MotionEvent.ACTION_CANCEL)
                assertEquals(0, selectedGroup())
                swipe(left = true)
                assertEquals(if (style == SymbolPanelStyle.Sidebar) 0 else 1, selectedGroup())
                swipe(left = false)
                assertEquals(0, selectedGroup())
            }
            assertTrue("Dragging across the grid must not insert a symbol", actions.isEmpty())
        } finally {
            pref.setValue(previous)
            controller.pause().stop().destroy()
        }
    }

    @Test fun swanEmojiHasRecentTabSearchAndAnAdaptiveGrid() {
        val preference = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previous = preference.getValue()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            preference.setValue(SymbolPanelStyle.Swan)
            val actions = mutableListOf<KeyAction>()
            var searchPanel: SymbolPanelUi? = null
            val activity = controller.get()
            val recent = RecentlyUsed(SymbolCatalogType.Emoji.recentKey, 60)
            SymbolCatalogs.get(SymbolCatalogType.Emoji).groups.first().symbols.take(20).forEach(recent::insert)
            val panel = panel(activity, SymbolCatalogType.Emoji, { actions.add(it) }) { searchPanel = it }
            activity.setContentView(panel.root)
            layout(panel, 320)
            val root = panel.root as ViewGroup
            val grid = grid(panel)
            val columns = grid.layoutManager as GridLayoutManager
            assertFirstKeyRow(grid, 8)
            assertEquals(columns.spanCount, columns.spanSizeLookup.getSpanSize(0))
            val tab = root.descendants.filterIsInstance<RecyclerView>().single { it !== grid }.getChildAt(0) as TextView
            assertEquals("🕘", tab.text.toString())
            assertEquals(activity.getString(R.string.symbol_panel_recent), tab.contentDescription)
            assertTrue(tab.background is SymbolPanelUi.NoBackgroundPaddingDrawable)

            val current = root.descendants.filterIsInstance<KeyView>()
                .single { it.contentDescription == activity.getString(R.string.symbol_panel_emoji) }
            assertTrue(current.isSelected)
            assertEquals(KeyDef.Appearance.Variant.Accent, current.def.variant)
            current.performClick()
            assertTrue(actions.isEmpty())
            val switch = root.descendants.filterIsInstance<KeyView>()
                .single { it.contentDescription == activity.getString(R.string.symbol_panel_kaomoji) }
            switch.performClick()
            assertEquals(listOf(KeyAction.PickerSwitchAction(PickerWindow.Key.Kaomoji)), actions)
            val searchButton = root.descendants.filterIsInstance<TextView>()
                .single { it.contentDescription == activity.getString(R.string.symbol_panel_search_emoji) }
            assertTrue(searchButton.background is SymbolPanelUi.NoBackgroundPaddingDrawable)
            searchButton.performClick()
            assertSame(panel, searchPanel)

            layout(panel, 540)
            assertFirstKeyRow(grid, 14)
            assertEquals(searchButton.contentDescription, searchButton.text.toString())
            layout(panel, 180, 100)
            assertFirstKeyRow(grid, 4)
            assertTrue(grid.height >= activity.dp(44))
            assertTrue(searchButton.width >= activity.dp(32))
            assertEquals(activity.getString(R.string.symbol_panel_search_emoji), searchButton.contentDescription)
            assertTrue(searchButton.text.isEmpty())
            assertTrue(searchButton.compoundDrawablesRelative.first() != null)
            searchButton.performClick()
            assertSame(panel, searchPanel)
        } finally {
            preference.setValue(previous)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun swanPanelsShareTheCompactFooterAndSwitchToEachOther() {
        val preference = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previous = preference.getValue()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            preference.setValue(SymbolPanelStyle.Swan)
            val categories = listOf(
                Triple(SymbolCatalogType.Emoji, PickerWindow.Key.Emoji, R.string.symbol_panel_emoji),
                Triple(SymbolCatalogType.Kaomoji, PickerWindow.Key.Kaomoji, R.string.symbol_panel_kaomoji),
                Triple(SymbolCatalogType.Symbols, PickerWindow.Key.Symbol, R.string.symbol_panel_symbols)
            )
            val descriptions = listOf(R.string.back_to_keyboard) + categories.map { it.third } + R.string.backspace
            for ((catalog, _, _) in categories) {
                val actions = mutableListOf<KeyAction>()
                val panel = panel(activity, catalog, { actions.add(it) })
                activity.setContentView(panel.root)
                layout(panel, 360)
                val grid = grid(panel)
                val container = grid.parent as ViewGroup
                val footer = container.getChildAt(container.childCount - 1) as ViewGroup
                val keys = footer.descendants.filterIsInstance<KeyView>().toList()
                assertEquals(grid.bottom, footer.top)
                assertEquals(activity.dp(44), footer.height)
                assertEquals(descriptions.map(activity::getString), keys.map { it.contentDescription })
                assertEquals("keys.symbols", keys[3].themedIconSlot)

                val categoryKeys = keys.subList(1, 4)
                categoryKeys.zip(categories).forEach { (key, category) ->
                    assertEquals(category.first == catalog, key.isSelected)
                    key.performClick()
                }
                assertEquals(categories.filter { it.first != catalog }.map {
                    KeyAction.PickerSwitchAction(it.second)
                }, actions)

                keys.first().performClick()
                assertEquals(KeyAction.LayoutSwitchAction(TextKeyboard.Name), actions.last())
                keys.last().performClick()
                assertTrue(actions.last() is KeyAction.SymAction)

                val search = footer.descendants.filterIsInstance<TextView>().any {
                    it.contentDescription == activity.getString(catalog.searchHint)
                }
                assertEquals(catalog != SymbolCatalogType.Symbols, search)
            }
        } finally {
            preference.setValue(previous)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun swanKaomojiMixesRowSizesInCatalogOrderAndReflowsAtTheMeasuredWidth() {
        val prefs = AppPrefs.getInstance().symbols
        val previousStyle = prefs.symbolPanelStyle.getValue()
        val previousCatalog = prefs.symbolCatalogKaomoji.getValue()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val file = checkNotNull(UserConfigFiles.symbolCatalogFile("kaomoji", "adaptive-columns-test.json"))
        try {
            val short = listOf(":-)", "^_^", "uwu")
            val medium = listOf("W".repeat(11), "W".repeat(11) + "!")
            val long = listOf("W".repeat(32))
            val mixed = short + medium + long
            file.parentFile!!.mkdirs()
            file.writeText("""
                {"groups": [
                  {"names": {"zh-CN": "混排"}, "symbols": [${mixed.joinToString { "\"$it\"" }}]},
                  {"names": {"zh-CN": "短句"}, "symbols": [${short.joinToString { "\"$it\"" }}]}
                ]}
            """.trimIndent())
            prefs.symbolPanelStyle.setValue(SymbolPanelStyle.Swan)
            prefs.symbolCatalogKaomoji.setValue(file.name)
            SymbolCatalogs.invalidate()
            val activity = controller.get()
            val panel = panel(activity, SymbolCatalogType.Kaomoji)
            activity.setContentView(panel.root)
            layout(panel, 360)
            val grid = grid(panel)
            val tabs = (panel.root as ViewGroup).descendants.filterIsInstance<RecyclerView>().single { it !== grid }

            fun select(name: String) {
                tabs.children.filterIsInstance<TextView>().single { it.text == name }.performClick()
                layout(panel, 360)
            }

            fun rows(view: RecyclerView): List<List<String>> = view.children
                .filterIsInstance<TextKeyView>().groupBy { it.top }.values.map { row ->
                    assertEquals(view.width, row.sumOf { it.width })
                    row.map { it.mainText.text.toString() }
                }

            select("混排")
            val expected = listOf(short, medium, long)
            assertEquals(expected, rows(grid))
            layout(panel, 180)
            assertEquals(listOf(short, listOf(medium[0]), listOf(medium[1]), long), rows(grid))
            layout(panel, 360)
            assertEquals(expected, rows(grid))
            select("短句")
            assertEquals(listOf(short), rows(grid))

            val results = panel.createSearchResults { }
            activity.setContentView(results.view)
            results.render(mixed)
            layout(results.view, 360)
            assertEquals(expected, rows(results.view))
            results.render(medium + long)
            layout(results.view, 360)
            assertEquals(listOf(medium, long), rows(results.view))
        } finally {
            prefs.symbolCatalogKaomoji.setValue(previousCatalog)
            prefs.symbolPanelStyle.setValue(previousStyle)
            SymbolCatalogs.invalidate()
            file.delete()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [23])
    fun swanKaomojiMeasuresTextOnTheMinimumSdk() {
        val style = AppPrefs.getInstance().symbols.symbolPanelStyle
        val previousStyle = style.getValue()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            style.setValue(SymbolPanelStyle.Swan)
            val activity = controller.get()
            val panel = panel(activity, SymbolCatalogType.Kaomoji)
            activity.setContentView(panel.root)
            layout(panel, 360)
            val firstGroup = SymbolCatalogs.get(SymbolCatalogType.Kaomoji).groups.first().name
            (panel.root as ViewGroup).descendants.filterIsInstance<TextView>()
                .first { it.contentDescription == firstGroup }.performClick()
            layout(panel, 360)
            assertTrue(grid(panel).children.any { it is TextKeyView })
        } finally {
            style.setValue(previousStyle)
            controller.pause().stop().destroy()
        }
    }
}
