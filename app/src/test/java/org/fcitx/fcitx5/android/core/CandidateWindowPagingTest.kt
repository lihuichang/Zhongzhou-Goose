/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import org.fcitx.directrime.Snapshot
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * 翻页键拦截：前端接管 `, . [ ] - =` 与 PageUp/PageDown，按键不再交给 rime。
 *
 * 边界语义（a0a7903e）：首屏上翻交回 rime 走方案默认绑定；末屏下翻前端吞掉，
 * 避免 rime 从末页滚回第一页造成循环。
 *
 * 覆盖：翻页键被消费、窗口按可见格数前进/后退、首屏上翻交回 rime、末屏下翻被吞、普通按键重置窗口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class,
    shadows = [EditorApplicationShadow::class, NativeTestShadow::class])
class CandidateWindowPagingTest {

    private lateinit var backend: DirectRimeBackend
    private lateinit var owner: ExecutorCoroutineDispatcher
    private lateinit var native: PagedNative
    private var generation = 0L

    @Before fun prepare() {
        backend = DirectRimeBackend(RuntimeEnvironment.getApplication())
        owner = ReflectionHelpers.getField(backend, "owner")
        ReflectionHelpers.setField(backend, "started", true)
        ReflectionHelpers.setField(backend, "schemas", listOf("fixture" to "Fixture"))
        generation = backend.invalidateInputSession()
        backend.prepareInputSession(generation, "editor", CapabilityFlags.DefaultFlags, true)
        ReflectionHelpers.getField<InputKeyGate>(backend, "keyGate").apply {
            running()
            resolve(generation, true)
        }
        native = PagedNative(generation, total = 11, pageSize = 6)
        NativeTestShadow.delegate = native
    }

    @After fun close() {
        ReflectionHelpers.setField(backend, "started", false)
        ReflectionHelpers.getField<kotlinx.coroutines.CoroutineScope>(backend, "engineScope").cancel()
        backend.lifeCycleScope.cancel()
        val events = ReflectionHelpers.getField<InputEventQueue>(backend, "events")
        ReflectionHelpers.getField<Channel<Unit>>(events, "available").cancel()
        owner.close()
    }

    @Test fun pageKeysMoveTheWindowWithoutReachingRime() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        assertEquals(listOf(0, 1, 2, 3, 4), publishedIndexes())

        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("翻页键不再交给 rime", emptyList<Int>(), native.keys)
        assertEquals("向前一窗", listOf(5, 6, 7, 8, 9), publishedIndexes())
        assertTrue(native.fetches.contains(5 to 6))

