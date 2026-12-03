/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.expanded.window

import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.CandidateAction
import org.fcitx.fcitx5.android.core.CandidateActionContext
import org.fcitx.fcitx5.android.core.CandidateTabActionTarget
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.IconThemeManager
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesAttached
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesDetached
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.broadcast.ReturnKeyDrawableComponent
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidateTabActionsAdapter
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidatesPagingSource
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateLayout
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateRefreshRequest
import org.fcitx.fcitx5.android.input.candidates.expanded.PagingCandidateViewAdapter
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.views.recyclerview.verticalLayoutManager
import kotlin.math.max
import kotlin.reflect.KClass

abstract class BaseExpandedCandidateWindow<T : BaseExpandedCandidateWindow<T>>(type: KClass<T>) :
    InputWindow.SimpleInputWindow<T>(type), InputBroadcastReceiver {

    protected val service by manager.inputMethodService()
    protected val theme by manager.theme()
    protected val fcitx by manager.fcitx()
    protected val inputView by manager.inputView()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    private val bar: KawaiiBarComponent by manager.must()
    private val horizontalCandidate: HorizontalCandidateComponent by manager.must()
    private val windowManager: InputWindowManager by manager.must()
    private val returnKeyDrawable: ReturnKeyDrawableComponent by manager.must()

    protected val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation

    private lateinit var candidateLayout: ExpandedCandidateLayout

    private val iconThemeListener = IconThemeManager.OnIconThemeChangeListener {
        returnKeyDrawable.onIconThemeChanged()
        candidateLayout.embeddedKeyboard.refreshIconTheme()
    }

    protected val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    abstract fun onCreateCandidateLayout(): ExpandedCandidateLayout

    final override fun onCreateView(): View {
        candidateLayout = onCreateCandidateLayout().apply {
            scrollableTabs.apply {
                adapter = tabsAdapter
                layoutManager = verticalLayoutManager()
            }
            pinnedTabs.apply {
                adapter = pinnedTabsAdapter
                layoutManager = verticalLayoutManager()
            }
        }
        return candidateLayout
    }

    private val keyActionListener = KeyActionListener { it, source ->
        if (it is KeyAction.LayoutSwitchAction) {
            when (it.act) {
                ExpandedCandidateLayout.Keyboard.UpBtnLabel -> prevPage()
                ExpandedCandidateLayout.Keyboard.DownBtnLabel -> nextPage()
            }
        } else {
            commonKeyActionListener.listener.onKeyAction(it, source)
        }
    }

    abstract val adapter: PagingCandidateViewAdapter
    abstract val layoutManager: RecyclerView.LayoutManager

    val tabsAdapter by lazy {
        object : CandidateTabActionsAdapter(theme, false) {
            override fun onTriggerTabAction(target: CandidateTabActionTarget) {
                service.postCandidateTabAction(target)
            }
        }
    }

    val pinnedTabsAdapter by lazy {
        object : CandidateTabActionsAdapter(theme, true) {
            override fun onTriggerTabAction(target: CandidateTabActionTarget) {
                service.postCandidateTabAction(target)
            }
        }
    }

    private fun updateTabs(newTabs: Array<CandidateAction>) {
        val tabs = newTabs.takeWhile { !it.isSeparator }
        val pinnedTabs = newTabs.drop(tabs.size + 1).filter { !it.isSeparator }
        if (tabs.isEmpty() && pinnedTabs.isEmpty()) {
            candidateLayout.tabsContainer.visibility = View.GONE
        } else {
            candidateLayout.tabsContainer.visibility = View.VISIBLE
        }
        tabsAdapter.updateTabs(tabs)
        pinnedTabsAdapter.updateTabs(pinnedTabs)
    }

    private var offsetJob: Job? = null

    private val candidatesPager by lazy {
        Pager(
            config = PagingConfig(
                pageSize = 48,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                CandidatesPagingSource(
                    fcitx,
                    total = horizontalCandidate.adapter.total,
                    offset = adapter.offset
                )
            }
        )
    }
    private var candidatesSubmitJob: Job? = null

    /**
     * 待下发的窗口取数请求。候选栏一次布局可能连发多个请求，
     * 这里只保留最新的一个（见 [drainPendingOffsetRefresh]）。
     */
    private var pendingOffsetRequest: ExpandedCandidateRefreshRequest? = null
    private var offsetRefreshScheduled = false

    abstract fun prevPage()

    abstract fun nextPage()

    override fun onAttached() {
        attached = true
        singleFirstSession = fcitx.runImmediately { inputSession }
        IconThemeManager.addOnChangedListener(iconThemeListener)
        bar.expandButtonStateMachine.push(ExpandedCandidatesAttached)
        candidateLayout.embeddedKeyboard.also {
            it.onReturnDrawableUpdate(returnKeyDrawable.resourceId)
            it.onReturnDrawableOverride(returnKeyDrawable.iconThemeDrawable)
            it.keyActionListener = keyActionListener
        }
        updateTabs(fcitx.runImmediately { inputPanelCached.tabs })
        candidateLayout.setSingleFirst(singleFirst)
        candidateLayout.singleFirstKey.isEnabled = fcitx.runImmediately { supportsSingleFirst }
        candidateLayout.singleFirstKey.setOnClickListener { toggleSingleFirst() }
        offsetJob = service.lifecycleScope.launch {
            // replay 会补发最近一次请求，所以面板构造时就能拿到当前窗口；
            // 后续请求由候选版本、取数起点或字体代次变化触发；
            // 完全相同的请求不会重复到达（见 refreshExpanded 的去重）。
            horizontalCandidate.expandedCandidateRefresh.collect { request ->
                if (request.offset < 0) {
                    windowManager.attachWindow(KeyboardWindow)
                } else {
                    // refresh() 会同步触碰 adapter，不能在布局里调用（d1e5bafc 的约束），
                    // 推到下一帧，且同一批里只保留最新请求。
                    pendingOffsetRequest = request
                    if (!offsetRefreshScheduled) {
                        offsetRefreshScheduled = true
                        candidateLayout.recyclerView.post(::drainPendingOffsetRefresh)
                    }
                }
            }
        }
        adapter.addOnPagesUpdatedListener(pagesUpdatedListener)
        candidatesSubmitJob = service.lifecycleScope.launch {
            candidatesPager.flow.collectLatest {
                adapter.submitData(it)
            }
        }
    }

    private fun drainPendingOffsetRefresh() {
        offsetRefreshScheduled = false
        val request = pendingOffsetRequest ?: return
        pendingOffsetRequest = null
        runOffsetRefresh(request)
    }

    /**
     * 按请求重建分页数据。
     *
     * 取数起点沿用请求里的绝对下标（候选栏可见窗口之后的第一批候选），
     * 同时把它记进 adapter：`idx = position + offset` 靠它对齐全局下标，
     * 点击、长按菜单和高亮都依赖这个值。
     *
     * 只有两种情况需要重新取数：起点变了，或候选内容 generation 变了。
     * 只有字体代次变化时重新绑定可见项，保留取数和滚动位置。
     * 所有版本都没变时跳过，避免一次按键的多个布局 pass 反复
     * `resetPosition()` + `refresh()`，让所有可见项反复 rebind。
     */
    private fun runOffsetRefresh(request: ExpandedCandidateRefreshRequest) {
        val offsetChanged = request.offset != adapter.offset
        // The adapter also checks font invalidation when the paging pair is unchanged.
        adapter.refreshWithOffset(request.offset, request.generation)
        if (!offsetChanged) {
            // 起点没变时保留滚动位置；内容版本变化会重新取数，字体变化只重绑。
            return
        }
        // 取数起点变了：列表回到窗口开头（position 0 就是这批数据的第一个候选），
        // 并立即刷新已绑定项的全局下标。
        candidateLayout.resetPosition()
        refreshBoundCandidateIndexes()
    }

    /**
     * 起点变化后，把已绑定项的全局下标刷成新的 `position + offset`。
     *
     * 不能指望 DiffUtil 的 notify：新老两组候选在 [PagingCandidateDiff] 下判定相同时
     * （重复候选、窗口平移后文本恰好相同）RecyclerView 只挪动 ViewHolder 而不重新绑定，
     * 缓存的 `holder.idx` 会停在旧起点上，点击/长按于是 `select()` 到错误候选
     * （报告 P1-6 第 3 条）。这里只在下标真的失效时刷新，不做全量 rebind。
     *
     * 只改下标、不动候选内容：`resetPosition()` 之后新一页数据是异步取回的，此时
     * `peek(position)` 拿到的还是旧页的候选，写进去会让界面先显示错误内容再跳回去。
     */
    private fun refreshBoundCandidateIndexes() {
        val recyclerView = candidateLayout.recyclerView
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val holder = recyclerView.getChildViewHolder(child) as? CandidateViewHolder ?: continue
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            holder.updateIndex(position + adapter.offset)
        }
    }

    fun bindCandidateUiViewHolder(holder: CandidateViewHolder) {
        holder.itemView.setOnClickListener {
            val position = holder.bindingAdapterPosition
            val candidate = if (position in 0 until adapter.itemCount) adapter.peek(position) else null
            val target = holder.selectionFor(candidate) ?: return@setOnClickListener
            service.postCandidateSelection(target)
        }
        holder.itemView.setOnLongClickListener {
            val position = holder.bindingAdapterPosition
            val candidate = if (position in 0 until adapter.itemCount) adapter.peek(position) else null
            val target = holder.selectionFor(candidate) ?: return@setOnLongClickListener true
            inputView.showCandidateActionMenu(target.index, holder.candidate.text, holder.ui.root,
                global = target.global, expectedContext = target.context)
            true
        }
        inputView.bindCandidateGesture(
            holder.ui.root,
            holder.candidate.text,
            global = true
        ) { holder.currentIndex(adapter.offset) }
    }

    fun recycleCandidateViewHolder(holder: CandidateViewHolder) {
        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnLongClickListener(null)
        inputView.unbindCandidateGesture(holder.ui.root)
    }

    override fun onDetached() {
        if (!attached) return
        attached = false
        // 回到主键盘后不应继续「单字优先」，否则剩余编码只能打出单字。
        if (singleFirst) clearSingleFirstInEngine()
        singleFirstJob?.cancel()
        resetAfterRefresh = null
        candidateLayout.singleFirstKey.setOnClickListener(null)
        IconThemeManager.removeOnChangedListener(iconThemeListener)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesDetached,
            ExpandedCandidatesEmpty to (horizontalCandidate.adapter.total == adapter.offset)
        )
        adapter.removeOnPagesUpdatedListener(pagesUpdatedListener)
        candidatesSubmitJob?.cancel()
        offsetJob?.cancel()
        // 面板重建时 replay 会补发最新请求，排队中的旧请求（对应旧面板）作废。
        pendingOffsetRequest = null
        candidateLayout.embeddedKeyboard.keyActionListener = null
    }

    /**
     * 「单字优先」只管当前这一次组字：引擎在组字结束时自行清除 `_single_first`，
     * 这里的界面状态跟着复位，窗口重新打开时也与引擎一致。
     */
    private var singleFirst = false

    private var attached = false
    private var singleFirstSession = 0L
    private var singleFirstJob: Job? = null

    /** 只由这次选项操作产生的候选或更新的同会话候选消耗回顶请求。 */
    private var resetAfterRefresh: CandidateActionContext? = null

    /**
     * 重排后的新候选是异步取回的，且重排前后很多候选「标签+正文」相同，DiffUtil 会把它们
     * 当成同一项只挪动 ViewHolder，列表为了保住用户看着的那一项就停在中间或末尾。
     * 所以必须等新数据真正提交到列表之后再回顶，提前回顶会被随后的移动带偏。
     */
    private val pagesUpdatedListener: () -> Unit = {
        val expected = resetAfterRefresh
        if (expected != null) {
            candidateLayout.recyclerView.post {
                val presented = adapter.snapshot().items.firstOrNull()?.selectionTarget?.context
                if (attached && resetAfterRefresh == expected &&
                    presented?.inputSession == expected.inputSession && presented.version >= expected.version) {
                    resetAfterRefresh = null
                    candidateLayout.resetPosition()
                    refreshBoundCandidateIndexes()
                }
            }
        }
    }

    /** 把引擎里的 `_single_first` 关掉。窗口实例每次打开都会重建，不能指望本地状态还在。 */
    private fun clearSingleFirstInEngine() {
        singleFirst = false
        candidateLayout.setSingleFirst(false)
        resetAfterRefresh = null
        service.postSingleFirst(false, singleFirstSession)
    }

    private fun toggleSingleFirst() {
        val next = !singleFirst
        singleFirst = next
        candidateLayout.setSingleFirst(next)
        candidateLayout.singleFirstKey.isEnabled = false
        // 入队必须在点击时同步完成；界面协程只等结果，关闭窗口时仍保留队列中的清理顺序。
        val update = service.postSingleFirst(next, singleFirstSession)
        singleFirstJob = service.lifecycleScope.launch {
            val applied = update.await()
            if (!attached) return@launch
            if (applied == null) {
                singleFirst = !next
                resetAfterRefresh = null
                candidateLayout.setSingleFirst(!next)
            } else {
                resetAfterRefresh = applied
                // 新页可能先于操作结果到达；也检查当前已经展示的数据。
                pagesUpdatedListener()
            }
            candidateLayout.singleFirstKey.isEnabled = fcitx.runImmediately { supportsSingleFirst }
        }
    }

    override fun onPreeditEmptyStateUpdate(empty: Boolean) {
        if (empty) {
            if (singleFirst) clearSingleFirstInEngine()
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    override fun onReturnKeyDrawableUpdate(resourceId: Int) {
        candidateLayout.embeddedKeyboard.onReturnDrawableUpdate(resourceId)
        candidateLayout.embeddedKeyboard.onReturnDrawableOverride(returnKeyDrawable.iconThemeDrawable)
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        updateTabs(data.tabs)
    }

}
