/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.res.Configuration
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.PopupWindow
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.allViews
import androidx.lifecycle.setViewTreeLifecycleOwner
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.SplitKeyboardStateManager
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/**
 * 空格键光标划动的精度约定：
 * - 慢速小幅拖动（超过触摸 slop、不到一格）不再触发长按菜单，抬手时补算一格；
 * - 快速点击照旧打空格，不因为一点手指抖动变成移光标；
 * - 竖向主导的小幅拖动不动光标（保持原有行为）。
 *
 * 阈值按 slop 的倍数设定，避免 Robolectric 密度差异让「不到一格」变成「正好一格」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
class CustomGestureViewSwipeTest {

    private class Harness(
        val view: CustomGestureView,
        val controller: ActivityController<ComponentActivity>,
        val slop: Float
    ) {
        var clicks = 0
        var longClicks = 0
        var moveCountX = 0
        var moveCountY = 0
        var moveEvents = 0
        var upEvent: CustomGestureView.Event? = null
        private val down = SystemClock.uptimeMillis()

        fun touch(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                view.onTouchEvent(event)
            } finally {
                event.recycle()
            }
        }

        fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

        fun destroy() = controller.pause().stop().destroy()
    }

    private fun harness(): Harness {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = CustomGestureView(controller.get()).apply {
            longPressFeedbackEnabled = false
            longPressEnabled = true
            swipeEnabled = true
            swipeRepeatEnabled = true
            setOnClickListener { }
            setOnLongClickListener { true }
        }
        controller.get().setContentView(view)
        view.setViewTreeLifecycleOwner(controller.get())
        view.layout(0, 0, 400, 400)
        val slop = ViewConfiguration.get(controller.get()).scaledTouchSlop.toFloat()
        // 一格 = 2*slop，竖向一格 = slop：保证「超过 slop 但不到一格」的窗口真实存在
        view.swipeThresholdX = slop * 2f
        view.swipeThresholdY = slop
        val harness = Harness(view, controller, slop)
        view.setOnClickListener { harness.clicks++ }
        view.setOnLongClickListener { harness.longClicks++; true }
        view.onGestureListener = CustomGestureView.OnGestureListener { _, event ->
            when (event.type) {
                CustomGestureView.GestureType.Move -> {
                    harness.moveEvents++
                    harness.moveCountX += event.countX
                    harness.moveCountY += event.countY
                    event.countX != 0
                }
                CustomGestureView.GestureType.Up -> {
                    harness.upEvent = event
                    false
                }
                else -> false
            }
        }
        return harness
    }

    private fun withLongPressDelay(block: () -> Unit) {
        val delay = AppPrefs.getInstance().keyboard.longPressDelay
        val previous = delay.getValue()
        delay.setValue(300)
        try {
            block()
        } finally {
            delay.setValue(previous)
        }
    }

    @Test fun aSlowSubStepDragCancelsLongPressAndCommitsOneCell() = withLongPressDelay {
        val h = harness()
        val subCell = h.slop + 2f
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.idle(120)
            // 超过 slop、但还没凑够一格：以前这里会一路走到 300ms 弹长按菜单
            h.touch(MotionEvent.ACTION_MOVE, 50f + subCell, 50f)
            h.idle(220)
            assertEquals("慢速小幅拖动不应触发长按", 0, h.longClicks)
            h.touch(MotionEvent.ACTION_UP, 50f + subCell, 50f)
            assertEquals("抬手补算一格", 1, h.moveCountX)
            assertEquals("补算格数后不应再打出空格", 0, h.clicks)
        } finally {
            h.destroy()
        }
    }

    @Test fun aFastTapWithJitterStillTypesSpace() = withLongPressDelay {
        val h = harness()
        val subCell = h.slop + 2f
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.idle(40)
            h.touch(MotionEvent.ACTION_MOVE, 50f + subCell, 50f)
            h.idle(40)
            h.touch(MotionEvent.ACTION_UP, 50f + subCell, 50f)
            assertEquals("快打抖动不该补格数", 0, h.moveCountX)
            assertEquals("快打照旧打空格", 1, h.clicks)
        } finally {
            h.destroy()
        }
    }

    @Test fun aVerticalSubStepDragDoesNotMoveCursor() = withLongPressDelay {
        val h = harness()
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.idle(120)
            h.touch(MotionEvent.ACTION_MOVE, 50f + h.slop + 2f, 50f + h.slop * 3f)
            h.idle(200)
            h.touch(MotionEvent.ACTION_UP, 50f + h.slop + 2f, 50f + h.slop * 3f)
            assertEquals("竖向主导的小幅拖动不补格数", 0, h.moveCountX)
            assertEquals("竖向主导的小幅拖动不打空格", 0, h.clicks)
        } finally {
            h.destroy()
        }
    }

    @Test fun aFullStepDragCommitsCellsWithoutExtraCompensation() = withLongPressDelay {
        val h = harness()
        val twoCells = h.slop * 4f
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.idle(60)
            h.touch(MotionEvent.ACTION_MOVE, 50f + twoCells, 50f)
            h.idle(60)
            h.touch(MotionEvent.ACTION_UP, 50f + twoCells, 50f)
            assertEquals("两格位移只产生两格，不额外补格", 2, h.moveCountX)
            assertEquals("有格数时不再打空格", 0, h.clicks)
        } finally {
            h.destroy()
        }
    }

    @Test fun spaceAndMiniSpaceCanChangeAxesBeforeTheFingerLifts() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val prefs = AppPrefs.getInstance().keyboard
        val pref = prefs.spaceSwipeMoveCursor
        val previous = pref.getValue()
        val previousLongPress = prefs.spaceKeyLongPressBehavior.getValue()
        try {
            pref.setValue(true)
            prefs.spaceKeyLongPressBehavior.setValue(SpaceLongPressBehavior.ShowPicker)
            val activity = controller.get()
            SplitKeyboardStateManager.init(activity)
            val configuredText = "自定义划动"
            val configuredSwipe = MacroAction(listOf(MacroStep.Text(configuredText)))
            val rows = listOf(listOf(
                SpaceKey(percentWidth = 0.5f, swipe = configuredSwipe, swipeLabel = "↓"),
                MiniSpaceKey(percentWidth = 0.5f)
            ))
            val keyboard = object : BaseKeyboard(activity, ThemePreset.PixelLight, { rows }) {
                override fun currentLayoutSignature() = "space-cursor-drag"
            }
            activity.setContentView(keyboard)
            keyboard.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY)
            )
            keyboard.layout(0, 0, 400, 160)
            val actions = mutableListOf<KeyAction>()
            keyboard.keyActionListener = KeyActionListener { action, _ -> actions += action }

            val release = KeyAction.VoiceInputHoldEnd
            fun gesture(
                keyId: Int,
                steps: List<Pair<Int, Int>>,
                duringPress: List<KeyAction>,
                onRelease: List<KeyAction> = listOf(release),
                finishWithShortMove: Boolean = false,
                holdMillis: Long = 0L
            ) {
                val key = keyboard.allViews.filterIsInstance<KeyView>().single { it.def.viewId == keyId }
                val slop = ViewConfiguration.get(key.context).scaledTouchSlop
                if (finishWithShortMove) key.swipeThresholdX = slop * 2f
                val bounds = Rect(0, 0, key.width, key.height)
                keyboard.offsetDescendantRectToMyCoords(key, bounds)
                var x = bounds.exactCenterX()
                var y = bounds.exactCenterY()
                val start = SystemClock.uptimeMillis()

                fun touch(action: Int, elapsed: Long) {
                    val event = MotionEvent.obtain(start, start + elapsed, action, x, y, 0)
                    try {
                        assertTrue(keyboard.dispatchTouchEvent(event))
                    } finally {
                        event.recycle()
                    }
                }

                actions.clear()
                touch(MotionEvent.ACTION_DOWN, 0)
                steps.forEachIndexed { index, (dx, dy) ->
                    x += dx * key.swipeThresholdX
                    y += dy * key.swipeThresholdY
                    touch(MotionEvent.ACTION_MOVE, (index + 1) * 16L)
                }
                var elapsed = (steps.size + 1) * 16L
                if (finishWithShortMove) {
                    x += (slop + key.swipeThresholdX) / 2f
                    touch(MotionEvent.ACTION_MOVE, elapsed)
                    elapsed += CustomGestureView.SlowSwipeMinMillis
                }
                if (holdMillis > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(holdMillis))
                assertEquals(duringPress, actions)
                touch(MotionEvent.ACTION_UP, elapsed + holdMillis)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(duringPress + onRelease, actions)
            }

            fun arrow(sym: Int) = KeyAction.SymAction(KeySym(sym))
            val right = arrow(FcitxKeyMapping.FcitxKey_Right)
            val left = arrow(FcitxKeyMapping.FcitxKey_Left)
            val up = arrow(FcitxKeyMapping.FcitxKey_Up)
            val down = arrow(FcitxKeyMapping.FcitxKey_Down)
            gesture(
                R.id.button_space,
                listOf(1 to 0, 0 to -1, -1 to 0, 0 to 1, 1 to -2),
                listOf(right, up, left, down, up, right, up)
            )
            gesture(
                R.id.button_mini_space,
                listOf(0 to 1, -1 to 0, 0 to -1, 1 to 0),
                listOf(down, left, up, right),
                finishWithShortMove = true
            )

            pref.setValue(false)
            shadowOf(Looper.getMainLooper()).idle()
            gesture(
                R.id.button_space, listOf(0 to 1), emptyList(),
                onRelease = listOf(release, KeyAction.CommitAction(configuredText), KeyAction.MacroConsumedAction)
            )
            gesture(
                R.id.button_space, emptyList(), emptyList(),
                onRelease = listOf(release, KeyAction.SymAction(KeySym(FcitxKeyMapping.FcitxKey_space)))
            )
            gesture(
                R.id.button_space, emptyList(), listOf(KeyAction.SpaceLongPressAction),
                holdMillis = prefs.longPressDelay.getValue() + 20L
            )
        } finally {
            pref.setValue(previous)
            prefs.spaceKeyLongPressBehavior.setValue(previousLongPress)
            controller.pause().stop().destroy()
        }
    }

    @Test fun anOrdinaryUpIsClickEligibleAndNotCancelled() {
        val h = harness()
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.touch(MotionEvent.ACTION_UP, 50f, 50f)
            assertEquals(true, h.upEvent?.clickEligible)
            assertEquals(false, h.upEvent?.cancelled)
            assertEquals(1, h.clicks)
        } finally {
            h.destroy()
        }
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun clearHintFitsTheKeyboardAndOnlyRespondsInsideItsDisplayedWidth() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            SplitKeyboardStateManager.init(activity)
            val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                fontScale = 2f
            })
            val rows = listOf(listOf(SpaceKey(percentWidth = 0.98f), BackspaceKey(percentWidth = 0.02f)))
            val keyboard = object : BaseKeyboard(context, ThemePreset.PixelLight, { rows }) {
                override fun currentLayoutSignature() = "backspace-clear-hint"
            }
            activity.setContentView(keyboard)
            keyboard.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY))
            keyboard.layout(0, 0, 360, 160)
            val key = keyboard.allViews.filterIsInstance<KeyView>().single { it.def.viewId == R.id.button_backspace }
            val bounds = Rect(0, 0, key.width, key.height)
            keyboard.offsetDescendantRectToMyCoords(key, bounds)
            key.onRepeatStartListener!!.invoke(key)
            val popup = ReflectionHelpers.getField<PopupWindow>(keyboard, "backspaceClearPopup")
            val offset = ReflectionHelpers.getField<Int>(keyboard, "backspaceClearPopupOffset")
            val label = popup.contentView as TextView
            assertEquals(1, label.maxLines)
            assertTrue(popup.width >= label.paint.measureText(label.text.toString()) + label.paddingLeft + label.paddingRight)
            label.measure(View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertTrue("弹窗应容纳大字号单行文字", popup.height >= label.measuredHeight)
            assertTrue(popup.width > key.width * 2)
            assertTrue(bounds.left + offset >= 0)
            assertTrue(bounds.left + offset + popup.width <= keyboard.width)

            key.onRepeatMoveListener!!.invoke(key, offset - 1f, -1f)
            assertSame(popup, ReflectionHelpers.getField<PopupWindow>(keyboard, "backspaceClearPopup"))
            key.onRepeatMoveListener!!.invoke(key, offset + 1f, 1f - popup.height)
            assertNull(ReflectionHelpers.getField<PopupWindow?>(keyboard, "backspaceClearPopup"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun slidingOutAndLongPressAreNotClickEligible() = withLongPressDelay {
        val slidOut = harness()
        try {
            slidOut.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            slidOut.touch(MotionEvent.ACTION_MOVE, 500f, 50f)
            slidOut.touch(MotionEvent.ACTION_UP, 500f, 50f)
            assertEquals(false, slidOut.upEvent?.clickEligible)
            assertEquals(0, slidOut.clicks)
        } finally {
            slidOut.destroy()
        }

        val held = harness()
        try {
            held.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            held.idle(350)
            held.touch(MotionEvent.ACTION_UP, 50f, 50f)
            assertEquals(1, held.longClicks)
            assertEquals(false, held.upEvent?.clickEligible)
            assertEquals(0, held.clicks)
        } finally {
            held.destroy()
        }
    }

    @Test fun actionCancelIsTerminatedAsCancelledAndIneligible() {
        val h = harness()
        try {
            h.touch(MotionEvent.ACTION_DOWN, 50f, 50f)
            h.touch(MotionEvent.ACTION_CANCEL, 50f, 50f)
            assertEquals(true, h.upEvent?.cancelled)
            assertEquals(false, h.upEvent?.clickEligible)
            assertEquals(0, h.clicks)
        } finally {
            h.destroy()
        }
    }
}
