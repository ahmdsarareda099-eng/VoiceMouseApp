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
import android.graphics.RectF
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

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
    private lateinit var cursorParams: WindowManager.LayoutParams

    private lateinit var micView: FloatingMicView
    private lateinit var micParams: WindowManager.LayoutParams

    private var speechRecognizer: SpeechRecognizer? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isListening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        cursorView = CursorView(this)
        cursorParams = WindowManager.LayoutParams(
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
        windowManager.addView(cursorView, cursorParams)

        val dm = resources.displayMetrics
        val micSize = (58 * dm.density).toInt()
        micView = FloatingMicView(this)
        micParams = WindowManager.LayoutParams(
            micSize,
            micSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - micSize - 24
            y = (dm.heightPixels * 0.55f).toInt()
        }
        setupMicTouch()
        windowManager.addView(micView, micParams)
    }

    private fun setupMicTouch() {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        micView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = micParams.x
                    initY = micParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        micParams.x = initX + dx
                        micParams.y = initY + dy
                        if (micView.isAttachedToWindow) {
                            windowManager.updateViewLayout(micView, micParams)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        toggleVoiceListening()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setListeningState(active: Boolean) {
        isListening = active
        micView.listening = active
        micView.invalidate()
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun toggleVoiceListening() {
        if (isListening) {
            speechRecognizer?.stopListening()
            setListeningState(false)
            return
        }

        val apiKey = getSharedPreferences("voicemouse", MODE_PRIVATE).getString("api_key", "") ?: ""
        if (apiKey.isBlank()) {
            showToast("Save API key in VoiceMouse first")
            return
        }
        if (VoiceAccessibilityService.instance == null) {
            showToast("Enable Accessibility Service first")
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    setListeningState(true)
                    showToast("Listening...")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    setListeningState(false)
                }
                override fun onError(error: Int) {
                    setListeningState(false)
                    showToast("Speech error ($error)")
                }
                override fun onResults(results: Bundle?) {
                    setListeningState(false)
                    val command = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (command.isNullOrBlank()) {
                        showToast("No speech detected")
                        return
                    }
                    processCommand(apiKey, command)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
        }
        speechRecognizer?.startListening(intent)
    }

    private fun processCommand(apiKey: String, command: String) {
        val a11y = VoiceAccessibilityService.instance ?: return
        val elements = a11y.dumpScreenElements()
        val dm = resources.displayMetrics
        showToast("AI: $command")

        serviceScope.launch {
            try {
                val action = AiAgentClient.decideAction(
                    apiKey = apiKey,
                    command = command,
                    screenWidth = dm.widthPixels,
                    screenHeight = dm.heightPixels,
                    cursorX = currentX.toInt(),
                    cursorY = currentY.toInt(),
                    screenElements = elements
                )
                executeAction(a11y, action)
            } catch (e: Exception) {
                showToast("Error: ${e.message}")
            }
        }
    }

    private fun executeAction(a11y: VoiceAccessibilityService, action: AgentAction) {
        showToast("${action.action}: ${action.reason}")
        when (action.action) {
            "tap" -> moveTo(action.x, action.y) {
                a11y.performTap(action.x, action.y)
            }
            "swipe" -> moveTo(action.x, action.y) {
                a11y.performSwipe(action.x, action.y, action.x2, action.y2)
            }
            "back" -> a11y.goBack()
            "home" -> a11y.goHome()
        }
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
                    cursorParams.x = currentX.toInt()
                    cursorParams.y = currentY.toInt()
                    if (cursorView.isAttachedToWindow) {
                        windowManager.updateViewLayout(cursorView, cursorParams)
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
        speechRecognizer?.destroy()
        serviceScope.cancel()
        if (::cursorView.isInitialized && cursorView.isAttachedToWindow) {
            windowManager.removeView(cursorView)
        }
        if (::micView.isInitialized && micView.isAttachedToWindow) {
            windowManager.removeView(micView)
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

    private class FloatingMicView(context: Context) : View(context) {
        var listening: Boolean = false

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val micPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val micStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = (minOf(w, h) / 2f) - 4f

            bgPaint.color = if (listening) Color.parseColor("#D93025") else Color.parseColor("#3186FF")
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)

            val capsuleW = r * 0.34f
            val capsuleH = r * 0.56f
            val body = RectF(cx - capsuleW / 2f, cy - capsuleH * 0.65f, cx + capsuleW / 2f, cy + capsuleH * 0.35f)
            canvas.drawRoundRect(body, capsuleW / 2f, capsuleW / 2f, micPaint)

            val arcR = r * 0.34f
            val arcRect = RectF(cx - arcR, cy - arcR * 0.45f, cx + arcR, cy + arcR * 1.1f)
            canvas.drawArc(arcRect, 0f, 180f, false, micStroke)
            canvas.drawLine(cx, cy + arcR * 1.1f, cx, cy + r * 0.55f, micStroke)
        }
    }
}
