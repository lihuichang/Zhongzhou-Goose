/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.popup

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 弹窗键盘底部的指示三角必须在容器内部绘制。
 *
 * View 的绘制会被裁剪到自身边界，任何“画在容器外面”的实现（额外挂 View 到弹窗层、
 * 或者在本 View 底边之外画路径）在真机上都看不到，这个用例就是拦住这类回归。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PopupCaretRenderTest {

    @Test
    fun caretIsPaintedInsideTheContainer() {
        val values = Array(13) { "i$it" }
        val popup = PopupKeyboardUi(
            RuntimeEnvironment.getApplication(), ThemeManager.DefaultTheme,
            Rect(0, 0, 1080, 800), Rect(400, 500, 450, 550), radius = 0f,
            keyWidth = 50, keyHeight = 50, popupHeight = 50, keys = values, labels = values
        )
        val container = FrameLayout(RuntimeEnvironment.getApplication())
        container.addView(
            popup.root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1080, 800)
        val w = popup.root.width
        val h = popup.root.height
        val bmp = Bitmap.createBitmap(w + 40, h + 40, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.translate(20f, 20f)
        container.draw(canvas)
        val insidePainted = (0 until w).count { x -> bmp.getPixel(x + 20, 20 + h / 2) != 0 }
        val caretPainted = (0 until w).count { x -> bmp.getPixel(x + 20, 20 + h - 3) != 0 }
        assertTrue("popup rows not painted (root ${w}x$h)", insidePainted > 0)
        assertTrue("caret not painted inside container (root ${w}x$h)", caretPainted > 0)
    }
}
