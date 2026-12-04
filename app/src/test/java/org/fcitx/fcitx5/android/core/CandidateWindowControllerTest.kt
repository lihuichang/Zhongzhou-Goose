/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateWindowControllerTest {

    private fun page(size: Int, prefix: String = "c") = Array(size) { i ->
        CandidateWord("${i + 1} ", "$prefix$i", "")
    }

    private fun controller(slots: Int, session: Long = 1, size: Int = 10, hasNext: Boolean = false) =
        CandidateWindowController(slots).apply {
            beginSession(session)
            onSnapshot(session, page(size), pageBase = 0, hasNext)
        }

    @Test
    fun firstWindowSlicesSnapshotToSlots() {
        val c = controller(slots = 6, size = 10)
        val window = c.window!!
        assertEquals(0, window.offset)
        assertEquals(6, window.items.size)
        assertFalse(window.hasPrev)
        assertTrue("页内还有候选，hasNext 必须为真", window.hasNext)
    }

    @Test
    fun fullyCoveredWindowUsesSnapshotWithoutFetch() {
        val c = controller(slots = 5, size = 10, hasNext = false)
        val turn = c.turn(1)
        assertEquals(CandidateWindowController.Turn.Snapshot, turn)
        assertEquals(5, c.window!!.offset)
        assertEquals(listOf("c5", "c6", "c7", "c8", "c9"), c.window!!.items.map { it.text })
        assertFalse(c.window!!.hasNext)
        assertFalse(c.awaitingFetch)
    }

    @Test
    fun windowCrossingPageBoundaryRequestsFetch() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        val turn = c.turn(1)
        assertEquals(CandidateWindowController.Turn(fetchOffset = 5, fetchLimit = 6), turn)
        assertTrue(c.awaitingFetch)
        assertEquals(5, c.pendingRequest()!!.fetchOffset)
    }

    @Test
    fun fetchedWindowDropsTheExtraProbeCandidate() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        assertTrue(c.onFetched(5, page(6, prefix = "x")))
        val window = c.window!!
        assertEquals(5, window.offset)
        assertEquals(5, window.items.size)
        assertTrue("多要的那个说明还有下一页", window.hasNext)
        assertFalse(c.awaitingFetch)
    }

    @Test
    fun endOfListStopsForwardTurn() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        assertTrue(c.onFetched(5, page(2, prefix = "end")))
        assertEquals(2, c.window!!.items.size)
        assertFalse(c.window!!.hasNext)
        assertNull("到底后不能再翻", c.turn(1))
    }

    @Test
    fun emptyFetchRollsBackAndPinsEnd() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        assertTrue(c.onFetched(5, emptyArray()))
        assertEquals("空的取数不能留下空白页", 0, c.window!!.offset)
        assertEquals(5, c.window!!.items.size)
        assertFalse(c.window!!.hasNext)
        assertNull(c.turn(1))
    }

    @Test
    fun backwardFromLaterWindowReturnsToFirstWindow() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        c.onFetched(5, page(6, prefix = "x"))
        val turn = c.turn(-1)
        assertEquals(CandidateWindowController.Turn.Snapshot, turn)
        assertEquals(0, c.window!!.offset)
        assertEquals(5, c.window!!.items.size)
    }

    @Test
    fun backwardAtFirstWindowIsIgnored() {
        val c = controller(slots = 5, size = 6)
        assertNull(c.turn(-1))
    }

    @Test
    fun newSnapshotResetsToFirstWindow() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        c.onFetched(5, page(6, prefix = "x"))
        c.onSnapshot(1, page(4, prefix = "new"), pageBase = 0, hasNext = false)
        assertEquals(0, c.window!!.offset)
        assertEquals(4, c.window!!.items.size)
        assertFalse(c.window!!.hasNext)
    }

    @Test
    fun sessionChangeClearsWindow() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.beginSession(2)
        assertNull(c.window)
        c.onSnapshot(2, page(3), pageBase = 0, hasNext = false)
        assertEquals(0, c.window!!.offset)
    }

    @Test
    fun slotChangeOnLaterWindowRequestsRefetch() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        c.onFetched(5, page(6, prefix = "x"))
        c.setCapacity(4)
        assertEquals(4, c.capacity)
        assertEquals(5, c.pendingRequest()!!.fetchOffset)
        assertEquals(5, c.pendingRequest()!!.fetchLimit)
    }

    @Test
    fun slotChangeOnFirstWindowReslicesSnapshots() {
        val c = controller(slots = 5, size = 6)
        c.setCapacity(3)
        assertEquals(3, c.window!!.items.size)
        assertEquals(0, c.window!!.offset)
        assertFalse(c.awaitingFetch)
    }

    @Test
    fun emptySnapshotDoesNotCrash() {
        // 候选项为空时高亮槽位无意义，不能让 coerceIn(0, -1) 越界。
        val c = CandidateWindowController(5)
        c.beginSession(1)
        c.onSnapshot(1, emptyArray(), pageBase = 0, hasNext = false, highlightedSlot = 0)
        // 空窗内无槽位，窗内高亮返回 -1，但内部状态必须是合法的 0。
        assertEquals(-1, c.highlightSlot())
        assertEquals(-1, c.highlightedGlobal())
    }

    @Test
    fun staleFetchResultIsIgnored() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        assertFalse(c.onFetched(9, page(5)))
        assertTrue("过期结果不能清掉在途标记", c.awaitingFetch)
        assertEquals(5, c.window!!.offset)
    }

    @Test
    fun turnWhileFetchIsPendingIsIgnored() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        c.turn(1)
        assertNull(c.turn(1))
        assertNull(c.turn(-1))
    }

    @Test
    fun failedFetchRestoresPreviousWindow() {
        val c = controller(slots = 5, size = 6, hasNext = true)
        val first = c.window!!
        c.turn(1)
        assertTrue(c.onFetchFailed(5))
        assertEquals(first, c.window)
        assertFalse(c.awaitingFetch)
    }
}
