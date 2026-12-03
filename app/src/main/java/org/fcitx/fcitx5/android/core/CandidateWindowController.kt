/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core


/**
 * 前端候选窗口的分页状态机。
 *
 * 设计目标（P1）：候选栏按**可见格数**切页，而不是按 rime 的 `page_size`；
 * rime 的翻页键只提供“翻页意图”，补偿产生的瞬态页由发布层抑制，不进入这里。
 *
 * 取值约定：
 * - 窗口 0 直接用快照里的当前页候选（rime 页被补偿钉在首页，页内下标 = 全局下标）；
 * - 其余窗口用 `getCandidates(offset, limit)` 按全局下标取；
 * - 取数多要一个（`slots + 1`），用来精确判断“还有没有下一页”，避免到最后一页再白跑一次。
 *
 * 纯逻辑：不碰 Android、引擎和协程，便于 JVM 单测。接线（候选栏、后端补偿、发布层抑制）
 * 不在本类范围内。
 */
class CandidateWindowController(initialSlots: Int = DEFAULT_SLOTS) {

    /**
     * 当前显示的一窗候选。
     *
     * [offset] 是全局下标；[items] 是从 [offset] 开始的可见候选（最多 [slots] 个）。
     */
    data class Window(
        val offset: Int,
        val items: Array<CandidateWord>,
        val hasPrev: Boolean,
        val hasNext: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Window) return false
            return offset == other.offset && hasPrev == other.hasPrev &&
                hasNext == other.hasNext && items.contentEquals(other.items)
        }

        override fun hashCode(): Int {
            var result = offset
            result = 31 * result + items.contentHashCode()
            result = 31 * result + hasPrev.hashCode()
            result = 31 * result + hasNext.hashCode()
            return result
        }
    }

    /**
     * 一次取数请求。
     *
     * [needsFetch] 为 false（[Snapshot]）表示当前快照已覆盖目标窗口，不需要调引擎。
     */
    data class Turn(val fetchOffset: Int, val fetchLimit: Int) {
        val needsFetch: Boolean get() = fetchOffset >= 0

        companion object {
            /** 用快照即可，不取数。 */
            val Snapshot = Turn(-1, 0)
        }
    }

    /** 可见格数（布局实测后由候选栏下发）。 */
    var slots: Int = initialSlots.coerceAtLeast(1)
        private set

    private var session = 0L
    private var started = false
    private var pageItems: Array<CandidateWord> = emptyArray()
    private var pageHasNext = false

    private var current: Window? = null

    /** 取数在途/失败时用于回滚。 */
    private var previous: Window? = null
    private var pending: Turn? = null

    val window: Window? get() = current
    val offset: Int get() = current?.offset ?: 0
    val awaitingFetch: Boolean get() = pending != null

    /** 在途请求；失败重试或换格数后重新取数都用它。 */
    fun pendingRequest(): Turn? = pending

    fun beginSession(session: Long) {
        if (started && session == this.session) return
        started = true
        this.session = session
        pageItems = emptyArray()
        pageHasNext = false
        current = null
        previous = null
        pending = null
    }

    /**
     * 新的组字快照（即新的候选页）。
     *
     * 翻页补偿产生的瞬态快照由发布层抑制，因此这里收到的每个快照都代表“重新开始”，
     * 窗口回到 0。
     */
    /**
     * 翻页补偿后的当前页内容：只更新“快照能覆盖的范围”，不改变窗口起点。
     *
     * rime 页被补偿退回后，后续窗口可能还能从这一页里直接切片，所以必须替换页内容，
     * 但不能像 [onSnapshot] 那样把窗口重置到 0。
     */
    fun onPage(items: Array<CandidateWord>, hasNext: Boolean) {
        pageItems = items
        pageHasNext = hasNext
        pending = null
    }

    fun onSnapshot(session: Long, items: Array<CandidateWord>, hasNext: Boolean) {
        if (!started || session != this.session) beginSession(session)
        pageItems = items
        pageHasNext = hasNext
        previous = null
        pending = null
        current = sliceSnapshot(0)
    }

    /** 该方向还能不能翻（不改变状态）。 */
    fun canTurn(direction: Int): Boolean {
        val window = current ?: return false
        if (pending != null) return false
        if (direction > 0 && !window.hasNext) return false
        return window.offset + direction * slots >= 0
    }

    /**
     * 翻页。
     *
     * @param direction `1` 下一页，`-1` 上一页。
     * @return [Turn.Snapshot] 表示用快照；[Turn] 表示需要取数；`null` 表示到边界或已有请求在途。
     */
    fun turn(direction: Int): Turn? {
        require(direction == 1 || direction == -1) { "direction must be 1 or -1" }
        if (pending != null) return null
        val window = current ?: return null
        if (direction > 0 && !window.hasNext) return null
        val target = window.offset + direction * slots
        if (target < 0) return null
        previous = window
        // 目标窗口完整落在当前快照内：省一次取数（rime 页被钉在首页，页内下标即全局下标）。
        if (target + slots <= pageItems.size) {
            current = sliceSnapshot(target)
            return Turn.Snapshot
        }
        current = Window(
            offset = target,
            items = emptyArray(),
            hasPrev = target > 0,
            hasNext = true,
        )
        val request = Turn(target, slots + 1)
        pending = request
        return request
    }

    /**
     * 取数结果。
     *
     * @return 是否应用到当前窗口；起点对不上（过期请求）时返回 false 并保持原状态。
     */
    fun onFetched(fetchOffset: Int, items: Array<CandidateWord>): Boolean {
        val request = pending ?: return false
        if (request.fetchOffset != fetchOffset) return false
        pending = null
        val window = current ?: return false
        if (items.isEmpty()) {
            // 已到列表末尾：退回上一窗并钉死 hasNext，避免闪一帧空白。
            current = previous?.copy(hasNext = false) ?: window.copy(items = emptyArray(), hasNext = false)
            previous = null
            return true
        }
        val shown = minOf(slots, items.size)
        current = window.copy(items = items.copyOfRange(0, shown), hasNext = items.size > shown)
        previous = null
        return true
    }

    /** 取数失败/取消：退回上一窗，保持可重试。 */
    fun onFetchFailed(fetchOffset: Int): Boolean {
        val request = pending ?: return false
        if (request.fetchOffset != fetchOffset) return false
        pending = null
        current = previous ?: current
        previous = null
        return true
    }

    /**
     * 可见格数变化（旋屏、分屏、单手、字号、填充样式）。
     *
     * 首页直接重切；其他窗口保留起点并重新取一窗（旧内容先留着，取到后替换）。
     */
    fun setSlots(slots: Int) {
        val next = slots.coerceAtLeast(1)
        if (next == this.slots) return
        this.slots = next
        val window = current ?: return
        previous = null
        pending = null
        if (window.offset == 0) {
            current = sliceSnapshot(0)
            return
        }
        current = window.copy(hasNext = true)
        pending = Turn(window.offset, next + 1)
    }

    private fun sliceSnapshot(offset: Int): Window {
        val from = offset.coerceIn(0, pageItems.size)
        val to = minOf(from + slots, pageItems.size)
        return Window(
            offset = from,
            items = pageItems.copyOfRange(from, to),
            hasPrev = from > 0,
            hasNext = to < pageItems.size || pageHasNext,
        )
    }

    companion object {
        /** 首帧布局前没有实测格数时的保守值。 */
        const val DEFAULT_SLOTS = 6
    }
}
