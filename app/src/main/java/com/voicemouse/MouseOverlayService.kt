package com.voicemouse

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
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

        private const val MAX_STEPS = 25
        const val ACTION_RUN_COMMAND = "com.voicemouse.ACTION_RUN_COMMAND"
        const val EXTRA_COMMAND = "extra_command"
        private const val STATE_IDLE = 0
        private const val STATE_LISTENING = 1
        private const val STATE_RUNNING = 2
        private const val STATE_WAKE_STANDBY = 3

        private const val CHANNEL_ID = "voicemouse_service"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.voicemouse.ACTION_STOP"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var cursorView: CursorView
    private lateinit var cursorParams: WindowManager.LayoutParams

    private lateinit var micView: FloatingMicView
    private lateinit var micParams: WindowManager.LayoutParams

    private lateinit var statusView: TextView
    private lateinit var statusParams: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideStatusRunnable = Runnable {
        if (::statusView.isInitialized && statusView.isAttachedToWindow) {
            statusView.visibility = View.GONE
        }
    }
    private val restartWakeRunnable = Runnable {
        if (alwaysListenEnabled && !awaitingCommandAfterWake && micState != STATE_LISTENING) {
            startWakeWordLoop()
        }
    }

    private var speechRecognizer: SpeechRecognizer? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var agentJob: Job? = null
    private var openSessionMode = false
    private val pendingSteer = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private fun isStopWord(t: String): Boolean {
        val words = t.lowercase().split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        val stops = setOf("\u0648\u0642\u0641", "\u062a\u0648\u0642\u0641", "\u062e\u0644\u0627\u0635", "\u062e\u0644\u0635", "\u0646\u0627\u0645", "\u0627\u0633\u0643\u062a", "stop", "cancel")
        return words.size <= 3 && words.any { it in stops }
    }
    private var currentGoal = ""
    private var micState = STATE_IDLE
    private var alwaysListenEnabled = false
    private var awaitingCommandAfterWake = false
    private var commandRetries = 0

    override fun onBind(intent: Intent?): IBinder? = null


    fun applyMicVisibility() {
        val hide = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getBoolean("hide_mic_btn", false)
        try { micView.visibility = if (hide) android.view.View.GONE else android.view.View.VISIBLE } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RUN_COMMAND) {
            val cmd = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
            if (cmd.isNotEmpty()) {
                mainHandler.postDelayed({ val key = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getString("api_key", "") ?: ""; if (key.isNotBlank()) runAgentLoop(key, cmd) }, 450L)
            }
            applyMicVisibility()
        return START_STICKY
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).edit().putBoolean("service_running", true).apply()
        instance = this
        startAsForeground()

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        cursorView = CursorView(this)
        cursorParams = WindowManager.LayoutParams(
            72,
            72,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = currentX.toInt()
            y = currentY.toInt()
        }
        windowManager.addView(cursorView, cursorParams)

        val dm = resources.displayMetrics
        val padH = (16 * dm.density).toInt()
        val padV = (8 * dm.density).toInt()
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
            visibility = View.GONE
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f * dm.density
                setColor(Color.parseColor("#DD1E1F22"))
            }
        }
        statusParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (42 * dm.density).toInt()
        }
        windowManager.addView(statusView, statusParams)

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
            x = dm.widthPixels - micSize - 16
            y = (dm.heightPixels * 0.55f).toInt()
        }
        setupMicTouch(micSize)
        windowManager.addView(micView, micParams)

        val prefs = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE)
        alwaysListenEnabled = prefs.getBoolean("always_listen", false)
        if (alwaysListenEnabled) {
            setMicState(STATE_WAKE_STANDBY)
            showStatus("Always Listen ON: Ya Mouse", 2400L)
            scheduleWakeRestart(600L)
        } else {
            setMicState(STATE_IDLE)
            showStatus("VoiceMouse v0.5.2 Ready", 2200L)
        }
    }

    fun updateAlwaysListen(enabled: Boolean) {
        alwaysListenEnabled = enabled
        mainHandler.removeCallbacks(restartWakeRunnable)
        awaitingCommandAfterWake = false
        commandRetries = 0
        if (enabled) {
            setMicState(STATE_WAKE_STANDBY)
            showStatus("Always Listen ON: Ya Mouse", 2200L)
            if (!isRunningAgent()) {
                scheduleWakeRestart(500L)
            }
        } else {
            destroyRecognizer()
            if (!isRunningAgent()) {
                setMicState(STATE_IDLE)
            }
            showStatus("Always Listen OFF", 1800L)
        }
    }

    private fun isRunningAgent(): Boolean = agentJob?.isActive == true

    private fun returnToStandby(delayMs: Long = 1000L) {
        awaitingCommandAfterWake = false
        commandRetries = 0
        if (alwaysListenEnabled) {
            setMicState(STATE_WAKE_STANDBY)
            scheduleWakeRestart(delayMs)
        } else {
            setMicState(STATE_IDLE)
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VoiceMouse Overlay",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MouseOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoiceMouse Active")
            .setContentText("Floating mouse and voice control running")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, fgsTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showStatus(msg: String, autoHideMs: Long = 0L) {
        mainHandler.removeCallbacks(hideStatusRunnable)
        statusView.post {
            statusView.text = msg.take(48)
            statusView.visibility = View.VISIBLE
            if (autoHideMs > 0L) {
                mainHandler.postDelayed(hideStatusRunnable, autoHideMs)
            }
        }
    }

    private fun setupMicTouch(micSize: Int) {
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
                    micView.alpha = 1f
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
                    if (moved) {
                        snapMicToEdge(micSize)
                    } else {
                        onMicTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapMicToEdge(micSize: Int) {
        val w = resources.displayMetrics.widthPixels
        val margin = 16
        val targetX = if (micParams.x + micSize / 2 < w / 2) margin else w - micSize - margin
        val startX = micParams.x
        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 180L
            addUpdateListener { anim ->
                micParams.x = anim.animatedValue as Int
                if (micView.isAttachedToWindow) {
                    windowManager.updateViewLayout(micView, micParams)
                }
            }
            start()
        }
    }

    private fun setMicState(state: Int) {
        micState = state
        micView.state = state
        micView.alpha = when (state) {
            STATE_IDLE -> 0.65f
            STATE_WAKE_STANDBY -> 0.85f
            else -> 1.0f
        }
        micView.invalidate()
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun scheduleWakeRestart(delayMs: Long = 900L) {
        mainHandler.removeCallbacks(restartWakeRunnable)
        if (alwaysListenEnabled && !awaitingCommandAfterWake) {
            if (!isRunningAgent()) setMicState(STATE_WAKE_STANDBY)
            mainHandler.postDelayed(restartWakeRunnable, delayMs)
        }
    }

    private fun onMicTap() {
        when (micState) {
            STATE_RUNNING -> {
                agentJob?.cancel()
                agentJob = null
                showStatus("Stopped", 1800L)
                returnToStandby(1100L)
            }
            STATE_LISTENING -> {
                destroyRecognizer()
                showStatus("Cancelled", 1200L)
                returnToStandby(1000L)
            }
            else -> {
                mainHandler.removeCallbacks(restartWakeRunnable)
                destroyRecognizer()
                commandRetries = 0
                startCommandListening()
            }
        }
    }

    private fun extractAfterWakeWord(raw: String): Pair<Boolean, String> {
        val text = raw.trim()
        val lower = text.lowercase()
        val wakePhrases = listOf(
            "\u064a\u0627 \u0645\u0627\u0648\u0633",
            "\u064a\u0627\u0645\u0627\u0648\u0633",
            "\u064a\u0627 \u0645\u0648\u0633",
            "\u064a\u0627 \u0645\u0627\u0648\u0632",
            "ya mouse",
            "hey mouse"
        )
        for (phrase in wakePhrases) {
            val idx = lower.indexOf(phrase)
            if (idx >= 0) {
                val remainder = text.substring(idx + phrase.length).trim()
                return true to remainder
            }
        }
        return false to ""
    }

    private fun startWakeWordLoop() {
        if (!alwaysListenEnabled || awaitingCommandAfterWake) return
        val apiKey = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getString("api_key", "") ?: ""
        if (apiKey.isBlank() || VoiceAccessibilityService.instance == null) {
            scheduleWakeRestart(2500L)
            return
        }

        destroyRecognizer()
        if (!isRunningAgent()) setMicState(STATE_WAKE_STANDBY)
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    destroyRecognizer()
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, 11 -> 1500L
                        else -> 800L
                    }
                    scheduleWakeRestart(delay)
                }
                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList()
                    if (isRunningAgent()) {
                        destroyRecognizer()
                        val heard = matches.firstOrNull { extractAfterWakeWord(it).first } ?: matches.firstOrNull().orEmpty()
                        val (woke, rest) = extractAfterWakeWord(heard)
                        val said = if (woke) rest else heard.trim()
                        val correction = listOf("\u0644\u0627 ", "\u0644\u0623 ", "\u0628\u062f\u0644 ").any { said.startsWith(it) }
                        if (isStopWord(said)) {
                            openSessionMode = false
                            agentJob?.cancel(); agentJob = null
                            showStatus("\u062a\u0645 \u0627\u0644\u0625\u064a\u0642\u0627\u0641", 3000L)
                            returnToStandby(600L)
                        } else if (said.isNotBlank() && (woke || correction)) {
                            runAgentLoop(apiKey, said)
                        } else {
                            scheduleWakeRestart(300L)
                        }
                        return
                    }
                    for (m in matches) {
                        val (matched, cmd) = extractAfterWakeWord(m)
                        if (isRunningAgent() && m.isNotBlank()) {
                            destroyRecognizer()
                            if (isStopWord(m)) {
                                openSessionMode = false
                                agentJob?.cancel(); agentJob = null
                                showStatus("\u062a\u0645 \u0627\u0644\u0625\u064a\u0642\u0627\u0641", 3000L)
                            } else {
                                pendingSteer.set(m)
                                showStatus("-> $m", 2500L)
                            }
                            scheduleWakeRestart(500L)
                            return
                        }
                        if (matched) { openSessionMode = true }
                        if (matched) {
                            destroyRecognizer()
                            if (cmd.isNotBlank()) {
                                handleCommand(apiKey, cmd)
                            } else {
                                awaitingCommandAfterWake = true
                                commandRetries = 0
                                micView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); showStatus("Yes? Listening...")
                                mainHandler.postDelayed({ startCommandListening() }, 850L)
                            }
                            return
                        }
                    }
                    destroyRecognizer()
                    val firstCmd = matches.firstOrNull()?.trim().orEmpty()
                    if (openSessionMode && firstCmd.isNotBlank()) {
                        if (isStopWord(firstCmd)) {
                            openSessionMode = false
                            showStatus("\u062a\u0645 \u0627\u0644\u0625\u064a\u0642\u0627\u0641", 2500L)
                            scheduleWakeRestart(700L)
                        } else {
                            handleCommand(apiKey, firstCmd)
                        }
                    } else {
                        scheduleWakeRestart(650L)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            destroyRecognizer()
            scheduleWakeRestart(1400L)
        }
    }

    private fun startCommandListening() {
        val apiKey = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getString("api_key", "") ?: ""
        if (apiKey.isBlank()) {
            showStatus("\u0627\u062D\u0641\u0638 \u0645\u0641\u062A\u0627\u062D API \u0623\u0648\u0644\u0627\u064B", 2500L)
            returnToStandby(1500L)
            return
        }
        if (VoiceAccessibilityService.instance == null) {
            showStatus("Enable Accessibility first", 2500L)
            returnToStandby(1500L)
            return
        }

        destroyRecognizer()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    setMicState(STATE_LISTENING)
                    showStatus("Listening...")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                }
                override fun onError(error: Int) {
                    destroyRecognizer()
                    if ((error == 11 || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) && commandRetries < 2) {
                        commandRetries += 1
                        mainHandler.postDelayed({ startCommandListening() }, 900L)
                        return
                    }
                    showStatus("Speech error ($error)", 1800L)
                    returnToStandby(1200L)
                }
                override fun onResults(results: Bundle?) {
                    val command = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    destroyRecognizer()
                    awaitingCommandAfterWake = false
                    commandRetries = 0
                    if (command.isNullOrBlank()) {
                        showStatus("No speech detected", 1500L)
                        returnToStandby(900L)
                        return
                    }
                    handleCommand(apiKey, command)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            destroyRecognizer()
            returnToStandby(1200L)
        }
    }

    private fun handleCommand(apiKey: String, command: String) {
        val a11y = VoiceAccessibilityService.instance
        if (a11y != null && tryFastPath(command, a11y)) {
            returnToStandby(1100L)
            return
        }
        runAgentLoop(apiKey, command)
    }

    private fun tryFastPath(command: String, a11y: VoiceAccessibilityService): Boolean {
        val c = command.trim().lowercase()
        if (c.split(Regex("\\s+")).size > 4 || c.contains("\u062b\u0645") || c.contains("\u0648\u0628\u0639\u062f") || c.contains("\u0648\u0623\u0631\u0633\u0644") || c.contains("\u0648\u0627\u0631\u0633\u0644") || c.contains(" and ")) return false

        val dm = resources.displayMetrics

        val backWords = listOf("back", "\u0627\u0631\u062c\u0639", "\u0631\u062c\u0648\u0639", "\u0644\u0644\u062e\u0644\u0641")
        val homeWords = listOf("home", "\u0627\u0644\u0631\u0626\u064a\u0633\u064a\u0629", "\u0627\u0644\u0631\u0626\u064a\u0633\u064a\u0647")
        val downWords = listOf("scroll down", "\u0627\u0646\u0632\u0644", "\u0644\u0644\u0623\u0633\u0641\u0644", "\u0644\u0644\u0627\u0633\u0641\u0644")
        val upWords = listOf("scroll up", "\u0627\u0637\u0644\u0639", "\u0644\u0644\u0623\u0639\u0644\u0649", "\u0644\u0644\u0627\u0639\u0644\u0649")
        val notifWords = listOf("notifications", "\u0627\u0644\u0625\u0634\u0639\u0627\u0631\u0627\u062a", "\u0627\u0644\u0627\u0634\u0639\u0627\u0631\u0627\u062a")
        val recentWords = listOf("recents", "\u0627\u0644\u0623\u062e\u064a\u0631\u0629", "\u0627\u0644\u0627\u062e\u064a\u0631\u0647")
        val shotWords = listOf("screenshot", "screen shot", "\u0644\u0642\u0637\u0629 \u0634\u0627\u0634\u0629", "\u0644\u0642\u0637\u0647 \u0634\u0627\u0634\u0647", "\u0635\u0648\u0631 \u0627\u0644\u0634\u0627\u0634\u0629", "\u0633\u0643\u0631\u064a\u0646 \u0634\u0648\u062a", "\u0633\u0643\u0631\u064a\u0646", "\u0627\u0644\u062a\u0642\u0637 \u0627\u0644\u0634\u0627\u0634\u0629", "\u062e\u0630 \u0644\u0642\u0637\u0629")

        if (c.length <= 22) {
            if (backWords.any { c == it || c == "$it \u0644\u0644\u062e\u0644\u0641" }) {
                a11y.goBack()
                showStatus("Fast: Back", 1500L)
                return true
            }
            if (homeWords.any { c == it }) {
                a11y.goHome()
                showStatus("Fast: Home", 1500L)
                return true
            }
            if (downWords.any { c == it }) {
                a11y.scrollDown(dm.widthPixels, dm.heightPixels)
                showStatus("Fast: Scroll down", 1500L)
                return true
            }
            if (upWords.any { c == it }) {
                a11y.scrollUp(dm.widthPixels, dm.heightPixels)
                showStatus("Fast: Scroll up", 1500L)
                return true
            }
            if (notifWords.any { c.contains(it) }) {
                a11y.openNotifications()
                showStatus("Fast: Notifications", 1500L)
                return true
            }
            if (recentWords.any { c.contains(it) }) {
                a11y.openRecents()
                showStatus("Fast: Recents", 1500L)
                return true
            }
            if (shotWords.any { c.contains(it) }) {
                a11y.takeScreenshotAction()
                showStatus("Fast: Screenshot", 1500L)
                return true
            }
        }
        return false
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
            returnToStandby(1000L)
            return
        }

        mainHandler.removeCallbacks(restartWakeRunnable)
        destroyRecognizer()
        val previousGoal = if (isRunningAgent()) currentGoal else ""
        currentGoal = command
        agentJob?.cancel()
        setMicState(STATE_RUNNING)
        showStatus("Thinking: $command")

        var activeCommand = command
        agentJob = serviceScope.launch {
            val me = coroutineContext[Job]
            val dm = resources.displayMetrics
            val apps = getInstalledAppLabels()
            val appsSummary = apps.take(80).joinToString(", ") { it.first }
            val history = mutableListOf<String>()
        var prevScreenHash = 0
            var screenshotTaken = false
            var lastTapX = -1f
            var lastTapY = -1f
            var copyX = -1f
            var copyY = -1f
            var copyPkg = ""
            if (previousGoal.isNotBlank()) history.add("CANCELLED_GOAL (context only, do not continue it): $previousGoal")
            scheduleWakeRestart(300L)

            try {
                val maxStepsLimit = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getInt("max_steps", MAX_STEPS).let { if (it <= 0) 9999 else it }
            for (step in 1..maxStepsLimit) {
                    val elements = a11y.dumpScreenElements()
                    val pkg = a11y.getCurrentPackageName()
                    val histText = if (history.isEmpty()) "none" else history.joinToString("\n")

                    val curHash = elements.hashCode()
                val stuck = (step > 1 && curHash == prevScreenHash)
                prevScreenHash = curHash
                val shotB64 = a11y.captureScreenBase64(maxWidth = 768, quality = 60)
                val action = AiAgentClient.decideAction(
                        apiKey = listOf(apiKey, getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getString("api_key_2", "").orEmpty()).filter { it.isNotBlank() }.joinToString(","),
                        command = activeCommand,
                        screenWidth = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }.widthPixels,
                        screenHeight = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }.heightPixels,
                        cursorX = currentX.toInt(),
                        cursorY = currentY.toInt(),
                        screenElements = elements,
                        currentPackage = pkg,
                        stepNumber = step,
                        maxSteps = maxStepsLimit,
                        history = histText,
                        installedApps = appsSummary,
                    screenshotBase64 = shotB64
                    )

                    val detail = action.appName.ifBlank { action.text }
                    showStatus("$step/${if (maxStepsLimit >= 9999) "\u221e" else maxStepsLimit}: ${action.action} $detail")

                    val liveSteer = pendingSteer.getAndSet(null)
                if (!liveSteer.isNullOrBlank()) {
                    activeCommand = liveSteer
                    history.clear()
                    history.add("NEW_COMMAND: $liveSteer")
                    showStatus("-> $liveSteer", 2500L)
                    continue
                }
                when (action.action) {
                    "reply" -> {
                        val rt = action.text.ifBlank { "\u0625\u064a\u0647 \u0633\u0627\u0645\u0639\u0643" }
                        showStatus(rt, 6000L)
                        history.add("$step. reply: $rt")
                        break
                    }
                        "screenshot" -> {
                            if (!screenshotTaken) {
                                screenshotTaken = true
                                a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                                history.add("$step. screenshot (DONE - do NOT call screenshot again, now open target app)")
                                delay(1200L)
                            } else {
                                history.add("$step. screenshot SKIPPED (already taken! Call open_app next)")
                                delay(300L)
                            }
                        }
                        "share_latest_screenshot" -> {
                            val targetApp = action.appName.ifBlank { action.text }.trim().lowercase()
                            val pkg = apps.firstOrNull { it.first.lowercase().contains(targetApp) || it.second.lowercase().contains(targetApp) }?.second
                            val uri = try {
                                val proj = arrayOf(android.provider.MediaStore.Images.Media._ID)
                                contentResolver.query(
                                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                    proj, null, null,
                                    "${android.provider.MediaStore.Images.Media.DATE_ADDED} DESC"
                                )?.use { c ->
                                    if (c.moveToFirst()) android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)) else null
                                }
                            } catch (_: Exception) { null }
                            if (uri != null) {
                                val si = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/*"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    if (!pkg.isNullOrBlank()) setPackage(pkg)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                try { startActivity(si) } catch (_: Exception) {}
                                history.add("$step. share_latest_screenshot -> ${pkg ?: targetApp}")
                            } else {
                                history.add("$step. share_latest_screenshot FAILED (no image)")
                            }
                            delay(900L)
                        }
                        "open_setting" -> {
                            val k = action.text.ifBlank { action.appName }.lowercase()
                            val actName = when {
                                "wifi" in k -> android.provider.Settings.ACTION_WIFI_SETTINGS
                                "blue" in k -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                                "batt" in k -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                                "disp" in k || "bright" in k -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                                "sound" in k || "vol" in k -> android.provider.Settings.ACTION_SOUND_SETTINGS
                                "app" in k -> android.provider.Settings.ACTION_APPLICATION_SETTINGS
                                "loc" in k -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                                else -> android.provider.Settings.ACTION_SETTINGS
                            }
                            try { startActivity(Intent(actName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                            history.add("$step. open_setting($k)")
                            delay(700L)
                        }
                        "set_alarm" -> {
                            val hr = action.x.toInt().coerceIn(0, 23)
                            val mn = action.y.toInt().coerceIn(0, 59)
                            val i = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                                putExtra(android.provider.AlarmClock.EXTRA_HOUR, hr)
                                putExtra(android.provider.AlarmClock.EXTRA_MINUTES, mn)
                                if (action.text.isNotBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, action.text)
                                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try { startActivity(i) } catch (_: Exception) {}
                            history.add("$step. set_alarm($hr:$mn ${action.text})")
                            delay(800L)
                        }
                        "set_timer" -> {
                            val sec = action.x.toInt().coerceAtLeast(1)
                            val i = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                                putExtra(android.provider.AlarmClock.EXTRA_LENGTH, sec)
                                if (action.text.isNotBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, action.text)
                                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try { startActivity(i) } catch (_: Exception) {}
                            history.add("$step. set_timer(${sec}s ${action.text})")
                            delay(800L)
                        }
                        "paste" -> {
                            val btn = a11y.pasteButton()
                            if (btn != null) {
                                clearMicFrom(btn.first, btn.second)
                                val ok = a11y.tapAwait(btn.first, btn.second)
                                history.add("$step. tapped Paste button (ok=$ok)")
                            } else if (a11y.pasteFocused()) {
                                history.add("$step. paste sent. Check the screen; do not paste twice")
                            } else {
                                history.add("$step. paste FAILED: long_press inside the editor/terminal, then tap Paste. Do not use type")
                            }
                            delay(500L)
                        }
                        "long_press" -> {
                    val node = if (action.id >= 0) a11y.nodeTarget(action.id) else null
                    val tx = node?.first ?: action.x
                    val ty = node?.second ?: action.y
                    if (action.id >= 0 && node == null) { history.add("$step. element gone, look again"); delay(300L); continue }
                    clearMicFrom(tx, ty)
                    moveToSuspend(tx, ty)
                    a11y.performLongPress(tx, ty)
                    history.add("$step. long_press(${action.x.toInt()},${action.y.toInt()})")
                    delay(950L)
                }
                "open_app" -> {
                            val ok = launchAppByName(action.appName, apps)
                            history.add("$step. open_app(\"${action.appName}\") -> ${if (ok) "opened" else "not_found"}")
                            if (ok && action.isFinal) { showStatus("Done", 2000L); break }
                            delay(if (ok) 900L else 300L)
                        }
                        "tap" -> {
                            val node = if (action.id >= 0) a11y.nodeTarget(action.id) else null
                            val tx = node?.first ?: action.x
                            val ty = node?.second ?: action.y
                            val label = node?.third ?: action.reason.lowercase()
                            val isCopy = label.contains("copy") || label.contains("\u0646\u0633\u062e")
                            val nearCopy = pkg == copyPkg && abs(tx - copyX) < 50f && abs(ty - copyY) < 50f
                            if (action.id >= 0 && node == null) {
                                history.add("$step. element gone, look again")
                                delay(300L)
                            } else if (nearCopy) {
                                history.add("$step. tap SKIPPED: already copied. Open the target and paste")
                                delay(250L)
                            } else if (stuck && abs(tx - lastTapX) < 35f && abs(ty - lastTapY) < 35f) {
                                history.add("$step. tap SKIPPED (repeated stuck spot! Try scroll or another button)")
                                delay(250L)
                            } else {
                                lastTapX = tx; lastTapY = ty
                                clearMicFrom(tx, ty)
                                moveToSuspend(tx, ty)
                                val ok = a11y.tapAwait(tx, ty)
                                if (ok && isCopy) { copyX = tx; copyY = ty; copyPkg = pkg }
                                history.add("$step. tap '${label.take(30)}' (ok=$ok)")
                                delay(550L)
                            }
                        }
                        "type" -> {
                            val node = if (action.id >= 0) a11y.nodeTarget(action.id) else null
                            val tx = node?.first ?: action.x
                            val ty = node?.second ?: action.y
                            if (tx > 0f || ty > 0f) moveToSuspend(tx, ty)
                            val ok = a11y.typeText(action.text, tx, ty)
                            history.add("$step. type(\"${action.text}\") -> ${if (ok) "ok" else "failed"}")
                            delay(400L)
                        }
                        "submit" -> {
                            val ok = a11y.submitFocused()
                            history.add("$step. submit -> ${if (ok) "ok" else "failed"}")
                            delay(600L)
                        }
                        "scroll_down" -> {
                            a11y.scrollDown(dm.widthPixels, dm.heightPixels)
                            history.add("$step. scroll_down")
                            delay(500L)
                        }
                        "scroll_up" -> {
                            a11y.scrollUp(dm.widthPixels, dm.heightPixels)
                            history.add("$step. scroll_up")
                            delay(500L)
                        }
                        "swipe" -> {
                            moveToSuspend(action.x, action.y)
                            a11y.performSwipe(action.x, action.y, action.x2, action.y2)
                            history.add("$step. swipe")
                            delay(600L)
                        }
                        "back" -> {
                            a11y.goBack()
                            history.add("$step. back")
                            delay(400L)
                        }
                        "home" -> {
                            a11y.goHome()
                            history.add("$step. home")
                            delay(500L)
                        }
                        "wait" -> {
                            history.add("$step. wait")
                            delay(550L)
                        }
                        "done" -> {
                            showStatus("Done", 2400L)
                            break
                        }
                        else -> {
                            showStatus("Stopped: ${action.reason}", 2500L)
                            break
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("Error: ${e.message}", 2800L)
            } finally {
            if (agentJob === me) {
                agentJob = null
            if (openSessionMode) {
                showStatus("\u0623\u0633\u0645\u0639\u0643...", 2000L)
                mainHandler.postDelayed({ scheduleWakeRestart(250L) }, 450L)
            } else {
                returnToStandby(1200L)
            }
            }
            }
        }
    }

    // a gesture that lands on our own mic button would stop the agent
    private suspend fun clearMicFrom(x: Float, y: Float) {
        if (micView.visibility != View.VISIBLE) return
        val loc = IntArray(2)
        micView.getLocationOnScreen(loc)
        if (x < loc[0] || x > loc[0] + micView.width || y < loc[1] || y > loc[1] + micView.height) return
        val shift = micView.height * 2
        micParams.y += if (y > resources.displayMetrics.heightPixels / 2) -shift else shift
        windowManager.updateViewLayout(micView, micParams)
        delay(120L)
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
                duration = 220L
                interpolator = android.view.animation.DecelerateInterpolator(1.6f)
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    currentX = startX + (targetX - startX) * f
                    currentY = startY + (targetY - startY) * f
                    cursorParams.x = (currentX - 4f).toInt()
                    cursorParams.y = (currentY - 4f).toInt()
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
        alwaysListenEnabled = false
        mainHandler.removeCallbacks(hideStatusRunnable)
        mainHandler.removeCallbacks(restartWakeRunnable)
        agentJob?.cancel()
        destroyRecognizer()
        serviceScope.cancel()
        if (::cursorView.isInitialized && cursorView.isAttachedToWindow) {
            windowManager.removeView(cursorView)
        }
        if (::statusView.isInitialized && statusView.isAttachedToWindow) {
            windowManager.removeView(statusView)
        }
        if (::micView.isInitialized && micView.isAttachedToWindow) {
            windowManager.removeView(micView)
        }
        if (instance === this) {
            instance = null
        }
        getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).edit().putBoolean("service_running", false).apply()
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
                STATE_WAKE_STANDBY -> Color.parseColor("#188038")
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
