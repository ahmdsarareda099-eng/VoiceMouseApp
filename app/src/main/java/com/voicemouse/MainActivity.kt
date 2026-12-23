package com.voicemouse

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var swAlwaysListen: SwitchCompat
    private lateinit var btnOverlayPerm: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnMicPerm: Button

    private var speechRecognizer: SpeechRecognizer? = null
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etApiKey = findViewById(R.id.etApiKey)
        swAlwaysListen = findViewById(R.id.swAlwaysListen)
        btnOverlayPerm = findViewById(R.id.btnOverlayPerm)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnMicPerm = findViewById(R.id.btnMicPerm)

        val prefs = getSharedPreferences("voicemouse", MODE_PRIVATE)
        etApiKey.setText(prefs.getString("api_key", ""))
        swAlwaysListen.isChecked = prefs.getBoolean("always_listen", false)

        swAlwaysListen.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("always_listen", isChecked).apply()
            MouseOverlayService.instance?.updateAlwaysListen(isChecked)
            tvStatus.text = if (isChecked) "Status: Always Listen ON (Ya Mouse)" else "Status: Always Listen OFF"
        }

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            prefs.edit().putString("api_key", etApiKey.text.toString().trim()).apply()
            tvStatus.text = "Status: API key saved"
        }

        btnOverlayPerm.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnMicPerm.setOnClickListener {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }

        findViewById<Button>(R.id.btnStartOverlay).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                tvStatus.text = "Status: Grant overlay permission first"
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(this, Intent(this, MouseOverlayService::class.java))
            tvStatus.text = "Status: Mouse cursor active"
        }

        findViewById<Button>(R.id.btnStopOverlay).setOnClickListener {
            stopService(Intent(this, MouseOverlayService::class.java))
            tvStatus.text = "Status: Mouse cursor stopped"
        }

        findViewById<Button>(R.id.btnVoiceCommand).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                tvStatus.text = "Status: Grant mic permission first"
                return@setOnClickListener
            }
            startListening()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun refreshPermissionStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val a11yOk = VoiceAccessibilityService.instance != null
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        btnOverlayPerm.text = if (overlayOk) "1. Overlay Permission  \u2713" else "1. Overlay Permission"
        btnOverlayPerm.setTextColor(Color.parseColor(if (overlayOk) "#57D98A" else "#E2E8F5"))

        btnAccessibility.text = if (a11yOk) "2. Accessibility Service  \u2713" else "2. Accessibility Service"
        btnAccessibility.setTextColor(Color.parseColor(if (a11yOk) "#57D98A" else "#E2E8F5"))

        btnMicPerm.text = if (micOk) "3. Microphone & Notifications  \u2713" else "3. Microphone & Notifications"
        btnMicPerm.setTextColor(Color.parseColor(if (micOk) "#57D98A" else "#E2E8F5"))
    }

    private fun startListening() {
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    tvStatus.text = "Status: Listening..."
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    tvStatus.text = "Status: Processing..."
                }
                override fun onError(error: Int) {
                    tvStatus.text = "Status: Speech error ($error)"
                }
                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val command = matches?.firstOrNull()
                    if (command.isNullOrBlank()) {
                        tvStatus.text = "Status: No speech detected"
                        return
                    }
                    handleVoiceCommand(command)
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

    private fun handleVoiceCommand(command: String) {
        val apiKey = getSharedPreferences("voicemouse", MODE_PRIVATE).getString("api_key", "") ?: ""
        if (apiKey.isBlank()) {
            tvStatus.text = "Status: Enter Gemini API key first"
            return
        }
        val a11y = VoiceAccessibilityService.instance
        if (a11y == null) {
            tvStatus.text = "Status: Enable Accessibility Service first"
            return
        }

        val elements = a11y.dumpScreenElements()
        val dm = resources.displayMetrics
        tvStatus.text = "Status: Heard \"$command\" -> Asking AI..."

        uiScope.launch {
            try {
                val action = AiAgentClient.decideAction(
                    apiKey = apiKey,
                    command = command,
                    screenWidth = dm.widthPixels,
                    screenHeight = dm.heightPixels,
                    cursorX = MouseOverlayService.currentX.toInt(),
                    cursorY = MouseOverlayService.currentY.toInt(),
                    screenElements = elements
                )
                executeAction(a11y, action)
            } catch (e: Exception) {
                tvStatus.text = "Status: Error (${e.message})"
            }
        }
    }

    private fun executeAction(a11y: VoiceAccessibilityService, action: AgentAction) {
        val overlay = MouseOverlayService.instance
        tvStatus.text = "Action: ${action.action} (${action.x.toInt()},${action.y.toInt()}) - ${action.reason}"

        when (action.action) {
            "tap" -> {
                if (overlay != null) {
                    overlay.moveTo(action.x, action.y) {
                        a11y.performTap(action.x, action.y)
                    }
                } else {
                    a11y.performTap(action.x, action.y)
                }
            }
            "swipe" -> {
                if (overlay != null) {
                    overlay.moveTo(action.x, action.y) {
                        a11y.performSwipe(action.x, action.y, action.x2, action.y2)
                    }
                } else {
                    a11y.performSwipe(action.x, action.y, action.x2, action.y2)
                }
            }
            "back" -> a11y.goBack()
            "home" -> a11y.goHome()
        }
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        uiScope.cancel()
        super.onDestroy()
    }
}
