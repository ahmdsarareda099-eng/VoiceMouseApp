package com.voicemouse

import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.sin

/** Session state shared by the service and the app screen: 0 idle, 1 listening, 2 running, 3 wake. */
object SndStatus {
    @Volatile var state = 0
}

fun rgb(hex: String) = Color.parseColor(hex)
fun fade(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

class SndPalette(val frost: Boolean) {
    val bg = rgb(if (frost) "#EEF4FB" else "#060A12")
    val card = rgb(if (frost) "#D9FFFFFF" else "#B8141B29")
    val solid = rgb(if (frost) "#FFFFFF" else "#141B29")
    val edge = rgb(if (frost) "#FFFFFFFF" else "#18FFFFFF")
    val line = rgb(if (frost) "#1A0F172A" else "#0FFFFFFF")
    val text = rgb(if (frost) "#0F172A" else "#F1F5F9")
    val muted = rgb(if (frost) "#526077" else "#94A3B8")
    val cyan = rgb(if (frost) "#0891B2" else "#22D3EE")
    val emerald = rgb(if (frost) "#059669" else "#10B981")
    val indigo = rgb("#6366F1")
    val coral = rgb("#F43F5E")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** Glass surface: translucent fill, hairline border and a lit top edge. */
class SndGlass(
    private val p: SndPalette,
    private val radius: Float,
    private val colors: IntArray? = null
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    override fun draw(canvas: Canvas) {
        box.set(bounds)
        box.inset(1f, 1f)
        paint.style = Paint.Style.FILL
        paint.color = p.card
        paint.shader = colors?.let { LinearGradient(box.right, box.top, box.left, box.bottom, it, null, Shader.TileMode.CLAMP) }
        if (colors != null) paint.color = Color.BLACK
        canvas.drawRoundRect(box, radius, radius, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = p.line
        canvas.drawRoundRect(box, radius, radius, paint)
        paint.color = Color.WHITE
        paint.shader = LinearGradient(0f, box.top, 0f, box.top + radius, p.edge, fade(p.edge, 0), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(box, radius, radius, paint)
        paint.shader = null
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Base colour with three soft light halos. */
class SndAurora(private val p: SndPalette) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

    override fun draw(canvas: Canvas) {
        canvas.drawColor(p.bg)
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val strength = if (p.frost) 46 else 52
        fun halo(x: Float, y: Float, r: Float, color: Int) {
            paint.shader = RadialGradient(x, y, r, fade(color, strength), fade(color, 0), Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, r, paint)
        }
        halo(w * 0.1f, h * 0.12f, w * 0.85f, p.cyan)
        halo(w * 0.95f, h * 0.45f, w * 0.8f, p.indigo)
        halo(w * 0.25f, h * 0.92f, w * 0.9f, p.emerald)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/** Liquid glass orb. Follows the display refresh rate while visible. */
class SndOrbView(context: Context, private val p: SndPalette) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val clip = Path()
    private val box = RectF()
    private var level = 0f

    override fun onDraw(canvas: Canvas) {
        val state = SndStatus.state
        val t = SystemClock.uptimeMillis() % 3600000L / 1000f
        val target = if (state == 1) SndLevel.value else 0f
        level += (target - level) * 0.15f
        val cx = width / 2f
        val cy = height / 2f
        val base = minOf(cx, cy)
        val speed = if (state == 2) 2.4f else 1.1f
        val r = base * (0.62f + 0.018f * sin(t * speed * 1.7f) + level * 0.08f)

        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, base, intArrayOf(fade(p.cyan, 90 + (level * 100).toInt()), fade(p.cyan, 0)),
            floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, base, paint)

        if (state == 1) {
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dp(2).toFloat()
            for (i in 0..2) {
                val phase = (t * 0.8f + i / 3f) % 1f
                paint.color = fade(p.emerald, ((1f - phase) * (50 + level * 180)).toInt())
                canvas.drawCircle(cx, cy, r + (base - r) * phase, paint)
            }
            paint.style = Paint.Style.FILL
        }

        canvas.save()
        clip.reset()
        clip.addCircle(cx, cy, r, Path.Direction.CW)
        canvas.clipPath(clip)
        paint.color = Color.BLACK
        paint.shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, p.cyan, p.emerald, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        val blobs = intArrayOf(p.indigo, p.emerald, p.cyan)
        for (i in blobs.indices) {
            val a = t * speed * (0.6f + i * 0.25f) + i * 2.1f
            val x = cx + r * 0.55f * sin(a)
            val y = cy + r * 0.55f * sin(a * 0.8f + 1.6f + i)
            val br = r * (0.95f + level * 0.5f)
            paint.shader = RadialGradient(x, y, br, fade(blobs[i], 220), fade(blobs[i], 0), Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, br, paint)
        }
        paint.shader = RadialGradient(cx, cy, r, intArrayOf(0, fade(Color.BLACK, 90)), floatArrayOf(0.65f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        canvas.restore()

        // glass reflection
        box.set(cx - r * 0.62f, cy - r * 0.90f, cx + r * 0.62f, cy - r * 0.18f)
        paint.shader = LinearGradient(0f, box.top, 0f, box.bottom, fade(Color.WHITE, 150), fade(Color.WHITE, 0), Shader.TileMode.CLAMP)
        canvas.drawOval(box, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(1).toFloat()
        paint.color = fade(Color.WHITE, 90)
        canvas.drawCircle(cx, cy, r, paint)

        if (state == 2) {
            val ring = r + context.dp(12)
            box.set(cx - ring, cy - ring, cx + ring, cy + ring)
            paint.strokeWidth = context.dp(3).toFloat()
            paint.strokeCap = Paint.Cap.ROUND
            val angle = t * 260f % 360f
            paint.color = p.cyan
            canvas.drawArc(box, angle, 110f, false, paint)
            paint.color = p.emerald
            canvas.drawArc(box, angle + 180f, 50f, false, paint)
        }
        postInvalidateOnAnimation()
    }
}

/** Settings gear drawn as vector strokes. */
class SndGearView(context: Context, private val color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) * 0.34f
        paint.color = color
        paint.strokeWidth = r * 0.24f
        canvas.drawCircle(cx, cy, r, paint)
        canvas.drawCircle(cx, cy, r * 0.38f, paint)
        canvas.save()
        for (i in 0 until 8) {
            canvas.drawLine(cx, cy - r * 1.12f, cx, cy - r * 1.45f, paint)
            canvas.rotate(45f, cx, cy)
        }
        canvas.restore()
    }
}

/** Soft press: scale down with a small haptic tick. Clicks still work. */
fun View.sndPress(action: () -> Unit) {
    isClickable = true
    isFocusable = true
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70L).start()
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
        }
        false
    }
    setOnClickListener { action() }
}

fun sndText(c: Context, value: String, size: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
    text = value
    textSize = size
    setTextColor(color)
    textDirection = View.TEXT_DIRECTION_FIRST_STRONG
    if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
}

/** Modern bottom sheet for choosing one value. Options are (value, title, description). */
fun sndSheet(
    c: Context,
    p: SndPalette,
    title: String,
    options: List<Triple<String, String, String>>,
    current: String,
    onPick: (String) -> Unit
) {
    val dialog = Dialog(c)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val box = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(c.dp(18), c.dp(18), c.dp(18), c.dp(24))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(p.solid)
            val r = c.dp(28).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }
    box.addView(sndText(c, title, 18f, p.text, true).apply { setPadding(0, 0, 0, c.dp(12)) })
    for ((value, name, desc) in options) {
        val selected = value == current
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(16), c.dp(12), c.dp(16), c.dp(12))
            background = SndGlass(p, c.dp(20).toFloat(),
                if (selected) intArrayOf(fade(p.cyan, 70), fade(p.emerald, 70)) else null)
        }
        row.addView(sndText(c, if (selected) name + "  \u2713" else name, 16f, p.text, true))
        if (desc.isNotEmpty()) row.addView(sndText(c, desc, 13f, p.muted))
        row.sndPress {
            dialog.dismiss()
            onPick(value)
        }
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) })
    }
    dialog.setContentView(ScrollView(c).apply { addView(box) })
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setGravity(Gravity.BOTTOM)
        setWindowAnimations(android.R.style.Animation_InputMethod)
    }
    dialog.show()
}
