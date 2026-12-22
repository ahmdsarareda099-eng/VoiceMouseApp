package com.voicemouse

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.WindowManager

class MouseOverlayService : Service() {

    companion object {
        @Volatile
        var instance: MouseOverlayService? = null
            private set

        var currentX: Float = 300f
            private set
        var currentY: Float = 600f
            private set
    }

    private lateinit var windowManager: WindowManager
    private lateinit var cursorView: CursorView
    private lateinit var params: WindowManager.LayoutParams

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        cursorView = CursorView(this)

        params = WindowManager.LayoutParams(
            72,
            72,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = currentX.toInt()
            y = currentY.toInt()
        }

        windowManager.addView(cursorView, params)
    }

    fun moveTo(targetX: Float, targetY: Float, onArrived: (() -> Unit)? = null) {
        cursorView.post {
            val startX = currentX
            val startY = currentY
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    currentX = startX + (targetX - startX) * f
                    currentY = startY + (targetY - startY) * f
                    params.x = currentX.toInt()
                    params.y = currentY.toInt()
                    if (cursorView.isAttachedToWindow) {
                        windowManager.updateViewLayout(cursorView, params)
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onArrived?.invoke()
                    }
                })
                start()
            }
        }
    }

    override fun onDestroy() {
        if (::cursorView.isInitialized && cursorView.isAttachedToWindow) {
            windowManager.removeView(cursorView)
        }
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private class CursorView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeJoin = Paint.Join.ROUND
        }
        private val pointerPath = Path().apply {
            moveTo(4f, 4f)
            lineTo(4f, 54f)
            lineTo(18f, 42f)
            lineTo(28f, 62f)
            lineTo(36f, 58f)
            lineTo(26f, 38f)
            lineTo(44f, 38f)
            close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(pointerPath, fillPaint)
            canvas.drawPath(pointerPath, strokePaint)
        }
    }
}
