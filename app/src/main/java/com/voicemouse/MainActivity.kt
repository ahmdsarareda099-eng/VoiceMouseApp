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
import android.widget.LinearLayout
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
    private lateinit var tvApiStatus: TextView
    private lateinit var tileAccessibility: LinearLayout
    private lateinit var tvPermAccState: TextView
    private lateinit var tileOverlay: LinearLayout
    private lateinit var tvPermOvState: TextView
    private lateinit var tileMic: LinearLayout
    private lateinit var tvPermMicState: TextView
    private lateinit var tileNotif: LinearLayout
    private lateinit var tvPermNotifState: TextView
    private lateinit var tileBattery: LinearLayout
    private lateinit var tvPermBatState: TextView
    private lateinit var etApiKey: EditText
    private lateinit var btnSaveKey: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        switchAlwaysOn = findViewById(R.id.switchAlwaysOn)
        tvApiStatus = findViewById(R.id.tvApiStatus)
        tileAccessibility = findViewById(R.id.tileAccessibility)
        tvPermAccState = findViewById(R.id.tvPermAccState)
        tileOverlay = findViewById(R.id.tileOverlay)
        tvPermOvState = findViewById(R.id.tvPermOvState)
        tileMic = findViewById(R.id.tileMic)
        tvPermMicState = findViewById(R.id.tvPermMicState)
        tileNotif = findViewById(R.id.tileNotif)
        tvPermNotifState = findViewById(R.id.tvPermNotifState)
        tileBattery = findViewById(R.id.tileBattery)
        tvPermBatState = findViewById(R.id.tvPermBatState)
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
                refreshApiBadge()
            }
        }

        tileAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        tileOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        tileMic.setOnClickListener {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        }

        tileNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    102
                )
            }
        }

        tileBattery.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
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
        refreshApiBadge()
    }

    private fun refreshApiBadge() {
        val prefs = getSharedPreferences("voicemouse_prefs", Context.MODE_PRIVATE)
        val hasKey = !prefs.getString("api_key", "").isNullOrBlank()
        if (hasKey) {
            tvApiStatus.text = getString(R.string.api_state_saved)
            tvApiStatus.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvApiStatus.text = getString(R.string.api_state_missing)
            tvApiStatus.setTextColor(Color.parseColor("#FBBF24"))
        }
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

        styleTile(tileAccessibility, tvPermAccState, accOk)
        styleTile(tileOverlay, tvPermOvState, ovOk)
        styleTile(tileMic, tvPermMicState, micOk)
        styleTile(tileNotif, tvPermNotifState, notifOk)
        styleTile(tileBattery, tvPermBatState, batOk)

        if (accOk && ovOk && micOk) {
            tvStatus.text = getString(R.string.status_ready)
            tvStatus.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvStatus.text = getString(R.string.status_missing)
            tvStatus.setTextColor(Color.parseColor("#FBBF24"))
        }
    }

    private fun styleTile(tile: LinearLayout, state: TextView, granted: Boolean) {
        if (granted) {
            tile.setBackgroundResource(R.drawable.bg_tile_on)
            state.text = getString(R.string.btn_enabled)
            state.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tile.setBackgroundResource(R.drawable.bg_tile_off)
            state.text = getString(R.string.btn_enable)
            state.setTextColor(Color.parseColor("#A1A1AA"))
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
