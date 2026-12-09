/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core


/**
 * 前端候选窗口的分页状态机（纯逻辑，不碰 Android / 引擎，便于 JVM 单测）。
 *
 * 模型约定（与 owner 接线配合）：
 * - 每窗**最多** [capacity]（容量上限，布局实测后下发，通常 1..6）；
 * - 实际显示数 [displayed] 由前端布局后回填，长词时 N < capacity；
 * - 下一窗起点 = 当前窗口 offset + **本窗实际显示数 displayed**（不是容量），
 *   被挤掉的候选不会丢也不会重复；
 * - 历史栈 [history] 记录每次前进的 (起点, 该窗实际显示数)，「上一页」弹出栈顶反推 offset；
 * - 高亮（首选）只跟当前窗走：窗口初始/变化时 = 窗内槽位 0；方向键在窗内移动高亮；
 *   高亮顶到窗头/窗尾时翻页，翻页后落到新窗对应槽位。
 */
class CandidateWindowController(initialCapacity: Int = DEFAULT_CAPACITY) {

    /** 当前显示的一窗候选。[offset] 是全局下标；[items] 从 [offset] 开始。 */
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

    /** 一次取数请求。[needsFetch] 为 false（[Turn.Snapshot]）表示用当前快照即可。 */
    data class Turn(val fetchOffset: Int, val fetchLimit: Int) {
        val needsFetch: Boolean get() = fetchOffset >= 0

        companion object {
            val Snapshot = Turn(-1, 0)
        }
    }

    /** 一次前进翻页的历史记录，用于「上一页」反推 offset。 */
    private data class HistoryEntry(val offset: Int, val displayed: Int)

    /** 容量上限（布局实测后由候选栏下发）。 */
    var capacity: Int = initialCapacity.coerceAtLeast(1)
        private set

    private var session = 0L
    private var started = false

    /** 当前快照页候选及其全局起点。 */
    private var pageItems: Array<CandidateWord> = emptyArray()
    private var pageBase = 0
    private var pageHasNext = false

    /** 当前窗实际显示数（前端布局后回填）。未回填时按容量估。 */
    private var displayed = 0
    /** 历史栈（每次前进压栈）。 */
    private val history = ArrayDeque<HistoryEntry>()
    /** 当前窗内高亮槽位（0 起）。 */
    private var highlightSlot = 0
    /** 回退翻页正在取数：取数回来后高亮要落新窗窗尾。 */
    private var pendingTail = false

    private var current: Window? = null
    private var previous: Window? = null
    private var pending: Turn? = null

    val window: Window? get() = current
    val offset: Int get() = current?.offset ?: 0
    val awaitingFetch: Boolean get() = pending != null

    /** 当前窗内高亮槽位（窗内 0 起）；窗口外返回 -1。 */
    fun highlightSlot(): Int = current?.let { h ->
        if (highlightSlot in 0 until h.items.size) highlightSlot else -1
    } ?: -1

    /** 当前高亮候选的全局下标；-1 表示无高亮。 */
    fun highlightedGlobal(): Int {
        val w = current ?: return -1
        val slot = highlightSlot()
        return if (slot >= 0) w.offset + slot else -1
    }

    fun pendingRequest(): Turn? = pending

    fun beginSession(session: Long) {
        if (started && session == this.session) return
        started = true
        this.session = session
        pageItems = emptyArray()
        pageBase = 0
        pageHasNext = false
        displayed = 0
        highlightSlot = 0
        history.clear()
        current = null
        previous = null
        pending = null
    }

    /**
     * 新的组字快照（打字/上屏/清空后）：窗口回到第一窗，高亮 = 窗首，历史清空。
     *
     * [highlightedSlot] 是 rime 页内高亮槽位（rime 高亮即窗首第一个时传 0）。
     */
    fun onSnapshot(session: Long, items: Array<CandidateWord>, pageBase: Int, hasNext: Boolean,
                   highlightedSlot: Int = 0) {
        if (!started || session != this.session) beginSession(session)
        pageItems = items
        this.pageBase = pageBase
        pageHasNext = hasNext
        history.clear()
        previous = null
        pending = null
        displayed = 0
        current = sliceSnapshot(0)
        // 候选项为空时高亮槽位无意义，固定为 0，避免空窗 coerceIn(0, -1) 越界。
        val maxSlot = (current?.items?.size ?: 0) - 1
        highlightSlot = if (maxSlot >= 0) highlightedSlot.coerceIn(0, maxSlot) else 0
    }

