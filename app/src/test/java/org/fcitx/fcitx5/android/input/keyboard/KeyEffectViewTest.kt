/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.keyboard

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeyEffectViewTest {
    @Test
    fun trailsSleepAtTheEndpointAndNewInputWakesThem() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val view = KeyEffectView(controller.get())
            controller.get().setContentView(view)
            view.layout(0, 0, 320, 180)
            val looper = shadowOf(Looper.getMainLooper())
            val batches = ReflectionHelpers.getField<ArrayDeque<Any>>(view, "batches")

            fun nextFrame(): Long = ReflectionHelpers.getField(view, "scheduledFrameAt")

            view.style = KeyEffectStyle.METEOR
            repeat(3) { view.onKeyHit(60f, 80f, 48f, 48f) }
            assertTrue(batches.isEmpty())
            assertEquals(Long.MAX_VALUE, nextFrame())
            view.onKeyHit(220f, 80f, 48f, 48f)
            val batch = batches.single()
            assertEquals(220f, ReflectionHelpers.getField<Float>(batch, "lastX"), 0f)
            val deadline = SystemClock.uptimeMillis() + 3000
            while (ReflectionHelpers.getField<Long>(batch, "reachEndAt") < 0 &&
                SystemClock.uptimeMillis() < deadline
            ) looper.idleFor(Duration.ofMillis(16))
            val heldAt = ReflectionHelpers.getField<Long>(batch, "reachEndAt")
            assertTrue("Trail must reach its endpoint", heldAt >= 0)
            assertEquals(heldAt + 500L, nextFrame())
            val lastFrame = ReflectionHelpers.getField<Long>(batch, "lastMoveAt")
            looper.idleFor(Duration.ofMillis(200))
            assertEquals(lastFrame, ReflectionHelpers.getField<Long>(batch, "lastMoveAt"))

            view.onKeyHit(260f, 100f, 48f, 48f)
            looper.idleFor(Duration.ofMillis(240))
            assertTrue(ReflectionHelpers.getField<Float>(batch, "headDist") > 160f)
            looper.idleFor(Duration.ofSeconds(3))
            assertTrue(batches.isEmpty())
            assertEquals(Long.MAX_VALUE, nextFrame())
            view.clear()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun renderedRippleMultipliesTheSelectedAlphaByTheFade() {
        fun maxPixelAlpha(view: KeyEffectView): Int {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val pixels = IntArray(view.width * view.height)
            bitmap.getPixels(pixels, 0, view.width, 0, 0, view.width, view.height)
            bitmap.recycle()
            return pixels.maxOf { Color.alpha(it) }
        }
        for (alpha in listOf(0, 127, 255)) {
            val key = effectView().apply {
                style = KeyEffectStyle.RIPPLE
                accentColor = Color.argb(alpha, 20, 110, 180)
            }
            key.onKeyHit(150f, 80f, 100f, 64f)
            ShadowSystemClock.advanceBy(Duration.ofMillis(180))
            // The ring is 1/4 through its fade.
            val expectedRing = (191 * alpha + 127) / 255
            assertTrue("Ripple alpha for $alpha", abs(maxPixelAlpha(key) - expectedRing) <= 1)
        }
    }

    @Test
    fun continuousTrailKeepsOnlyBoundedAndAlignedSegments() {
        val view = effectView().apply { style = KeyEffectStyle.METEOR }
        repeat(500) { index ->
            view.onKeyHit(20f + 50f * (index % 5), 50f, 48f, 48f)
        }
        val batches = ReflectionHelpers.getField<ArrayDeque<Any>>(view, "batches")
        val batch = batches.single()
        val chain = ReflectionHelpers.getField<Any>(batch, "chain")
        val segments = ReflectionHelpers.getField<List<Any>>(chain, "segments")
        assertEquals(32, segments.size)
        assertEquals(segments.size, ReflectionHelpers.getField<List<Any>>(batch, "segPlanStart").size)
        assertEquals(segments.size, ReflectionHelpers.getField<List<Any>>(batch, "segPlanDur").size)
        view.clear()
        assertTrue(batches.isEmpty())
    }

    private fun effectView() = KeyEffectView(RuntimeEnvironment.getApplication()).apply {
        layout(0, 0, 300, 160)
    }
}
