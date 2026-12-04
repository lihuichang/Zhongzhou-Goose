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
 * 覆盖：翻页键被消费、窗口按可见格数前进/后退、第一窗与末尾交回 rime、普通按键重置窗口。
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

    @Test fun pageDownAtTheEndFallsBackToRime() = runBlocking {
        backend.setCandidateWindowSlots(5)
        backend.sendKey('n'.code, 0u, 0, false, 0)
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("第一页", listOf(5, 6, 7, 8, 9), publishedIndexes())
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals(listOf(10), publishedIndexes())

        native.keys.clear()
        backend.sendKey(KEY_PERIOD, 0u, 0, false, 0)
        assertEquals("没有下一页时交回 rime", listOf(KEY_PERIOD), native.keys)
        assertEquals(listOf(10), publishedIndexes())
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

    /** 一个带全局候选表的假原生；翻页键由前端拦截，所以它从不换页。 */
    private class PagedNative(
        private val generation: Long,
        private val total: Int,
        private val pageSize: Int,
    ) : NativeTestDelegate {
        val keys = mutableListOf<Int>()
        val fetches = mutableListOf<Pair<Int, Int>>()
        private var revision = 0L
        private var preedit = ""

        private fun snapshot(commit: String = ""): Snapshot {
            val texts = (0 until minOf(pageSize, total)).map { "候选$it" }
            return Snapshot(
                generation, ++revision, 0, true, 0, commit, preedit, "fixture", false,
                0, total <= pageSize, preedit.length, texts.toTypedArray(), emptyArray(),
                arrayOf("同标签"), "Fixture", 0, preedit, Array(texts.size) { "${it + 1} " },
                tabsRevision = 0, pageBase = 0,
            )
        }

        override fun key(value: Long, sym: Int, mask: Int, release: Boolean): Snapshot {
            check(value == generation)
            keys += sym
            // 真实 rime 在 has_menu 时会把翻页键当分页消费掉，不会把它写成字符。
            if (!release && sym != 0x2c && sym != 0x2e) preedit += sym.toChar()
            return snapshot()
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
    }
}
