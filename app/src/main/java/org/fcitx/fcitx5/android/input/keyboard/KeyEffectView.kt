/*
 * 「指尖生花」按键特效绘制层。
 *
 * 一个覆盖当前输入窗口内容的透明 View，由 InputView 持有。
 * 每次按键向它投递一个 KeyHit，它在 onDraw 里按当前样式绘制粒子，
 * 用 Choreographer 逐帧刷新，粒子寿命结束后自动停止调度。
 *
 * 全部为 Kotlin/Canvas 自绘：不触碰 native，不依赖 GPU 特殊能力。
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 单个粒子。所有样式共用这一套状态，靠样式参数决定绘制形态。
 */
private data class Particle(
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val size: Float,
    val bornAt: Long,
    val lifeMs: Long,
    val color: Int,
    val angle: Float,
    val spin: Float
)

/**
 * 一次按键产生的效果批次。同一批粒子共享起始时间与样式，便于统一淡出。
 *
 * 普通样式批次创建后状态不变；星轨（trail）批次是**单实例共用**的：
 * 特效存活期间每次按键不再新建批次，而是把新轨迹段追加到 [chain] 里，
 * 全程只有一条流星沿按键轨迹行进。
 */
private class HitBatch(
    val particles: List<Particle>,
    val style: KeyEffectStyle,
    val bornAt: Long,
    val durationMs: Long,
    /** 最新轨迹段的终点与起点，用于拼接下一段。 */
    var lastX: Float = 0f,
    var lastY: Float = 0f,
    var trailPrevX: Float = 0f,
    var trailPrevY: Float = 0f,
    /** 一次普通按键的宽度，作为拖尾长度与行进速度的标尺（4 个键宽） */
    var keyUnit: Float = 0f
) {
    /** trail 样式的轨迹链：多次按键的曲线段依次拼接，null = 普通批次 */
    var chain: TrailChain? = null

    /** trail 龙头已沿链走过的弧长（px） */
    var headDist = 0f

    /** trail 龙头到达链尾（最新落点）的时刻，-1 = 尚未到达 */
    var reachEndAt = -1L

    /** trail 淡出开始时刻，-1 = 未开始 */
    var fadeStartAt = -1L

    /** 批次移除时刻：普通批次 = bornAt + durationMs；trail 由淡出进度决定 */
    var expireAt: Long = bornAt + durationMs

    /** trail 上一帧时刻，用于计算行进增量 */
    var lastMoveAt = bornAt

    /**
     * 每段轨迹的「计划行进」参数：segPlanStart[i] 是第 i 段计划出发时刻
     * （落键 + 起步延迟），segPlanDur[i] 是这段计划走完的时长。
     * 龙头的目标位置由计划表驱动：每段固定 TRAIL_TRAVEL_MS 走完，
     * 所以无论两键相距多远，段内的行进节奏都和上一版一致。
     */
    val segPlanStart = ArrayList<Long>()
    val segPlanDur = ArrayList<Float>()
}

/**
 * 星轨轨迹：把「上上次 → 上次 → 本次」三个落点拟合成三次贝塞尔并等距采样，
 * 取点时按弧长插值，保证龙头和拖尾沿曲线按真实长度移动，而不是按参数跑。
 */
private class MeteorCurve(
    private val xs: FloatArray,
    private val ys: FloatArray,
    private val distances: FloatArray
) {
    val length: Float get() = distances[distances.size - 1]

    private fun segment(dist: Float): Int {
        val v = dist.coerceIn(0f, length)
        var lo = 0
        var hi = distances.size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (distances[mid] <= v) lo = mid else hi = mid
        }
        return lo
    }

    fun pointAt(dist: Float, out: FloatArray) {
        val v = dist.coerceIn(0f, length)
        val lo = segment(v)
        val hi = (lo + 1).coerceAtMost(distances.size - 1)
        val span = distances[hi] - distances[lo]
        val f = if (span <= 0f) 0f else (v - distances[lo]) / span
        out[0] = xs[lo] + (xs[hi] - xs[lo]) * f
        out[1] = ys[lo] + (ys[hi] - ys[lo]) * f
    }
}

