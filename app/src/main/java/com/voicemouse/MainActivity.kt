package com.voicemouse

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var switchAlwaysOn: SwitchCompat
    private lateinit var btnPermAccessibility: Button
    private lateinit var btnPermOverlay: Button
    private lateinit var btnPermMic: Button
    private lateinit var btnPermNotif: Button
    private lateinit var btnPermBattery: Button
    private lateinit var etApiKey: EditText
    private lateinit var btnSaveKey: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        switchAlwaysOn = findViewById(R.id.switchAlwaysOn)
        btnPermAccessibility = findViewById(R.id.btnPermAccessibility)
        btnPermOverlay = findViewById(R.id.btnPermOverlay)
        btnPermMic = findViewById(R.id.btnPermMic)
        btnPermNotif = findViewById(R.id.btnPermNotif)
        btnPermBattery = findViewById(R.id.btnPermBattery)
        etApiKey = findViewById(R.id.etApiKey)
        btnSaveKey = findViewById(R.id.btnSaveKey)

        val prefs = getSharedPreferences("voicemouse_prefs", Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString("api_key", ""))
        switchAlwaysOn.isChecked = prefs.getBoolean("always_on", false)

        switchAlwaysOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("always_on", isChecked).apply()
        }

        btnSaveKey.setOnClickListener {
            val key = etApiKey.text.toString().trim()
            if (key.isEmpty()) {
                Toast.makeText(this, getString(R.string.toast_key_empty), Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putString("api_key", key).apply()
                Toast.makeText(this, getString(R.string.toast_key_saved), Toast.LENGTH_SHORT).show()
            }
        }

        btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnPermOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnPermMic.setOnClickListener {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        }

        btnPermNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    102
                )
            }
        }

        btnPermBattery.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                startActivity(intent)
            } catch (_: Exception) {
                val fallback = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
                startActivity(fallback)
            }
        }

        btnStart.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, getString(R.string.toast_overlay_needed), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!hasMicPermission()) {
                Toast.makeText(this, getString(R.string.toast_mic_needed), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val serviceIntent = Intent(this, MouseOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, getString(R.string.toast_service_started), Toast.LENGTH_SHORT).show()
        }

        btnStop.setOnClickListener {
            stopService(Intent(this, MouseOverlayService::class.java))
            Toast.makeText(this, getString(R.string.toast_service_stopped), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun refreshPermissionStatus() {
        val accOk = isAccessibilityEnabled()
        val ovOk = Settings.canDrawOverlays(this)
        val micOk = hasMicPermission()
        val notifOk = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)

        stylePermButton(btnPermAccessibility, accOk, R.string.btn_enable)
        stylePermButton(btnPermOverlay, ovOk, R.string.btn_enable)
        stylePermButton(btnPermMic, micOk, R.string.btn_enable)
        stylePermButton(btnPermNotif, notifOk, R.string.btn_enable)
        stylePermButton(btnPermBattery, batOk, R.string.btn_open_settings)

        if (accOk && ovOk && micOk) {
            tvStatus.text = getString(R.string.status_ready)
            tvStatus.setTextColor(Color.parseColor("#10B981"))
        } else {
            tvStatus.text = getString(R.string.status_missing)
            tvStatus.setTextColor(Color.parseColor("#FBBF24"))
        }
    }

    private fun stylePermButton(btn: Button, granted: Boolean, pendingRes: Int) {
        if (granted) {
            btn.text = getString(R.string.btn_enabled)
            btn.setTextColor(Color.parseColor("#10B981"))
            btn.setBackgroundResource(R.drawable.bg_pill_green)
        } else {
            btn.text = getString(pendingRes)
            btn.setTextColor(Color.parseColor("#93C5FD"))
            btn.setBackgroundResource(R.drawable.bg_pill_blue)
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        val expected = "$packageName/${VoiceAccessibilityService::class.java.name}"
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
