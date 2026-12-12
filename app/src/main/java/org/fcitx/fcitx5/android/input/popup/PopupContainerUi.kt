/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.popup

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.InsetDrawable
import android.graphics.Rect
import android.view.View
import android.widget.LinearLayout
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import splitties.views.dsl.core.Ui
import kotlin.math.roundToInt

abstract class PopupContainerUi(
    override val ctx: Context,
    val theme: Theme,
    val outerBounds: Rect,
    val triggerBounds: Rect,
    val onDismissSelf: PopupContainerUi.() -> Unit
) : Ui {

    /**
     * Popup container view
     */
    abstract override val root: View

    /**
     * Offset on X axis to put this [PopupKeyboardUi] relative to popup trigger view [triggerBounds]
     */
    abstract val offsetX: Int

    /**
     * Offset on Y axis to put this [PopupKeyboardUi] relative to popup trigger view [triggerBounds]
     */
    abstract val offsetY: Int

    fun calcInitialFocusedColumn(
        columnCount: Int,
        columnWidth: Int,
        outerBounds: Rect,
        triggerBounds: Rect
    ): Int {
        // assume trigger bounds inside outer bounds
        val leftSpace = triggerBounds.left - outerBounds.left
        val rightSpace = outerBounds.right - triggerBounds.right
        var col = (columnCount - 1) / 2
        while (columnWidth * col > leftSpace) col--
        while (columnWidth * (columnCount - col - 1) > rightSpace) col++
        return col.coerceIn(0, columnCount - 1)
    }

    /**
     * column order priority: center, right, left. eg.
     * ```
     * | 6 | 4 | 2 | 0 | 1 | 3 | 5 |
     * ```
     * in case free space is not enough in right (left), just skip that cell. eg.
     * ```
     *    | 3 | 2 | 1 | 0 |(no free space)
     * (no free space)| 0 | 1 | 2 | 3 |
     * ```
     */
    fun createColumnOrder(columnCount: Int, initialFocus: Int) = IntArray(columnCount).also {
        var order = 0
        it[initialFocus] = order++
        for (i in 1 until columnCount * 2) {
            val sign = if (i % 2 == 0) -1 else 1
            val delta = (i / 2f).roundToInt()
            val nextColumn = initialFocus + sign * delta
            if (nextColumn < 0 || nextColumn >= columnCount) continue
            it[nextColumn] = order++
        }
    }

    fun changeFocus(x: Float, y: Float): Boolean {
        return onChangeFocus(x - offsetX, y - offsetY)
    }

    /**
     * Handle focus change of this [PopupKeyboardUi].
     * [x], [y] axis are relative to container itself.
     *
     * @return Whether the gesture should be consumed, ie. no more gesture events should
     * be dispatched to the trigger view.
     */
    abstract fun onChangeFocus(x: Float, y: Float): Boolean

    abstract fun onTrigger(): KeyAction?

    companion object {
        fun limitIndex(i: Int, limit: Int) = if (i < 0) 0 else if (i >= limit) limit - 1 else i

        /**
         * 向下回退时的行切换偏置：行号按 `round(y / keyHeight - ROW_SWITCH_BIAS)` 决定。
         * 向上进入新的一行立即切换（见各弹窗键盘的 onChangeFocus）。
         */
        const val ROW_SWITCH_BIAS = 0.35f
    }
}

/** 弹窗指示三角尺寸（dp）。 */
internal const val POPUP_CARET_WIDTH_DP = 20
internal const val POPUP_CARET_HEIGHT_DP = 10

/**
 * 弹窗键盘的内容容器。除了正常绘制按键行，还会在自身底边下方画一个指向触发按键的
 * 小倒三角——和弹窗用同一套绘制与层级，不额外挂 View，也不依赖弹窗层坐标。
 */
internal class PopupKeysLayout(ctx: Context) : LinearLayout(ctx) {

    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val caretPath = Path()
    private var caretWidthPx = 0
    private var caretHeightPx = 0
    private var caretCenterX = 0

    init {
        // 按键行自上而下堆叠（默认是 HORIZONTAL，会导致所有符号挤成一行）
        orientation = VERTICAL
    }

    /** @param centerX 三角中心相对容器左边的横向位置（通常取焦点列的中心） */
    fun setCaret(color: Int, widthPx: Int, heightPx: Int, centerX: Int) {
        caretPaint.color = color
        caretWidthPx = widthPx
        caretHeightPx = heightPx
        caretCenterX = centerX
        // View 的绘制会被裁剪到自身边界内，所以三角必须画在容器里面：
        // 底部留出一行三角的高度，并把弹窗背景内缩，避免背景盖住三角。
        setPadding(paddingLeft, paddingTop, paddingRight, heightPx)
        background = background?.let { InsetDrawable(it, 0, 0, 0, heightPx) }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (caretWidthPx <= 0 || caretHeightPx <= 0) return
        val bottom = height.toFloat()
        val top = bottom - caretHeightPx
        val left = caretCenterX - caretWidthPx / 2f
        caretPath.reset()
        caretPath.moveTo(left, top)
        caretPath.lineTo(left + caretWidthPx, top)
        caretPath.lineTo(left + caretWidthPx / 2f, bottom)
        caretPath.close()
        canvas.drawPath(caretPath, caretPaint)
    }
}
