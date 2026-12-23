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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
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

        private const val MAX_STEPS = 8
        private const val STATE_IDLE = 0
        private const val STATE_LISTENING = 1
        private const val STATE_RUNNING = 2
    }

    private lateinit var windowManager: WindowManager
    private lateinit var cursorView: CursorView
    private lateinit var cursorParams: WindowManager.LayoutParams

    private lateinit var micView: FloatingMicView
    private lateinit var micParams: WindowManager.LayoutParams

    private var speechRecognizer: SpeechRecognizer? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var agentJob: Job? = null
    private var micState = STATE_IDLE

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
                        onMicTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setMicState(state: Int) {
        micState = state
        micView.state = state
        micView.invalidate()
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun onMicTap() {
        when (micState) {
            STATE_RUNNING -> {
                agentJob?.cancel()
                agentJob = null
                setMicState(STATE_IDLE)
                showToast("Agent stopped")
            }
            STATE_LISTENING -> {
                speechRecognizer?.stopListening()
                setMicState(STATE_IDLE)
            }
            else -> startVoiceListening()
        }
    }

    private fun startVoiceListening() {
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
                    setMicState(STATE_LISTENING)
                    showToast("Listening...")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    if (micState == STATE_LISTENING) setMicState(STATE_IDLE)
                }
                override fun onError(error: Int) {
                    setMicState(STATE_IDLE)
                    showToast("Speech error ($error)")
                }
                override fun onResults(results: Bundle?) {
                    val command = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (command.isNullOrBlank()) {
                        setMicState(STATE_IDLE)
                        showToast("No speech detected")
                        return
                    }
                    runAgentLoop(apiKey, command)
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

    private fun getInstalledAppLabels(): List<Pair<String, String>> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(mainIntent, 0)
        return resolved.map { ri ->
            val label = ri.loadLabel(pm).toString()
            val pkg = ri.activityInfo.packageName
            label to pkg
        }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    private fun launchAppByName(name: String, apps: List<Pair<String, String>>): Boolean {
        val q = name.trim().lowercase()
        if (q.isEmpty()) return false
        val match = apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { it.second.lowercase().contains(q) }
            ?: return false
        val launchIntent = packageManager.getLaunchIntentForPackage(match.second) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
        return true
    }

    private fun runAgentLoop(apiKey: String, command: String) {
        val a11y = VoiceAccessibilityService.instance ?: run {
            setMicState(STATE_IDLE)
            return
        }

        agentJob?.cancel()
        setMicState(STATE_RUNNING)
        showToast("Goal: $command")

        agentJob = serviceScope.launch {
            val dm = resources.displayMetrics
            val apps = getInstalledAppLabels()
            val appsSummary = apps.take(80).joinToString(", ") { it.first }
            val history = mutableListOf<String>()

            try {
                for (step in 1..MAX_STEPS) {
                    val elements = a11y.dumpScreenElements()
                    val pkg = a11y.getCurrentPackageName()
                    val histText = if (history.isEmpty()) "none" else history.joinToString("\n")

                    val action = AiAgentClient.decideAction(
                        apiKey = apiKey,
                        command = command,
                        screenWidth = dm.widthPixels,
                        screenHeight = dm.heightPixels,
                        cursorX = currentX.toInt(),
                        cursorY = currentY.toInt(),
                        screenElements = elements,
                        currentPackage = pkg,
                        stepNumber = step,
                        maxSteps = MAX_STEPS,
                        history = histText,
                        installedApps = appsSummary
                    )

                    showToast("Step $step: ${action.action} ${action.appName.ifBlank { action.text }}")

                    when (action.action) {
                        "open_app" -> {
                            val ok = launchAppByName(action.appName, apps)
                            history.add("$step. open_app(\"${action.appName}\") -> ${if (ok) "opened" else "not_found"}")
                            delay(if (ok) 1700L else 500L)
                        }
                        "tap" -> {
                            moveToSuspend(action.x, action.y)
                            a11y.performTap(action.x, action.y)
                            history.add("$step. tap(${action.x.toInt()},${action.y.toInt()})")
                            delay(1200L)
                        }
                        "type" -> {
                            if (action.x > 0f || action.y > 0f) {
                                moveToSuspend(action.x, action.y)
                            }
                            val ok = a11y.typeText(action.text, action.x, action.y)
                            history.add("$step. type(\"${action.text}\") -> ${if (ok) "ok" else "failed"}")
                            delay(900L)
                        }
                        "scroll_down" -> {
                            a11y.scrollDown(dm.widthPixels, dm.heightPixels)
                            history.add("$step. scroll_down")
                            delay(1000L)
                        }
                        "scroll_up" -> {
                            a11y.scrollUp(dm.widthPixels, dm.heightPixels)
                            history.add("$step. scroll_up")
                            delay(1000L)
                        }
                        "swipe" -> {
                            moveToSuspend(action.x, action.y)
                            a11y.performSwipe(action.x, action.y, action.x2, action.y2)
                            history.add("$step. swipe")
                            delay(1100L)
                        }
                        "back" -> {
                            a11y.goBack()
                            history.add("$step. back")
                            delay(900L)
                        }
                        "home" -> {
                            a11y.goHome()
                            history.add("$step. home")
                            delay(1000L)
                        }
                        "wait" -> {
                            history.add("$step. wait")
                            delay(1500L)
                        }
                        "done" -> {
                            showToast("Done: ${action.reason}")
                            break
                        }
                        else -> {
                            showToast("Stopped: ${action.reason}")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                showToast("Error: ${e.message}")
            } finally {
                setMicState(STATE_IDLE)
            }
        }
    }

    private suspend fun moveToSuspend(targetX: Float, targetY: Float) {
        suspendCancellableCoroutine { cont ->
            moveTo(targetX, targetY) {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    fun moveTo(targetX: Float, targetY: Float, onArrived: (() -> Unit)? = null) {
        cursorView.post {
            val startX = currentX
            val startY = currentY
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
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
        agentJob?.cancel()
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
        var state: Int = STATE_IDLE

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

            bgPaint.color = when (state) {
                STATE_LISTENING -> Color.parseColor("#D93025")
                STATE_RUNNING -> Color.parseColor("#F9AB00")
                else -> Color.parseColor("#3186FF")
            }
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
