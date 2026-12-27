package com.voicemouse

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager

private val SND_CYAN = Color.parseColor("#22D3EE")
private val SND_EMERALD = Color.parseColor("#10B981")
private val SND_INDIGO = Color.parseColor("#6366F1")
private val SND_CORAL = Color.parseColor("#FB7185")
private val SND_OBSIDIAN = Color.parseColor("#141B29")

private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

/** Microphone level 0..1, written by the audio thread. */
object SndLevel {
    @Volatile var value = 0f
        private set
    @Volatile var listener: (() -> Unit)? = null

    fun update(pcm: ByteArray, length: Int) {
        var sum = 0.0
        var i = 0
        while (i + 1 < length) {
            val s = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)
            sum += s.toDouble() * s
            i += 2
        }
        val rms = if (length >= 2) Math.sqrt(sum / (length / 2)) else 0.0
        set(((rms - 500.0) / 5000.0).toFloat().coerceIn(0f, 1f))
    }

    fun set(level: Float) {
        // silence causes no redraws, so idle screen frames stay identical
        val changed = level > 0.04f || value > 0f
        value = if (level > 0.04f) level else 0f
        if (changed) listener?.invoke()
    }
}

/** Pointer whose tip stays at pixel (4,4) of its 72x72 window. */
class SndCursorView(context: Context) : View(context) {
    private val arrow = Path().apply {
        moveTo(4f, 4f)
        lineTo(8f, 50f)
        quadTo(9f, 56f, 14f, 52f)
        lineTo(24f, 41f)
        lineTo(43f, 39f)
        quadTo(50f, 37f, 45f, 33f)
        close()
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(4f, 4f, 36f, 50f, Color.WHITE, Color.parseColor("#CFF7FD"), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        for ((width, alpha) in listOf(14f to 30, 9f to 60, 5f to 255)) {
            glow.strokeWidth = width
            glow.color = withAlpha(SND_CYAN, alpha)
            canvas.drawPath(arrow, glow)
        }
        glow.strokeWidth = 1.5f
        glow.color = SND_OBSIDIAN
        canvas.drawPath(arrow, fill)
        canvas.drawPath(arrow, glow)
    }
}

/** Glass mic button. States: 0 idle, 1 listening, 2 running, 3 wake standby. */
class SndMicView(context: Context) : View(context) {
    var state: Int = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val redraw: () -> Unit = { postInvalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        SndLevel.listener = redraw
    }

    override fun onDetachedFromWindow() {
        if (SndLevel.listener === redraw) SndLevel.listener = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) * 0.82f
        val accent = when (state) {
            1 -> SND_CYAN
            2 -> SND_INDIGO
            3 -> SND_EMERALD
            else -> Color.parseColor("#7DD3E8")
        }
        val level = if (state == 1) SndLevel.value else 0f

        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, minOf(cx, cy),
            intArrayOf(withAlpha(accent, 120 + (level * 135).toInt()), withAlpha(accent, 0)),
            floatArrayOf(0.7f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, minOf(cx, cy), paint)
        paint.shader = null
        paint.color = withAlpha(SND_OBSIDIAN, 235)
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = LinearGradient(cx, cy - r, cx, cy, Color.argb(60, 255, 255, 255), 0, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = r * 0.07f + level * r * 0.08f
        paint.color = withAlpha(accent, if (state == 2) 70 else 230)
        canvas.drawCircle(cx, cy, r, paint)
        if (state == 2) {
            paint.color = SND_CYAN
            paint.strokeWidth = r * 0.11f
            box.set(cx - r, cy - r, cx + r, cy + r)
            val angle = (SystemClock.uptimeMillis() % 1100L) * 360f / 1100f
            canvas.drawArc(box, angle, 100f, false, paint)
            postInvalidateOnAnimation()
        }

        // five bar voice glyph
        paint.color = Color.WHITE
        paint.strokeWidth = r * 0.09f
        val heights = floatArrayOf(0.14f, 0.30f, 0.46f, 0.30f, 0.14f)
        for (i in heights.indices) {
            val x = cx + (i - 2) * r * 0.22f
            val h = r * heights[i] * (1f + level * 0.7f)
            canvas.drawLine(x, cy - h / 2f, x, cy + h / 2f, paint)
        }
    }
}

/**
 * Tap ripple and pointer trail. Uses an accessibility overlay: it is a trusted window,
 * so a full screen layer never blocks touches. Hidden whenever nothing is animating.
 */
object SndFx {
    private var view: FxView? = null
    private var owner: AccessibilityService? = null

    fun ripple(service: AccessibilityService, x: Float, y: Float) {
        ensure(service)?.addRipple(x, y)
    }

    fun trail(x: Float, y: Float) {
        val service = VoiceAccessibilityService.instance ?: return
        ensure(service)?.addPoint(x, y)
    }

    fun release(service: AccessibilityService) {
        if (owner !== service) return
        try {
            view?.let { (service.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it) }
        } catch (_: Exception) {
        }
        view = null
        owner = null
    }

    private fun ensure(service: AccessibilityService): FxView? {
        if (owner === service && view != null) return view
        owner?.let { release(it) }
        return try {
            val v = FxView(service)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0)
            v.visibility = View.GONE
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            (service.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, lp)
            view = v
            owner = service
            v
        } catch (_: Exception) {
            null
        }
    }

    private class Dot(val x: Float, val y: Float, val born: Long)

    private class FxView(context: Context) : View(context) {
        private val trail = ArrayDeque<Dot>()
        private val ripples = ArrayDeque<Dot>()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val origin = IntArray(2)
        private val density = context.resources.displayMetrics.density

        fun addRipple(x: Float, y: Float) {
            ripples.addLast(Dot(x, y, SystemClock.uptimeMillis()))
            wake()
        }

        fun addPoint(x: Float, y: Float) {
            trail.addLast(Dot(x, y, SystemClock.uptimeMillis()))
            while (trail.size > 12) trail.removeFirst()
            wake()
        }

        private fun wake() {
            visibility = VISIBLE
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            val now = SystemClock.uptimeMillis()
            while (trail.isNotEmpty() && now - trail.first().born > 220L) trail.removeFirst()
            while (ripples.isNotEmpty() && now - ripples.first().born > 420L) ripples.removeFirst()
            getLocationOnScreen(origin)
            canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())

            paint.style = Paint.Style.STROKE
            var previous: Dot? = null
            for (dot in trail) {
                val from = previous
                if (from != null) {
                    val life = 1f - (now - dot.born) / 220f
                    paint.color = withAlpha(SND_CYAN, (life * 170).toInt())
                    paint.strokeWidth = 2f * density + life * 5f * density
                    canvas.drawLine(from.x, from.y, dot.x, dot.y, paint)
                }
                previous = dot
            }
            for (dot in ripples) {
                val p = (now - dot.born) / 420f
                val eased = 1f - (1f - p) * (1f - p)
                paint.style = Paint.Style.FILL
                paint.color = withAlpha(SND_EMERALD, ((1f - p) * 60).toInt())
                canvas.drawCircle(dot.x, dot.y, eased * 30f * density, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f * density
                paint.color = withAlpha(SND_CYAN, ((1f - p) * 230).toInt())
                canvas.drawCircle(dot.x, dot.y, eased * 34f * density, paint)
            }
            if (trail.isEmpty() && ripples.isEmpty()) visibility = GONE else postInvalidateOnAnimation()
        }
    }
}