        backend.sendKey(KEY_PERIOD, 0u, 0, true, 0)
        assertEquals("抬键也不交给 rime", emptyList<Int>(), native.keys)

        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("向后一窗", listOf(0, 1, 2, 3, 4), publishedIndexes())
        assertEquals(emptyList<Int>(), native.keys)
    }

    @Test fun firstWindowPageUpFallsBackToRime() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        native.keys.clear()
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("没有上一页时交回 rime", listOf(KEY_COMMA), native.keys)
        assertEquals(listOf(0, 1, 2, 3, 4), publishedIndexes())
    }

    @Test fun pageDownAtTheEndIsSwallowedByFrontend() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("第一页", listOf(5, 6, 7, 8, 9), publishedIndexes())
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(10), publishedIndexes())

        // 末窗再按“下一页”：前端翻不动，吞掉按键不交回 rime，
        // 避免 rime 从末页滚回第一页造成循环（见 a0a7903e）。
        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("没有下一页时前端吞掉按键", emptyList<Int>(), native.keys)
        assertEquals(listOf(10), publishedIndexes())
    }

    @Test fun clippedTailOfTheLastWindowStaysPageable() = runBlocking {
        // 只有两个候选，一窗按容量取到 2 个，但第一行只放得下 1 个：
        // 剩下的候选被换行裁掉，仍必须能翻过去，不能当成“没有下一页”。
        native = PagedNative(generation, total = 2, pageSize = 2)
        NativeTestShadow.delegate = native
        backend.setCandidateWindowSlots(6)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        assertEquals(listOf(0, 1), publishedIndexes())

        backend.reportCandidateWindowDisplayed(1)
        assertTrue("第一行放不下窗尾候选时仍应有下一页", publishedHasNext())

        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("翻到被裁掉的窗尾候选", listOf(1), publishedIndexes())
        assertFalse("末窗没有下一页", publishedHasNext())
    }

    @Test fun floatingNextArrowPagesClippedTail() = runBlocking {
        // 浮层候选窗的「下一页」箭头走 offsetCandidatePage，也必须落在同一个窗口状态机上。
        native = PagedNative(generation, total = 2, pageSize = 2)
        NativeTestShadow.delegate = native
        backend.setCandidateWindowSlots(6)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.reportCandidateWindowDisplayed(1)
        assertTrue(publishedHasNext())

        backend.offsetCandidatePage(1)
        assertEquals("箭头翻到被裁掉的窗尾候选", listOf(1), publishedIndexes())
        assertFalse(publishedHasNext())
    }

    @Test fun boundaryPageTurnSyncsRimePageIntoWindow() = runBlocking {
        // 列表 total=7，pageSize=4，slots=3。
        // 窗口序列：[0,1,2] → [3,4,5] → [6]（末窗）。
        // 末窗再按“下一页”：前端翻不动，交回 rime，rime 从 page=0 翻到 page=1（候选 4,5,6）。
        // 修复前 rime 翻页后 pageItems 不更新，窗口还停在 offset=6；
        // 后续翻页/选中与 rime 当前页（单字页）脱节，表现为“从单字候选开始重复”。
        native = PagedNative(generation, total = 7, pageSize = 4)
        NativeTestShadow.delegate = native
        backend.setCandidateWindowSlots(3)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        assertEquals(listOf(0, 1, 2), publishedIndexes())

        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("offset=3", listOf(3, 4, 5), publishedIndexes())
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("offset=6 末窗", listOf(6), publishedIndexes())

        // 末窗再按“下一页”：前端翻不动，吞掉按键不交回 rime，
        // 避免 rime 从末页滚回第一页造成循环（见 a0a7903e）。
        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("末窗翻不动，前端吞掉按键", emptyList<Int>(), native.keys)
        assertEquals("窗口仍停在 offset=6", listOf(6), publishedIndexes())

        // 按“上一页”：前端窗口 offset=6→3。
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("offset=3", listOf(3, 4, 5), publishedIndexes())

        // 继续按“上一页”：offset=3→0。
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("offset=0 第一窗", listOf(0, 1, 2), publishedIndexes())

        // offset=0 再按“上一页”：首屏上翻交回 rime（a0a7903e 新语义）。
        native.keys.clear()
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("offset=0 已无更早窗口，交回 rime", listOf(KEY_COMMA), native.keys)
        assertEquals("窗口保持 offset=0", listOf(0, 1, 2), publishedIndexes())

        // 再按“下一页”：从 offset=0 正常前进，不再循环回第一窗。
        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("翻页键仍由前端接管", emptyList<Int>(), native.keys)
        assertEquals("从 offset=0 前进到 offset=3", listOf(3, 4, 5), publishedIndexes())
    }

    @Test fun windowHighlightFollowsPaging() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        assertEquals("第一窗高亮为 0", 0, publishedCursorIndex())

        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        // 翻到第二窗（offset=5）后，首选（高亮）跟随到新窗第一个候选，窗内槽位 0，
        // 不再停留在全局第一页的第一个候选。
        assertEquals("翻页后首选跟随到新窗第一个候选", 0, publishedCursorIndex())

        // 继续翻到第三窗（offset=10）：首选再次跟随到窗内槽位 0。
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("继续翻页后首选仍跟随到新窗第一个候选", 0, publishedCursorIndex())

        // 回翻到第二窗（offset=5）：首选跟随到窗内槽位 0。
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("回翻后首选跟随到窗内槽位 0", 0, publishedCursorIndex())
    }

    @Test fun spaceCommitsCurrentWindowHighlightNotFirstWindow() = runBlocking {
        // 组字后翻到第二窗（offset=5），高亮在窗内槽位 0 = 全局 5。
        // 空格上屏应选中全局 5（当前窗第一个），而不是全局 0（首窗第一个）。
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(5, 6, 7, 8, 9), publishedIndexes())

        // 按空格上屏。
        backend.sendKey(KEY_SPACE, 0u, 0, false, 0)
        backend.sendKey(KEY_SPACE, 0u, 0, true, 0)

        assertEquals("空格应被前端接管（不进 rime）", emptyList<Int>(), native.keys.filter { it == KEY_SPACE })
        val selectAction = native.actions.lastOrNull { it.first == 11 }
        assertEquals("空格应选中当前窗高亮的全局下标 5", 5, selectAction?.second)
    }

    @Test fun digitKeySelectsTheNumberedCandidateOfTheCurrentWindow() = runBlocking {
        // 翻到第二窗（offset=5）后，数字键必须选中当前窗里同号候选（全局 6），
        // 而不是交给 rime 用页内下标选中首窗的 2 号候选。
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(5, 6, 7, 8, 9), publishedIndexes())

        native.keys.clear()
        native.actions.clear()
        backend.sendKey('2'.code, 0u, 0, false, 0)
        assertEquals("数字键由前端接管，不再交给 rime", emptyList<Int>(), native.keys)
        assertEquals("选中当前窗第 2 个候选（全局 6）", 6, native.actions.lastOrNull { it.first == 11 }?.second)

        backend.sendKey('2'.code, 0u, 0, true, 0)
        assertEquals("抬键也不交给 rime", emptyList<Int>(), native.keys)
    }

    @Test fun digitKeyMatchesTheEngineLabelOfTheSlicedWindow() = runBlocking {
        // 第二窗完整落在 rime 当前页内时按快照切片，标签沿用 rime 页内标签（4、5、6），
        // 数字键要按显示的角标选中：按 5 = 全局 4，而不是窗内第 5 个槽位。
        backend.setCandidateWindowSlots(3)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(3, 4, 5), publishedIndexes())

        native.keys.clear()
        native.actions.clear()
        backend.sendKey('5'.code, 0u, 0, false, 0)
        assertEquals("数字键由前端接管", emptyList<Int>(), native.keys)
        assertEquals("按角标 5 选中全局 4", 4, native.actions.lastOrNull { it.first == 11 }?.second)
    }

    @Test fun digitKeyAtTheFirstWindowStillReachesRime() = runBlocking {
        // 首窗里 rime 页内下标与前端窗口一致，数字键照旧交给 rime。
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        native.keys.clear()
        backend.sendKey('2'.code, 0u, 0, false, 0)
        assertEquals(listOf('2'.code), native.keys)
    }

    @Test fun nextWindowOffsetFollowsReportedDisplayedCount() = runBlocking {
        // 容量 6，但前端布局实测本窗只放下 4 个（长词）。下一窗起点应按 4 推进，
        // 而不是按容量 6（否则候选 4、5 被跳过）。
        backend.setCandidateWindowSlots(6)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        // 回填实际显示数 4。
        backend.reportCandidateWindowDisplayed(4)

        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("下一窗起点按实际显示数 4 推进", listOf(4, 5, 6, 7, 8, 9), publishedIndexes())

        // 再回填：第二窗放下 3 个（更长的词），下一窗起点 = 4 + 3 = 7。
        backend.reportCandidateWindowDisplayed(3)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("再下一窗起点按上一窗实际显示数 3 推进", listOf(7, 8, 9, 10), publishedIndexes())

        // 上一页：弹栈反推，回到 offset=4。
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals("上一页弹栈反推回到 offset=4", listOf(4, 5, 6, 7, 8, 9), publishedIndexes())
    }

    @Test fun slotChangeReslicesTheCurrentWindowImmediately() = runBlocking {
        backend.setCandidateWindowSlots(4)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        assertEquals(listOf(0, 1, 2, 3), publishedIndexes())

        backend.setCandidateWindowSlots(6)
        assertEquals("新容量立刻生效，不等下一次按键", listOf(0, 1, 2, 3, 4, 5), publishedIndexes())

        backend.setCandidateWindowSlots(3)
        assertEquals(listOf(0, 1, 2), publishedIndexes())
    }

    @Test fun pageKeysPassThroughWhenNotComposing() = runBlocking {
        backend.setCandidateWindowSlots(5)
        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("没有组字时句号必须正常上屏", listOf(KEY_PERIOD), native.keys)
        native.keys.clear()
        backend.sendKey(KEY_COMMA, 0u, 0, false, 0)
        assertEquals(listOf(KEY_COMMA), native.keys)
    }

    @Test fun nextCompositionResetsToTheFirstWindow() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(5, 6, 7, 8, 9), publishedIndexes())

        backend.sendKey('x'.code, 0u, 0, false, 0)
        assertEquals(listOf(0, 1, 2, 3, 4), publishedIndexes())
    }

    private fun publishedIndexes(): List<Int> {
        val state: DirectRimePublicationState = ReflectionHelpers.getField(backend, "publicationState")
        val event = ReflectionHelpers.getField<FcitxEvent<*>>(state, "candidateEventCached")
        return (event as FcitxEvent.PagedCandidateEvent).data.candidates.map { it.selectionTarget!!.index }
    }

    private fun publishedCursorIndex(): Int {
        val state: DirectRimePublicationState = ReflectionHelpers.getField(backend, "publicationState")
        val event = ReflectionHelpers.getField<FcitxEvent<*>>(state, "candidateEventCached")
        return (event as FcitxEvent.PagedCandidateEvent).data.cursorIndex
    }

    private fun publishedHasNext(): Boolean {
        val state: DirectRimePublicationState = ReflectionHelpers.getField(backend, "publicationState")
        val event = ReflectionHelpers.getField<FcitxEvent<*>>(state, "candidateEventCached")
        return (event as FcitxEvent.PagedCandidateEvent).data.hasNext
    }

    /** 一个带全局候选表的假原生；翻页键由前端拦截，所以它从不换页。 */
    private class PagedNative(
        private val generation: Long,
        private val total: Int,
        private val pageSize: Int,
    ) : NativeTestDelegate {
        val keys = mutableListOf<Int>()
        val fetches = mutableListOf<Pair<Int, Int>>()
        /** 捕获到的 (action, index) 调用。 */
        val actions = mutableListOf<Pair<Int, Int>>()
        private var revision = 0L
        private var preedit = ""
        private var rimePage = 0

        private fun snapshot(commit: String = ""): Snapshot {
            val from = (rimePage * pageSize).coerceAtMost(total)
            val to = minOf(from + pageSize, total)
            val texts = (from until to).map { "候选$it" }
            return Snapshot(
                generation, ++revision, 0, true, 0, commit, preedit, "fixture", false,
                rimePage, to >= total, preedit.length, texts.toTypedArray(), emptyArray(),
                arrayOf("同标签"), "Fixture", 0, preedit, Array(texts.size) { "${(it % pageSize) + 1} " },
                tabsRevision = 0, pageBase = from,
            )
        }

        override fun key(value: Long, sym: Int, mask: Int, release: Boolean): Snapshot {
            check(value == generation)
            keys += sym
            // 真实 rime 在 has_menu 时会把翻页键当分页消费掉，不会把它写成字符。
            if (!release && sym != 0x2c && sym != 0x2e) preedit += sym.toChar()
            // 边界上没被前端接管的翻页键交回 rime：rime 自己滚页。
            if (!release && sym == 0x2c && rimePage > 0) rimePage--
            if (!release && sym == 0x2e && (rimePage + 1) * pageSize < total) rimePage++
            return snapshot()
        }

        override fun action(value: Long, previous: Long, action: Int, index: Int, name: String, statistics: Boolean): Snapshot {
            check(value == generation)
            actions += action to index
            // 模拟 rime 选中全局候选 index 并提交。
            return snapshot(commit = "候选$index")
        }

        override fun candidates(value: Long, offset: Int, limit: Int): Array<String> {
            check(value == generation)
            fetches += offset to limit
            return (offset until minOf(offset + limit, total)).flatMap { listOf("候选$it", "") }.toTypedArray()
        }

        override fun options(): Array<String> = emptyArray()
    }

    private companion object {
        const val KEY_COMMA = 0x2c
        const val KEY_PERIOD = 0x2e
        const val KEY_SPACE = 0x20
    }
}
