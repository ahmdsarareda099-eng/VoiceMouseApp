package com.voicemouse

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("voicemouse_prefs", Context.MODE_PRIVATE) }
    private val httpClient by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    }
    private lateinit var pageHome: View
    private lateinit var pageSettings: View
    private lateinit var pageAbout: View
    private lateinit var cardHero: LinearLayout
    private lateinit var statusDot: View
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvQuickAlwaysOn: TextView
    private lateinit var tvQuickAiKey: TextView
    private lateinit var btnPermAcc: Button
    private lateinit var btnPermOv: Button
    private lateinit var btnPermMic: Button
    private lateinit var btnPermNotif: Button
    private lateinit var etApiKey: EditText
    private lateinit var btnTestApi: Button
    private lateinit var progressApiTest: ProgressBar
    private lateinit var tvApiTestStatus: TextView
    private lateinit var switchAlwaysOn: SwitchCompat
    private lateinit var btnPermBat: Button
    private var pulseAnimator: ObjectAnimator? = null
    private var keyVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        pageHome = findViewById(R.id.pageHome)
        pageSettings = findViewById(R.id.pageSettings)
        pageAbout = findViewById(R.id.pageAbout)
        cardHero = findViewById(R.id.cardHero)
        statusDot = findViewById(R.id.statusDot)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvQuickAlwaysOn = findViewById(R.id.tvQuickAlwaysOn)
        tvQuickAiKey = findViewById(R.id.tvQuickAiKey)
        btnPermAcc = findViewById(R.id.btnPermAcc)
        btnPermOv = findViewById(R.id.btnPermOv)
        btnPermMic = findViewById(R.id.btnPermMic)
        btnPermNotif = findViewById(R.id.btnPermNotif)
        etApiKey = findViewById(R.id.etApiKey)
        btnTestApi = findViewById(R.id.btnTestApi)
        progressApiTest = findViewById(R.id.progressApiTest)
        tvApiTestStatus = findViewById(R.id.tvApiTestStatus)
        switchAlwaysOn = findViewById(R.id.switchAlwaysOn)
        btnPermBat = findViewById(R.id.btnPermBat)

        etApiKey.setText(prefs.getString("api_key", ""))
        switchAlwaysOn.isChecked = prefs.getBoolean("always_listen", false)

        findViewById<BottomNavigationView>(R.id.bottomNav).setOnItemSelectedListener { item ->
            pageHome.visibility = if (item.itemId == R.id.nav_home) View.VISIBLE else View.GONE
            pageSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            pageAbout.visibility = if (item.itemId == R.id.nav_about) View.VISIBLE else View.GONE
            refreshAll(); true
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) { toast(R.string.toast_overlay_needed); return@setOnClickListener }
            if (!hasMic()) { toast(R.string.toast_mic_needed); return@setOnClickListener }
            startOverlay(); prefs.edit().putBoolean("service_running", true).apply()
            toast(R.string.toast_service_started); refreshAll()
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, MouseOverlayService::class.java))
            prefs.edit().putBoolean("service_running", false).apply()
            toast(R.string.toast_service_stopped); refreshAll()
        }

        switchAlwaysOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("always_listen", isChecked).apply()
            if (prefs.getBoolean("service_running", false) && Settings.canDrawOverlays(this) && hasMic()) startOverlay()
            refreshQuick()
        }

        findViewById<ImageButton>(R.id.btnToggleKey).setOnClickListener {
            keyVisible = !keyVisible
            etApiKey.inputType = if (keyVisible) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            etApiKey.setSelection(etApiKey.text.length)
        }

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val k = etApiKey.text.toString().trim()
            if (k.isEmpty()) toast(R.string.toast_key_empty)
            else { prefs.edit().putString("api_key", k).apply(); toast(R.string.toast_key_saved); refreshQuick() }
        }

        btnTestApi.setOnClickListener {
            val k = etApiKey.text.toString().trim().ifEmpty { prefs.getString("api_key", "") ?: "" }
            if (k.isEmpty()) { toast(R.string.toast_key_empty); return@setOnClickListener }
            testGemini(k)
        }

        btnPermAcc.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btnPermOv.setOnClickListener { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        btnPermMic.setOnClickListener { ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101) }
        btnPermNotif.setOnClickListener { if (Build.VERSION.SDK_INT >= 33) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102) }
        btnPermBat.setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }
        setupV15()
    }


    private fun setupV15() {
        val prefs = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE)
        val etKey2 = findViewById<android.widget.EditText>(R.id.etApiKey2)
        val btnSave2 = findViewById<android.widget.Button>(R.id.btnSaveKey2)
        etKey2?.setText(prefs.getString("api_key_2", ""))
        btnSave2?.setOnClickListener {
            val k2 = etKey2?.text?.toString()?.trim().orEmpty()
            prefs.edit().putString("api_key_2", k2).apply()
            Toast.makeText(this, "\u062a\u0645 \u062d\u0641\u0638 \u0627\u0644\u0645\u0641\u062a\u0627\u062d \u0627\u0644\u0627\u062d\u062a\u064a\u0627\u0637\u064a", Toast.LENGTH_SHORT).show()
        }

        val etCmd = findViewById<android.widget.EditText>(R.id.etCommand)
        val btnRun = findViewById<android.widget.Button>(R.id.btnRunCmd)
        btnRun?.setOnClickListener {
            val cmd = etCmd?.text?.toString()?.trim().orEmpty()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "\u0627\u0643\u062a\u0628 \u0623\u0645\u0631\u0627\u064b \u0623\u0648\u0644\u0627\u064b", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (prefs.getString("api_key", "").isNullOrBlank()) {
                Toast.makeText(this, "\u0623\u062f\u062e\u0644 \u0645\u0641\u062a\u0627\u062d API \u0623\u0648\u0644\u0627\u064b", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val i = android.content.Intent(this, MouseOverlayService::class.java).apply {
                action = MouseOverlayService.ACTION_RUN_COMMAND
                putExtra(MouseOverlayService.EXTRA_COMMAND, cmd)
            }
            ContextCompat.startForegroundService(this, i)
            moveTaskToBack(true)
        }
        val b25 = findViewById<android.widget.Button>(R.id.btnSteps25)
        val b50 = findViewById<android.widget.Button>(R.id.btnSteps50)
        val bInf = findViewById<android.widget.Button>(R.id.btnStepsInf)
        fun paintSteps(v: Int) {
            listOf(25 to b25, 50 to b50, 0 to bInf).forEach { (k, btn) ->
                btn?.setBackgroundResource(if (v == k) R.drawable.bg_vm_btn_primary else R.drawable.bg_vm_btn_subtle)
            }
        }
        paintSteps(prefs.getInt("max_steps", 25))
        b25?.setOnClickListener { prefs.edit().putInt("max_steps", 25).apply(); paintSteps(25) }
        b50?.setOnClickListener { prefs.edit().putInt("max_steps", 50).apply(); paintSteps(50) }
        bInf?.setOnClickListener { prefs.edit().putInt("max_steps", 0).apply(); paintSteps(0) }

        val swHideMic = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.switchHideMic)
        swHideMic?.isChecked = prefs.getBoolean("hide_mic_btn", false)
        swHideMic?.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("hide_mic_btn", checked).apply()
            MouseOverlayService.instance?.applyMicVisibility()
        }
    }

    override fun onResume() { super.onResume(); refreshAll() }
    override fun onDestroy() { pulseAnimator?.cancel(); super.onDestroy() }
    private fun toast(id: Int) = Toast.makeText(this, getString(id), Toast.LENGTH_SHORT).show()
    private fun startOverlay() {
        val i = Intent(this, MouseOverlayService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
    }

    private fun testGemini(key: String) {
        progressApiTest.visibility = View.VISIBLE; btnTestApi.isEnabled = false
        tvApiTestStatus.text = getString(R.string.status_ai_testing)
        tvApiTestStatus.setTextColor(Color.parseColor("#398BEB"))
        Thread {
            var ok = false; var code = 0
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$key"
                val body = """{"contents":[{"parts":[{"text":"ping"}]}]}""".toRequestBody("application/json".toMediaType())
                httpClient.newCall(Request.Builder().url(url).post(body).build()).execute().use { r -> code = r.code; ok = r.isSuccessful }
            } catch (_: Exception) { ok = false }
            runOnUiThread {
                progressApiTest.visibility = View.GONE; btnTestApi.isEnabled = true
                tvApiTestStatus.text = if (ok) getString(R.string.status_ai_ok) else getString(R.string.status_ai_fail) + if (code > 0) " (HTTP $code)" else ""
                tvApiTestStatus.setTextColor(Color.parseColor(if (ok) "#42C982" else "#F07878"))
            }
        }.start()
    }

    private fun refreshAll() {
        val accOk = isAccOn(); val ovOk = Settings.canDrawOverlays(this); val micOk = hasMic()
        val notifOk = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val batOk = (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        stylePerm(btnPermAcc, accOk, R.string.btn_enable); stylePerm(btnPermOv, ovOk, R.string.btn_enable)
        stylePerm(btnPermMic, micOk, R.string.btn_enable); stylePerm(btnPermNotif, notifOk, R.string.btn_enable)
        stylePerm(btnPermBat, batOk, R.string.btn_open_settings)

        val dot = statusDot.background as? GradientDrawable
        when {
            prefs.getBoolean("service_running", false) -> {
                cardHero.setBackgroundResource(R.drawable.bg_vm_hero_active)
                tvServiceStatus.text = getString(R.string.status_running)
                tvServiceStatus.setTextColor(Color.parseColor("#42C982"))
                dot?.setColor(Color.parseColor("#42C982"))
                if (pulseAnimator?.isRunning != true) pulseAnimator = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.25f).apply {
                    duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
                }
            }
            accOk && ovOk && micOk -> {
                cardHero.setBackgroundResource(R.drawable.bg_vm_hero_idle)
                tvServiceStatus.text = getString(R.string.status_ready)
                tvServiceStatus.setTextColor(Color.parseColor("#398BEB"))
                dot?.setColor(Color.parseColor("#398BEB")); pulseAnimator?.cancel(); statusDot.alpha = 1f
            }
            else -> {
                cardHero.setBackgroundResource(R.drawable.bg_vm_hero_idle)
                tvServiceStatus.text = getString(R.string.status_perm_needed)
                tvServiceStatus.setTextColor(Color.parseColor("#F0A64B"))
                dot?.setColor(Color.parseColor("#F0A64B")); pulseAnimator?.cancel(); statusDot.alpha = 1f
            }
        }
        refreshQuick()
    }

    private fun refreshQuick() {
        val on = prefs.getBoolean("always_listen", false)
        tvQuickAlwaysOn.text = getString(if (on) R.string.state_on else R.string.state_off)
        tvQuickAlwaysOn.setTextColor(Color.parseColor(if (on) "#42C982" else "#9AA4B2"))
        val hk = !prefs.getString("api_key", "").isNullOrBlank()
        tvQuickAiKey.text = getString(if (hk) R.string.state_saved else R.string.state_missing)
        tvQuickAiKey.setTextColor(Color.parseColor(if (hk) "#42C982" else "#F0A64B"))
    }

    private fun stylePerm(b: Button, ok: Boolean, res: Int) {
        b.text = getString(if (ok) R.string.btn_enabled else res)
        b.setTextColor(Color.parseColor(if (ok) "#42C982" else "#F0A64B"))
        b.setBackgroundResource(if (ok) R.drawable.bg_vm_pill_ok else R.drawable.bg_vm_pill_warn)
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun isAccOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val sp = TextUtils.SimpleStringSplitter(':').apply { setString(s) }
        val ex = "$packageName/${VoiceAccessibilityService::class.java.name}"
        while (sp.hasNext()) if (sp.next().equals(ex, true)) return true
        return false
    }
}