    /**
     * 边界上交回 rime 翻页后，rime 自己滚了一页（页变、组字不变）。
     *
     * 只更新快照页覆盖范围与高亮，不动当前窗口起点——否则末页翻页会把窗口钉回 0。
     */
    fun onPage(items: Array<CandidateWord>, pageBase: Int, hasNext: Boolean, highlightedSlot: Int = 0) {
        pageItems = items
        this.pageBase = pageBase
        pageHasNext = hasNext
        pending = null
        val window = current ?: return
        if (window.offset >= pageBase && window.offset < pageBase + pageItems.size) {
            // rime 滚页后当前窗口仍在新页覆盖范围内：按原起点重切。
            current = sliceSnapshot(window.offset)
            val maxSlot = (current?.items?.size ?: 0) - 1
            highlightSlot = if (maxSlot >= 0) highlightSlot.coerceIn(0, maxSlot) else 0
        } else {
            // rime 滚出了当前窗口覆盖范围（末页再翻循环回第一页）：窗口重置到 rime 当前页起点。
            current = sliceSnapshot(pageBase)
            highlightSlot = 0
            displayed = 0
        }
    }

    /** 前端布局回填本窗实际显示数 N（长词时 N < capacity）。 */
    fun reportDisplayed(n: Int) {
        if (n <= 0) return
        displayed = n.coerceAtMost(capacity)
    }

    /** 本窗第一行实际可见的候选数；未回填或越界时按整窗。 */
    private fun visibleCount(window: Window): Int =
        displayed.takeIf { it in 1..window.items.size } ?: window.items.size

    /** 本窗是否还有没被第一行放下的候选：窗口虽到底，仍可继续前翻。 */
    private fun hasUnrenderedTail(window: Window): Boolean =
        !window.hasNext && visibleCount(window) < window.items.size

    /**
     * 发布给前端的窗口：本窗第一行没放下全部候选时，`hasNext` 也要为 true。
     *
     * 否则「下一页」会被当成没有下一页（候选在窗口内却被换行裁掉，永远翻不到）。
     */
    fun presentationWindow(window: Window): Window =
        if (hasUnrenderedTail(window)) window.copy(hasNext = true) else window

    /** 下一窗起点按「本窗实际显示数」推进；未回填时按容量估。 */
    private fun stepForward(fromOffset: Int): Int =
        fromOffset + (displayed.takeIf { it > 0 } ?: capacity)

    /** 该方向还能不能翻（不改变状态）。 */
    fun canTurn(direction: Int): Boolean {
        val window = current ?: return false
        if (pending != null) return false
        if (direction > 0) return window.hasNext || hasUnrenderedTail(window)
        return window.offset > 0 || history.isNotEmpty()
    }

    /**
     * 翻页。
     *
     * 前进：压栈 (当前 offset, 当前 displayed)，目标 offset = offset + displayed。
     * 后退：弹栈反推 offset（用上次记录的 offset）。
     *
     * [tailOnBack] 仅方向键回退时为 true（高亮落上页窗尾）；翻页按键回退为 false（落新窗窗首）。
     * 翻页后高亮默认 = 新窗窗首（槽位 0）。
     */
    fun turn(direction: Int, tailOnBack: Boolean = false): Turn? {
        require(direction == 1 || direction == -1) { "direction must be 1 or -1" }
        if (pending != null) return null
        val window = current ?: return null
        if (direction > 0 && !window.hasNext && !hasUnrenderedTail(window)) return null
        if (direction < 0 && window.offset <= 0 && history.isEmpty()) return null
        previous = window
        val target: Int
        if (direction > 0) {
            val step = displayed.takeIf { it > 0 } ?: capacity
            history.addLast(HistoryEntry(window.offset, step))
            target = window.offset + step
        } else {
            // 后退：优先弹栈（用记录的 offset 反推）；栈空时回 0。
            target = history.removeLastOrNull()?.offset ?: 0
        }
        if (target < 0) return null
        // 目标窗口完整落在当前快照内：省一次取数。
        if (target >= pageBase && target + capacity <= pageBase + pageItems.size) {
            current = sliceSnapshot(target)
            pendingTail = direction < 0 && tailOnBack
            highlightSlot = if (pendingTail) (current!!.items.size - 1).coerceAtLeast(0) else 0
            return Turn.Snapshot
        }
        current = Window(
            offset = target,
            items = emptyArray(),
            hasPrev = target > 0,
            hasNext = true,
        )
        // 前进落窗首；回退由调用方在取数回来后落窗尾。
        highlightSlot = 0
        pendingTail = direction < 0 && tailOnBack
        displayed = 0
        val request = Turn(target, capacity + 1)
        pending = request
        return request
    }

