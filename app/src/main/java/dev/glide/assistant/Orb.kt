package dev.glide.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.math.sin

/**
 * A JARVIS-style holographic orb: a glowing core, segmented rings spinning in opposite
 * directions, and a tick ring. Speed, brightness and core size follow the assistant's state
 * and, while listening, the loudness of your voice.
 */
class Orb(ctx: Context) : View(ctx) {

    enum class Mode { IDLE, LOADING, LISTENING, THINKING, ACTING, SLEEPING, HAPPY }

    var mode = Mode.LOADING
        set(v) { field = v; invalidate() }

    /** Classic JARVIS look (glowing core) instead of the cute face. */
    var classic = false
        set(v) { field = v; invalidate() }

    /** 0..1 microphone loudness, eased. */
    private var level = 0f
    private var targetLevel = 0f
    fun setLevel(v: Float) { targetLevel = v.coerceIn(0f, 1f) }

    private var t = 0f // seconds
    private var lastFrame = 0L
    private val clock = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener {
            val now = System.nanoTime()
            val dt = if (lastFrame == 0L) 0f else (now - lastFrame) / 1e9f
            lastFrame = now
            t += dt * speed()
            level += (targetLevel - level) * 0.25f
            invalidate()
        }
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    init { setLayerType(LAYER_TYPE_HARDWARE, null) }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); lastFrame = 0L; clock.start() }
    override fun onDetachedFromWindow() { clock.cancel(); super.onDetachedFromWindow() }

    private fun speed() = when (mode) {
        Mode.IDLE -> 0.35f
        Mode.LOADING -> 0.8f
        Mode.LISTENING -> 0.9f
        Mode.THINKING -> 2.6f
        Mode.ACTING -> 1.6f
        Mode.SLEEPING -> 0.05f
        Mode.HAPPY -> 1.0f
    }

    private fun color() = when (mode) {
        Mode.LOADING, Mode.SLEEPING -> DIM
        Mode.ACTING, Mode.HAPPY -> ICE
        else -> CYAN
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f
        val col = color()
        val breathe = 0.5f + 0.5f * sin(t * 2.2f)

        // Soft outer glow.
        val glowAlpha = when (mode) {
            Mode.IDLE -> 70 + (40 * breathe).toInt()
            Mode.LISTENING -> 90 + (150 * level).toInt()
            else -> 130
        }
        fill.shader = RadialGradient(cx, cy, r, intArrayOf(withAlpha(col, glowAlpha), withAlpha(col, 0)), floatArrayOf(0.35f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r, fill)
        fill.shader = null

        // Dark lens behind the rings so it reads on any wallpaper.
        fill.color = 0xE6081420.toInt()
        c.drawCircle(cx, cy, r * 0.74f, fill)

        // Outer tick ring, slowly rotating.
        stroke.color = withAlpha(col, 150); stroke.strokeWidth = r * 0.035f
        c.save(); c.rotate(t * 20f, cx, cy)
        for (i in 0 until 48) {
            val len = if (i % 4 == 0) 0.09f else 0.045f
            c.drawLine(cx, cy - r * 0.72f, cx, cy - r * (0.72f - len), stroke)
            c.rotate(7.5f, cx, cy)
        }
        c.restore()

        // Segmented ring, clockwise.
        stroke.color = col; stroke.strokeWidth = r * 0.07f
        arcRing(c, cx, cy, r * 0.56f, t * 90f, 3, 70f)

        // Thin inner ring, counter-clockwise, longer gaps.
        stroke.color = withAlpha(col, 200); stroke.strokeWidth = r * 0.035f
        arcRing(c, cx, cy, r * 0.44f, -t * 140f, 2, 120f)

        if (classic) {
            // Classic JARVIS: a glowing core that pulses with your voice and spins faster while thinking.
            val core = when (mode) {
                Mode.LISTENING -> 0.16f + 0.16f * level
                Mode.THINKING -> 0.18f + 0.04f * sin(t * 9f)
                Mode.ACTING, Mode.HAPPY -> 0.22f
                Mode.SLEEPING -> 0.09f
                else -> 0.16f + 0.03f * breathe
            }
            fill.shader = RadialGradient(cx, cy, r * core * 1.6f, intArrayOf(Color.WHITE, col, withAlpha(col, 0)), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r * core * 1.6f, fill)
            fill.shader = null
            return
        }

        // Cute: a soft glow with a friendly face on top.
        val glow = when (mode) {
            Mode.LISTENING -> 0.30f + 0.18f * level
            Mode.THINKING -> 0.30f + 0.04f * sin(t * 9f)
            Mode.SLEEPING -> 0.18f
            else -> 0.30f + 0.03f * breathe
        }
        fill.shader = RadialGradient(cx, cy, r * glow * 1.7f, intArrayOf(withAlpha(col, if (mode == Mode.SLEEPING) 70 else 170), withAlpha(col, 0)), floatArrayOf(0.2f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * glow * 1.7f, fill)
        fill.shader = null

        drawFace(c, cx, cy, r)
    }

    /** Two friendly eyes: they blink, glance around, widen when listening, squint when thinking, smile when done, close to sleep. */
    private fun drawFace(c: Canvas, cx: Float, cy: Float, r: Float) {
        val now = SystemClock.uptimeMillis()
        val eyeDx = r * 0.17f
        val eyeW = r * 0.085f
        val baseH = r * 0.17f
        val ey = cy - r * 0.01f
        fill.color = Color.WHITE
        stroke.color = Color.WHITE; stroke.strokeWidth = r * 0.055f

        // Blink every ~4 s for 150 ms (a double blink now and then).
        val cycle = now % 4300L
        val blink = when {
            cycle in 0..150 -> 1f - kotlin.math.abs(cycle - 75) / 75f
            (now / 4300L) % 4 == 3L && cycle in 330..470 -> 1f - kotlin.math.abs(cycle - 400) / 70f
            else -> 0f
        }
        when (mode) {
            Mode.SLEEPING -> {
                stroke.color = withAlpha(Color.WHITE, 170)
                for (sx in intArrayOf(-1, 1)) c.drawLine(cx + sx * eyeDx - eyeW, ey + r * 0.02f, cx + sx * eyeDx + eyeW, ey + r * 0.02f, stroke)
                drawZs(c, cx + r * 0.38f, cy - r * 0.28f, r, now)
            }
            Mode.HAPPY, Mode.ACTING -> {
                // ^ ^ happy arcs
                for (sx in intArrayOf(-1, 1)) {
                    oval.set(cx + sx * eyeDx - eyeW * 1.2f, ey - baseH * 0.2f, cx + sx * eyeDx + eyeW * 1.2f, ey + baseH * 0.9f)
                    c.drawArc(oval, 200f, 140f, false, stroke)
                }
            }
            Mode.THINKING -> {
                // squinting eyes that look side to side, plus bouncing dots
                val look = sin(now / 260.0).toFloat() * r * 0.05f
                for (sx in intArrayOf(-1, 1)) {
                    oval.set(cx + sx * eyeDx + look - eyeW, ey - baseH * 0.22f, cx + sx * eyeDx + look + eyeW, ey + baseH * 0.22f)
                    c.drawRoundRect(oval, eyeW, eyeW, fill)
                }
                for (k in 0..2) {
                    val dy = sin(now / 180.0 + k * 1.2).toFloat() * r * 0.025f
                    c.drawCircle(cx + (k - 1) * r * 0.09f, cy + r * 0.2f + dy, r * 0.022f, fill)
                }
            }
            else -> {
                val wide = if (mode == Mode.LISTENING) 1.25f + 0.45f * level else 1f
                val dim = mode == Mode.LOADING
                val h = (baseH * wide * (if (dim) 0.55f else 1f) * (1f - 0.92f * blink)).coerceAtLeast(eyeW * 0.5f)
                val look = if (mode == Mode.IDLE) sin(now / 1900.0).toFloat() * r * 0.035f else 0f
                if (dim) fill.color = withAlpha(Color.WHITE, 150)
                for (sx in intArrayOf(-1, 1)) {
                    oval.set(cx + sx * eyeDx + look - eyeW, ey - h / 2, cx + sx * eyeDx + look + eyeW, ey + h / 2)
                    c.drawRoundRect(oval, eyeW, eyeW, fill)
                }
            }
        }
        fill.color = Color.WHITE
    }

    private val zPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private fun drawZs(c: Canvas, x: Float, y: Float, r: Float, now: Long) {
        for (k in 0..2) {
            val ph = ((now / 1600f) + k / 3f) % 1f // 0..1, each z drifts up and fades
            zPaint.textSize = r * (0.16f + 0.12f * ph)
            zPaint.alpha = (255 * (1f - ph) * 0.9f).toInt()
            c.drawText("z", x + ph * r * 0.12f, y - ph * r * 0.35f, zPaint)
        }
    }

    private fun arcRing(c: Canvas, cx: Float, cy: Float, rr: Float, start: Float, segments: Int, sweep: Float) {
        oval.set(cx - rr, cy - rr, cx + rr, cy + rr)
        val step = 360f / segments
        for (i in 0 until segments) c.drawArc(oval, start + i * step, sweep, false, stroke)
    }

    companion object {
        val CYAN = 0xFF29D8FF.toInt()
        val ICE = 0xFF9BEFFF.toInt()
        val DIM = 0xFF2A6F8F.toInt()
        val NAVY = 0xF0081420.toInt()
        val DARKTEXT = 0xFF04121C.toInt()
        val DARK = 0xFF050B12.toInt()
        val TEXT = 0xFFD6F6FF.toInt()
        fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
    }
}