/**
 * 轨迹链：多次按键各自拟合出的 [MeteorCurve] 段按顺序拼接成一条长曲线。
 * 取点时传「全局弧长」，链内定位到对应段再做段内插值。
 * 段间切线天然连续（每段起点切线沿上一段方向），所以龙头跨段不会出现折角。
 */
private class TrailChain {
    private val segments = ArrayList<MeteorCurve>()
    /** 每段在链上的全局起点弧长 */
    private val starts = ArrayList<Float>()

    /** 链总长（px） */
    var length = 0f
        private set

    /** 第 [index] 段在链上的全局起点弧长 */
    fun startAt(index: Int): Float = starts[index]

    /** 第 [index] 段自身的长度 */
    fun lengthAt(index: Int): Float =
        if (index == segments.size - 1) length - starts[index]
        else starts[index + 1] - starts[index]

    /** 追加一段曲线到链尾。 */
    fun append(seg: MeteorCurve) {
        starts.add(length)
        length += seg.length
        segments.add(seg)
    }

    /** 定位全局弧长所在的段索引（段顺序拼接，线性找最后一个 starts[i] <= d 的段） */
    private fun locate(d: Float): Int {
        var idx = 0
        for (i in segments.indices) {
            if (starts[i] <= d + 0.001f) idx = i else break
        }
        return idx
    }

    /** Rebase distances and discard the same prefix from the caller's timing arrays. */
    fun trimHistory(visibleTail: Float, maxSegments: Int): Pair<Int, Float> {
        val count = maxOf(locate(visibleTail), segments.size - maxSegments)
        if (count == 0) return 0 to 0f
        val offset = starts[count]
        segments.subList(0, count).clear()
        starts.subList(0, count).clear()
        for (i in starts.indices) starts[i] -= offset
        length -= offset
        return count to offset
    }

    fun pointAt(dist: Float, out: FloatArray) {
        val d = dist.coerceIn(0f, length)
        val i = locate(d)
        segments[i].pointAt(d - starts[i], out)
    }
}

class KeyEffectView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs), Choreographer.FrameCallback {