    /**
     * 方向键在窗内移动高亮。
     *
     * - 窗内：直接移动槽位；
     * - 高亮已在窗头再向左/上：回退到上一页，高亮落到上一页窗尾；
     * - 高亮已在窗尾再向右/下：前进到下一页，高亮落到下一页窗头。
     *
     * @return [MoveResult]：实际移动结果（含是否翻页、是否因边界未动）。
     */
    sealed class MoveResult {
        /** 窗内移动到 [slot]。 */
        data class Moved(val slot: Int) : MoveResult()
        /** 翻页后落到 [slot]（新窗内）。 */
        data class Turned(val slot: Int) : MoveResult()
        /** 到边界无法再动（位置不变）。 */
        object Blocked : MoveResult()
    }

    fun moveHighlight(direction: Int): MoveResult {
        require(direction == 1 || direction == -1) { "direction must be 1 or -1" }
        val window = current ?: return MoveResult.Blocked
        if (pending != null) return MoveResult.Blocked
        val visible = visibleCount(window)
        if (direction > 0 && highlightSlot < visible - 1) {
            highlightSlot++
            return MoveResult.Moved(highlightSlot)
        }
        if (direction < 0 && highlightSlot > 0) {
            highlightSlot--
            return MoveResult.Moved(highlightSlot)
        }
        // 顶到窗头/窗尾：尝试翻页。方向键回退落上页窗尾。
        val turn = turn(direction, tailOnBack = direction < 0) ?: return MoveResult.Blocked
        if (turn.needsFetch) {
            // 取数在途：等 onFetched 回来再定槽位。
            return MoveResult.Turned(highlightSlot)
        }
        // 快照内翻页立即完成；回退时 highlightSlot 已由 turn() 置为窗尾。
        return MoveResult.Turned(highlightSlot)
    }

    /** 取数结果。 */
    fun onFetched(fetchOffset: Int, items: Array<CandidateWord>): Boolean {
        val request = pending ?: return false
        if (request.fetchOffset != fetchOffset) return false
        pending = null
        val window = current ?: return false
        if (items.isEmpty()) {
            current = previous?.copy(hasNext = false) ?: window.copy(items = emptyArray(), hasNext = false)
            previous = null
            return true
        }
        val shown = minOf(capacity, items.size)
        current = window.copy(items = items.copyOfRange(0, shown), hasNext = items.size > shown)
        // 回退翻页取数回来：高亮落新窗窗尾；否则保持窗首（槽位 0）。
        if (pendingTail) {
            highlightSlot = (current!!.items.size - 1).coerceAtLeast(0)
        } else if (highlightSlot >= current!!.items.size) {
            highlightSlot = (current!!.items.size - 1).coerceAtLeast(0)
        }
        pendingTail = false
        previous = null
        return true
    }

    /** 取数失败/取消：退回上一窗。 */
    fun onFetchFailed(fetchOffset: Int): Boolean {
        val request = pending ?: return false
        if (request.fetchOffset != fetchOffset) return false
        pending = null
        pendingTail = false
        current = previous ?: current
        previous = null
        return true
    }

    /** 容量变化（旋屏/分屏/字号）。 */
    fun setCapacity(capacity: Int) {
        val next = capacity.coerceAtLeast(1)
        if (next == this.capacity) return
        this.capacity = next
        val window = current ?: return
        previous = null
        pending = null
        displayed = 0
        if (window.offset == 0) {
            current = sliceSnapshot(0)
            val maxSlot = (current?.items?.size ?: 0) - 1
            highlightSlot = if (maxSlot >= 0) highlightSlot.coerceIn(0, maxSlot) else 0
            return
        }
        current = window.copy(hasNext = true)
        pending = Turn(window.offset, next + 1)
    }

    /** 按全局下标 [offset] 从当前快照页切一窗。 */
    private fun sliceSnapshot(offset: Int): Window {
        val from = (offset - pageBase).coerceIn(0, pageItems.size)
        val to = minOf(from + capacity, pageItems.size)
        val globalFrom = pageBase + from
        return Window(
            offset = globalFrom,
            items = pageItems.copyOfRange(from, to),
            hasPrev = globalFrom > 0 || history.isNotEmpty(),
            hasNext = to < pageItems.size || pageHasNext,
        )
    }

    companion object {
        /** 首帧布局前没有实测容量时的保守值。 */
        const val DEFAULT_CAPACITY = 6
    }
}