    init {
        // 特效层置于所有按键之上，但必须让触摸穿透到下面的按键。
        // View 默认 clickable/focusable 均为 false，这里显式声明避免以后被主题代码改动。
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = INVISIBLE
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val wavePath = Path()
    private val trailPath = Path()

    private val scratchPoint = FloatArray(2)
    private val scratchTail = FloatArray(2)
    private val scratchHead = FloatArray(2)

    private val batches = ArrayDeque<HitBatch>()
    private var scheduledFrameAt = NO_FRAME
    private var speedFactor = 1.0f
    private var density = 1.0f

    /** 上一次按键中心，星轨的起点 */
    private var lastHitX = Float.NaN
    private var lastHitY = Float.NaN

    /** 上上次按键中心，用来把两段折线之间的拐角抹圆 */
    private var prevHitX = Float.NaN
    private var prevHitY = Float.NaN

    /** 当前生效样式，由外部（偏好设置）设置。 */
    var style: KeyEffectStyle = KeyEffectStyle.OFF

    /** 特效主色，跟随主题强调色。 */
    var accentColor: Int = Color.WHITE

    /** 动画速度倍率，越大越快。 */
    fun setSpeed(factor: Float) {
        speedFactor = factor.coerceIn(0.3f, 3f)
    }

    /** 粒子密度倍率。 */
    fun setDensity(factor: Float) {
        density = factor.coerceIn(0.3f, 2f)
    }

    /**
     * 按键触发入口。坐标是相对本 View 的按键中心点。
     */
    fun onKeyHit(centerX: Float, centerY: Float, keyWidth: Float, keyHeight: Float) {
        if (style == KeyEffectStyle.OFF || Color.alpha(accentColor) == 0) return
        val effective = if (style == KeyEffectStyle.RANDOM) {
            KeyEffectStyle.randomDrawable()
        } else {
            style
        }
        val now = SystemClock.uptimeMillis()
        val trailStyle = effective == KeyEffectStyle.METEOR

        if (trailStyle) {
            // 星轨：全程只养一条。特效还活着就把本次按键作为新轨迹段
            // 追加到现有批次上（龙头沿链继续追），淡出中也会被拉回来继续飞；
            // 完全没有活跃批次（首次按键或上一条已淡出）才新建。
            val existing = batches.lastOrNull { it.style == effective && it.chain != null }
            if (lastHitX.isNaN()) {
                recordHitPoint(centerX, centerY)
                return
            }
            val dx = centerX - (existing?.lastX ?: lastHitX)
            val dy = centerY - (existing?.lastY ?: lastHitY)
            if (dx * dx + dy * dy < MIN_TRAIL_LENGTH * MIN_TRAIL_LENGTH) {
                if (existing != null && existing.reachEndAt >= 0) {
                    val wasFading = existing.fadeStartAt >= 0
                    existing.reachEndAt = now
                    existing.fadeStartAt = -1L
                    existing.expireAt = Long.MAX_VALUE
                    if (wasFading) scheduleFrame()
                }
                return
            }
            if (existing != null) {
                appendTrailSegment(existing, centerX, centerY, keyWidth, keyHeight, now)
                scheduleFrame()
            } else {
                startTrailBatch(effective, centerX, centerY, keyWidth, keyHeight, now)
                scheduleFrame(now + TRAIL_START_DELAY_MS)
            }
            recordHitPoint(centerX, centerY)
            return
        }

        val life = (BASE_LIFE_MS / speedFactor).toLong()
        val particles = buildParticles(effective, centerX, centerY, keyWidth, keyHeight, now, life)
        if (particles.isEmpty()) return
        // 普通样式没有轨迹概念，直接以本次落点为中心爆炸
        batches.addLast(
            HitBatch(particles, effective, now, life, keyUnit = trailKeyUnit(keyWidth, keyHeight))
        )
        if (batches.size > MAX_BATCHES) batches.removeFirst()
        recordHitPoint(centerX, centerY)
        scheduleFrame()
    }

    /** 拖尾长度与行进速度用「普通键宽」作标尺：宽键（空格/回车）不放大标尺 */
    private fun trailKeyUnit(keyWidth: Float, keyHeight: Float): Float =
        min(keyWidth, keyHeight * 1.35f).coerceAtLeast(1f)

    /** 记录全局落点历史：lastHit 是上一次按键，prevHit 是上上次（用于曲线拐角圆滑） */
    private fun recordHitPoint(centerX: Float, centerY: Float) {
        prevHitX = lastHitX
        prevHitY = lastHitY
        lastHitX = centerX
        lastHitY = centerY
    }

    /**
     * 新建一条 trail 批次（一条流星）。
     * 首段曲线 = 全局「上上次 → 上次 → 本次」三个落点，龙头从链头开始行进。
     */
    private fun startTrailBatch(
        effective: KeyEffectStyle,
        centerX: Float,
        centerY: Float,
        keyWidth: Float,
        keyHeight: Float,
        now: Long
    ) {
        val life = (METEOR_LIFE_MS / speedFactor).toLong()
        val particles = buildParticles(effective, centerX, centerY, keyWidth, keyHeight, now, life)
        if (particles.isEmpty()) return
        val originX = lastHitX
        val originY = lastHitY
        val prevX = if (prevHitX.isNaN()) originX else prevHitX
        val prevY = if (prevHitY.isNaN()) originY else prevHitY
        val keyUnit = trailKeyUnit(keyWidth, keyHeight)
        val seg = buildMeteorCurve(prevX, prevY, originX, originY, centerX, centerY)
        val batch = HitBatch(
            particles, effective, now, life,
            centerX, centerY, originX, originY, keyUnit
        ).apply {
            chain = TrailChain().also { it.append(seg) }
            expireAt = Long.MAX_VALUE   // trail 的移除时刻由淡出进度决定
            // 首段计划：落键 + 起步延迟出发，TRAIL_TRAVEL_MS 走完
            segPlanStart.add(now + TRAIL_START_DELAY_MS)
            segPlanDur.add(TRAIL_TRAVEL_MS / speedFactor)
        }
        batches.addLast(batch)
        if (batches.size > MAX_BATCHES) batches.removeFirst()
    }

    /**
     * 把本次按键落点追加为活跃 trail 批次的新轨迹段。
     * 新段三点 =（上一段起点, 上一段终点, 本次落点），段间切线连续；
     * 新段计划固定 TRAIL_TRAVEL_MS 走完（与首段节奏一致），
     * 若批次正在淡出，取消淡出让流星继续追。
     */
    private fun appendTrailSegment(
        batch: HitBatch,
        centerX: Float,
        centerY: Float,
        keyWidth: Float,
        keyHeight: Float,
        now: Long
    ) {
        val chain = batch.chain ?: return
        val seg = buildMeteorCurve(batch.trailPrevX, batch.trailPrevY, batch.lastX, batch.lastY, centerX, centerY)
        chain.append(seg)
        batch.segPlanStart.add(now + TRAIL_START_DELAY_MS)
        batch.segPlanDur.add(TRAIL_TRAVEL_MS / speedFactor)
        batch.trailPrevX = batch.lastX
        batch.trailPrevY = batch.lastY
        batch.lastX = centerX
        batch.lastY = centerY
        batch.keyUnit = trailKeyUnit(keyWidth, keyHeight)
        val tail = (batch.headDist - batch.keyUnit * METEOR_TAIL_KEY_WIDTHS).coerceAtLeast(0f)
        val (discarded, offset) = chain.trimHistory(tail, MAX_TRAIL_SEGMENTS)
        if (discarded > 0) {
            batch.segPlanStart.subList(0, discarded).clear()
            batch.segPlanDur.subList(0, discarded).clear()
            batch.headDist = (batch.headDist - offset).coerceAtLeast(0f)
        }
        if (batch.reachEndAt >= 0) batch.lastMoveAt = now
        batch.reachEndAt = -1L
        batch.fadeStartAt = -1L
        batch.expireAt = Long.MAX_VALUE
    }

    /**
     * 用三个落点拟合一段三次贝塞尔并等距采样。
     * 起点切线沿「上上次 → 上次」方向，终点切线沿「上次 → 本次」方向，
     * 相邻两段的切线因此在共用落点处连续，连续按键就不会出现折角。
     */
    private fun buildMeteorCurve(
        prevX: Float,
        prevY: Float,
        originX: Float,
        originY: Float,
        endX: Float,
        endY: Float
    ): MeteorCurve {
        val segX = endX - originX
        val segY = endY - originY
        val segLen = hypot(segX, segY)
        val beforeX = originX - prevX
        val beforeY = originY - prevY
        val beforeLen = hypot(beforeX, beforeY)

        // 起点控制点：沿上一段方向伸出；第一次按键时退化到起点
        var c1x = originX
        var c1y = originY
        if (beforeLen > 0.5f && segLen > 0.5f) {
            val reach = min(beforeLen, segLen) * CURVE_CONTROL_RATIO
            c1x = originX + beforeX / beforeLen * reach
            c1y = originY + beforeY / beforeLen * reach
        }
        // 终点控制点：沿本段方向回退，保证与下一段起始切线衔接
        val c2x = endX - segX * CURVE_CONTROL_RATIO
        val c2y = endY - segY * CURVE_CONTROL_RATIO

        val xs = FloatArray(METEOR_CURVE_SAMPLES + 1)
        val ys = FloatArray(METEOR_CURVE_SAMPLES + 1)
        val distances = FloatArray(METEOR_CURVE_SAMPLES + 1)
        var lastX = originX
        var lastY = originY
        var total = 0f
        for (i in 0..METEOR_CURVE_SAMPLES) {
            val u = i / METEOR_CURVE_SAMPLES.toFloat()
            val v = 1f - u
            val b0 = v * v * v
            val b1 = 3f * v * v * u
            val b2 = 3f * v * u * u
            val b3 = u * u * u
            val x = b0 * originX + b1 * c1x + b2 * c2x + b3 * endX
            val y = b0 * originY + b1 * c1y + b2 * c2y + b3 * endY
            if (i > 0) total += hypot(x - lastX, y - lastY)
            xs[i] = x
            ys[i] = y
            distances[i] = total
            lastX = x
            lastY = y
        }
        return MeteorCurve(xs, ys, distances)
    }

    private fun buildParticles(
        style: KeyEffectStyle,
        cx: Float,
        cy: Float,
        kw: Float,
        kh: Float,
        now: Long,
        life: Long
    ): List<Particle> {
        val r = Random(now.toInt() xor cx.toInt() xor cy.toInt())
        val scale = max(kw, kh)
        fun p(
            x: Float, y: Float, vx: Float, vy: Float, size: Float,
            color: Int = accentColor, angle: Float = 0f, spin: Float = 0f,
            lifeMul: Float = 1f
        ) = Particle(
            x, y, vx, vy, size, now, (life * lifeMul).toLong(), color, angle, spin
        )

        return when (style) {
            KeyEffectStyle.FINGER_FLOWER -> {
                // 花瓣从按键中心向外旋开
                val count = (10 * density).toInt()
                (0 until count).map { i ->
                    val a = (i / count.toFloat()) * 2f * PI_F + r.nextFloat() * 0.4f
                    val sp = scale * (0.6f + r.nextFloat() * 0.6f)
                    p(cx, cy, cos(a.toDouble()).toFloat() * sp, sin(a.toDouble()).toFloat() * sp, scale * (0.10f + r.nextFloat() * 0.06f),
                        angle = a, spin = (if (r.nextBoolean()) 1 else -1) * 0.008f)
                }
            }

            KeyEffectStyle.INK_WASH -> {
                // 水墨：几团缓慢扩散的淡墨
                val count = (5 * density).toInt()
                (0 until count).map { i ->
                    val a = i / count.toFloat() * 2f * PI_F
                    p(cx, cy, cos(a.toDouble()).toFloat() * scale * 0.25f, sin(a.toDouble()).toFloat() * scale * 0.25f,
                        scale * (0.20f + r.nextFloat() * 0.15f), lifeMul = 1.5f)
                }
            }

            KeyEffectStyle.RIPPLE -> {
                // 涟漪：一个扩散的圆（用单粒子半径表达）
                listOf(p(cx, cy, 0f, 0f, scale * 1.2f, lifeMul = 1.3f))
            }

            KeyEffectStyle.HEARTBEAT -> {
                // 心有灵犀：几颗心形上浮
                val count = (5 * density).toInt()
                (0 until count).map {
                    p(
                        cx + (r.nextFloat() - 0.5f) * kw,
                        cy + (r.nextFloat() - 0.5f) * kh,
                        (r.nextFloat() - 0.5f) * scale * 0.3f,
                        -scale * (0.2f + r.nextFloat() * 0.3f),
                        scale * (0.12f + r.nextFloat() * 0.08f)
                    )
                }
            }

            KeyEffectStyle.METEOR -> {
                // 星轨：单个粒子代表头部，实际轨迹由 drawMeteor 绘制
                listOf(p(cx, cy, 0f, 0f, scale * 0.16f))
            }

            KeyEffectStyle.OFF, KeyEffectStyle.RANDOM -> emptyList()
        }
    }

    private fun scheduleFrame(at: Long = NEXT_VSYNC) {
        if (!isAttachedToWindow || at >= scheduledFrameAt) return
        val clock = Choreographer.getInstance()
        if (scheduledFrameAt != NO_FRAME) clock.removeFrameCallback(this)
        scheduledFrameAt = at
        if (at == NEXT_VSYNC) clock.postFrameCallback(this)
        else clock.postFrameCallbackDelayed(this, (at - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    override fun doFrame(frameTimeNanos: Long) {
        scheduledFrameAt = NO_FRAME
        val now = SystemClock.uptimeMillis()
        var nextFrame = NO_FRAME
        val iter = batches.iterator()
        while (iter.hasNext()) {
            val batch = iter.next()
            val chain = batch.chain
            val next = if (chain == null) NEXT_VSYNC else advanceTrail(batch, chain, now)
            if (now >= batch.expireAt) iter.remove() else nextFrame = minOf(nextFrame, next)
        }
        if (nextFrame != NO_FRAME) {
            visibility = VISIBLE
            invalidate()
            scheduleFrame(nextFrame)
        } else {
            visibility = INVISIBLE
        }
    }

    /**
     * trail 批次的逐帧推进：龙头目标位置由「每段计划行进」驱动——
     * 每段固定 [TRAIL_TRAVEL_MS] 毫秒（smoothstep，起步慢靠站慢）走完自己那段，
     * 因此 AB、BC 任何相邻两键之间的行进节奏都与上一版单段一致；
     * 快速连按导致龙头落后于计划时，按 [TRAIL_CATCH_UP_MS] 的收敛节奏加速追上，
     * 既不瞬移也不会永远追不上。到达链尾（最新落点）后原地等待 [TRAIL_IDLE_MS]，
     * 期间落新键会继续追（见 appendTrailSegment），等满仍无新落点才开始淡出。
     */
    private fun advanceTrail(batch: HitBatch, chain: TrailChain, now: Long): Long {
        // 帧间隔上限 100ms：长时间掉帧（切后台等）不让龙头瞬移
        val dt = (now - batch.lastMoveAt).coerceAtMost(100L)
        batch.lastMoveAt = now
        if (batch.fadeStartAt >= 0) return NEXT_VSYNC
        if (batch.reachEndAt < 0) {
            val last = batch.segPlanStart.lastIndex
            val start = batch.segPlanStart[last]
            if (now < start && batch.headDist >= chain.startAt(last)) return start
            val plan = trailPlanDist(batch, now)
            val gap = plan - batch.headDist
            if (gap > 0f) {
                val step = maxOf(gap * dt / TRAIL_CATCH_UP_MS, batch.keyUnit / 1000f * dt)
                batch.headDist = (batch.headDist + step).coerceAtMost(plan)
            }
            if (batch.headDist < chain.length - 0.5f) return NEXT_VSYNC
            batch.headDist = chain.length
            batch.reachEndAt = now
        }
        val fadeAt = batch.reachEndAt + TRAIL_IDLE_MS
        if (now < fadeAt) return fadeAt
        batch.fadeStartAt = fadeAt
        batch.expireAt = fadeAt + TRAIL_FADE_MS
        return NEXT_VSYNC
    }

    /**
     * 龙头在 now 时刻的「计划弧长」：取最近一段已到出发时间的轨迹段，
     * 段内用 smoothstep（与上一版同款缓动）从段起点推进到段终点。
     * 全部段尚未出发时返回 0。
     */
    private fun trailPlanDist(batch: HitBatch, now: Long): Float {
        val chain = batch.chain ?: return 0f
        var idx = -1
        for (i in batch.segPlanStart.indices) {
            if (batch.segPlanStart[i] <= now) idx = i else break
        }
        if (idx < 0) return 0f
        val dur = batch.segPlanDur[idx].coerceAtLeast(1f)
        val u = ((now - batch.segPlanStart[idx]) / dur).coerceIn(0f, 1f)
        val eased = u * u * (3f - 2f * u)
        return chain.startAt(idx) + eased * chain.lengthAt(idx)
    }

    /** trail 批次当前淡出系数：未开始淡出为 1，淡出完成后为 0 */
    private fun trailFade(batch: HitBatch, now: Long): Float =
        if (batch.fadeStartAt < 0) {
            1f
        } else {
            (1f - (now - batch.fadeStartAt) / TRAIL_FADE_MS.toFloat()).coerceIn(0f, 1f)
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        for (batch in batches) {
            when (batch.style) {
                // trail 样式：位置/淡出由 advanceTrail 维护，直接画
                KeyEffectStyle.METEOR -> drawMeteor(canvas, batch, now)
                else -> {
                    val elapsed = now - batch.bornAt
                    val t = (elapsed.toFloat() / batch.durationMs).coerceIn(0f, 1f)
                    val alpha = ((1f - t) * 255f).toInt().coerceIn(0, 255)
                    when (batch.style) {
                        KeyEffectStyle.RIPPLE -> drawRipple(canvas, batch, t, alpha)
                        KeyEffectStyle.HEARTBEAT -> drawHearts(canvas, batch, t, alpha)
                        KeyEffectStyle.INK_WASH -> drawInk(canvas, batch, t, alpha)
                        else -> drawParticles(canvas, batch, t, alpha)
                    }
                }
            }
        }
    }

    private fun particleEase(t: Float): Float = 1f - (1f - t) * (1f - t)

    private fun modulatedAlpha(color: Int, alpha: Int): Int = (Color.alpha(color) * alpha + 127) / 255

    private fun colorAlpha(base: Int, alpha: Int): Int =
        Color.argb(modulatedAlpha(base, alpha), Color.red(base), Color.green(base), Color.blue(base))

    private fun drawParticles(canvas: Canvas, batch: HitBatch, t: Float, alpha: Int) {
        paint.style = Paint.Style.FILL
        val ease = particleEase(t)
        val a = (alpha * (1f - t * 0.3f)).toInt().coerceIn(0, 255)
        for (p in batch.particles) {
            val x = p.x + p.vx * ease
            val y = p.y + p.vy * ease
            paint.color = colorAlpha(p.color, a)
            val sz = p.size * (1f - t * 0.5f)
            when (batch.style) {
                KeyEffectStyle.FINGER_FLOWER -> {
                    // 椭圆花瓣，绕出生角度旋转
                    canvas.save()
                    canvas.translate(x, y)
                    canvas.rotate((p.angle + p.spin * t * 100f).toDegrees())
                    canvas.drawOval(-sz, -sz * 0.45f, sz, sz * 0.45f, paint)
                    canvas.restore()
                }

                else -> canvas.drawCircle(x, y, sz * 0.5f, paint)
            }
        }
    }

    private fun drawRipple(canvas: Canvas, batch: HitBatch, t: Float, alpha: Int) {
        val p = batch.particles.first()
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = max(2f, p.size * 0.04f)
        strokePaint.color = colorAlpha(p.color, alpha)
        val radius = p.size * t
        canvas.drawCircle(p.x, p.y, radius, strokePaint)
        strokePaint.color = colorAlpha(p.color, alpha / 2)
        canvas.drawCircle(p.x, p.y, radius * 0.6f, strokePaint)
    }

    private fun drawHearts(canvas: Canvas, batch: HitBatch, t: Float, alpha: Int) {
        paint.style = Paint.Style.FILL
        val ease = particleEase(t)
        for (p in batch.particles) {
            val x = p.x + p.vx * ease
            val y = p.y + p.vy * ease
            paint.color = colorAlpha(p.color, alpha)
            val s = p.size * 0.5f
            // 用两个圆 + 一个三角形拼心形
            canvas.drawCircle(x - s * 0.45f, y - s * 0.25f, s * 0.5f, paint)
            canvas.drawCircle(x + s * 0.45f, y - s * 0.25f, s * 0.5f, paint)
            wavePath.reset()
            wavePath.moveTo(x - s, y - s * 0.05f)
            wavePath.lineTo(x + s, y - s * 0.05f)
            wavePath.lineTo(x, y + s)
            wavePath.close()
            canvas.drawPath(wavePath, paint)
        }
    }

    private fun drawInk(canvas: Canvas, batch: HitBatch, t: Float, alpha: Int) {
        paint.style = Paint.Style.FILL
        val ease = particleEase(t)
        for (p in batch.particles) {
            val x = p.x + p.vx * ease
            val y = p.y + p.vy * ease
            paint.color = colorAlpha(p.color, (alpha * 0.45f).toInt().coerceIn(0, 255))
            canvas.drawCircle(x, y, p.size * (0.5f + t), paint)
        }
    }

    /**
     * 星轨：保留原来的流星观感（渐变尾焰 + 发光头部），
     * 拖尾同样按 4 个普通键宽封顶，沿轨迹链飞行；到达最新落点后等待新落点，
     * 等满仍无新键才整体淡出，期间新按键会让流星继续追。
     */
    private fun drawMeteor(canvas: Canvas, batch: HitBatch, now: Long) {
        val p = batch.particles.first()
        val chain = batch.chain ?: return
        if (chain.length < MIN_TRAIL_LENGTH) return

        val fade = trailFade(batch, now)
        if (fade <= 0f) return

        val headDist = batch.headDist
        // 拖尾长度上限：4 个普通键宽；不足 4 键宽的距离整段都是尾焰
        val tailDist = (headDist - batch.keyUnit * METEOR_TAIL_KEY_WIDTHS).coerceAtLeast(0f)
        val tailLength = headDist - tailDist
        if (tailLength < 1f) return

        chain.pointAt(tailDist, scratchTail)
        chain.pointAt(headDist, scratchHead)
        val baseAlpha = (255f * fade).toInt().coerceIn(0, 255)
        val width = max(3f, p.size * 0.55f)
        val color = p.color

        // 尾焰沿曲线采样后连成路径，用「透明 → 亮色」的渐变描边
        val segments = (tailLength / 6f).toInt().coerceIn(8, 48)
        trailPath.reset()
        trailPath.moveTo(scratchTail[0], scratchTail[1])
        for (i in 1..segments) {
            chain.pointAt(tailDist + tailLength * i / segments, scratchPoint)
            trailPath.lineTo(scratchPoint[0], scratchPoint[1])
        }
        strokePaint.shader = null
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = width
        strokePaint.alpha = 255
        strokePaint.shader = LinearGradient(
            scratchTail[0], scratchTail[1], scratchHead[0], scratchHead[1],
            colorAlpha(color, 0),
            colorAlpha(color, baseAlpha),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(trailPath, strokePaint)
        strokePaint.shader = null

        // 外圈光晕 + 白色核心，像一颗流星头
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = colorAlpha(color, (baseAlpha * 0.3f).toInt().coerceIn(0, 255))
        canvas.drawCircle(scratchHead[0], scratchHead[1], width * 1.35f, paint)
        paint.color = colorAlpha(Color.WHITE, modulatedAlpha(color, (baseAlpha * 0.9f).toInt()))
        canvas.drawCircle(scratchHead[0], scratchHead[1], width * 0.45f, paint)
    }

    private fun Float.toDegrees(): Float = (this * 180f / PI_F)

    /** Drop all visual state at the editor and window boundaries. */
    fun clear() {
        if (scheduledFrameAt != NO_FRAME) {
            Choreographer.getInstance().removeFrameCallback(this)
            scheduledFrameAt = NO_FRAME
        }
        batches.clear()
        lastHitX = Float.NaN
        lastHitY = Float.NaN
        prevHitX = Float.NaN
        prevHitY = Float.NaN
        visibility = INVISIBLE
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val NEXT_VSYNC = 0L
        private const val NO_FRAME = Long.MAX_VALUE
        private const val MIN_TRAIL_LENGTH = 2f
        private const val PI_F = 3.1415927f
        private const val BASE_LIFE_MS = 720L
        private const val MAX_BATCHES = 12
        /** 星轨粒子寿命标尺（仅用于粒子尺寸/相位，行进与淡出走 trail 常量） */
        private const val METEOR_LIFE_MS = 1000L
        /** trail 起步延迟：落键后先停一下再出发（与上一版一致） */
        private const val TRAIL_START_DELAY_MS = 80L
        /** trail 每段轨迹的计划行进时长：与上一版「600ms smoothstep 走完一段」同款节奏 */
        private const val TRAIL_TRAVEL_MS = 600f
        /** trail 龙头落后于计划时的追赶收敛时间（毫秒）：越小追得越急 */
        private const val TRAIL_CATCH_UP_MS = 220f
        /** trail 抵达最新落点后等待新落点的时间，超时才开始淡出 */
        private const val TRAIL_IDLE_MS = 500L
        /** trail 淡出时长 */
        private const val TRAIL_FADE_MS = 450L
        /** 拖尾长度上限（普通键宽的倍数）：超过这个距离的跳跃，拖尾也不会再拉长 */
        private const val METEOR_TAIL_KEY_WIDTHS = 4f
        private const val MAX_TRAIL_SEGMENTS = 32
        /** 贝塞尔曲线采样段数，越大拐角越顺、开销越大 */
        private const val METEOR_CURVE_SAMPLES = 40
        /** 控制点相对段长的比例，0.35 左右拐角圆弧自然且不会甩出去 */
        private const val CURVE_CONTROL_RATIO = 0.35f
    }
}
