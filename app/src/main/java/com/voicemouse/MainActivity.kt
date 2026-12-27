package com.voicemouse

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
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
    private lateinit var p: SndPalette
    private var settingsOpen = false
    private var scroller: ScrollView? = null

    private var statusLabel: TextView? = null
    private var dot: View? = null
    private var mainButton: TextView? = null
    private var hideLink: TextView? = null
    private var input: EditText? = null
    private var shown = ""

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshState()
            handler.postDelayed(this, 250L)
        }
    }
    private lateinit var back: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = SndPalette(prefs.getString("theme", "aurora") == "frost")
        settingsOpen = savedInstanceState?.getBoolean("settings") ?: false
        back = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = showPage(false)
        }
        onBackPressedDispatcher.addCallback(this, back)
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            if (p.frost) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
        window.attributes = window.attributes.also { it.preferredRefreshRate = 120f }
        showPage(settingsOpen)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("settings", settingsOpen)
    }

    override fun onResume() {
        super.onResume()
        if (settingsOpen) showPage(true)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (settingsOpen) showPage(true)
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun showPage(settings: Boolean) {
        val keep = if (settings && settingsOpen) scroller?.scrollY ?: 0 else 0
        settingsOpen = settings
        back.isEnabled = settings
        statusLabel = null
        mainButton = null
        hideLink = null
        input = null
        dot = null
        shown = ""
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = SndAurora(p)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            isFocusableInTouchMode = true
        }
        if (settings) buildSettings(root) else buildHome(root)
        setContentView(root)
        scroller?.let { s -> if (keep > 0) s.post { s.scrollTo(0, keep) } }
        refreshState()
    }

    private fun LinearLayout.add(view: View, width: Int = -1, height: Int = -2, top: Int = 0) {
        addView(view, LinearLayout.LayoutParams(width, height).apply { topMargin = dp(top) })
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun pill(text: String, size: Float = 13f, colors: IntArray? = null, action: () -> Unit) =
        sndText(this, text, size, p.text, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = SndGlass(p, dp(24).toFloat(), colors)
            sndPress(action)
        }

    // ---------------- home ----------------

    private fun buildHome(root: LinearLayout) {
        val top = row()
        dot = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(p.emerald)
            }
        }
        top.addView(sndText(this, "\u0623\u062B\u064A\u0631", 26f, p.text, true).apply { letterSpacing = 0.12f })
        top.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginStart = dp(8) })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val gear = SndGearView(this, p.text).apply {
            background = SndGlass(p, dp(24).toFloat())
            contentDescription = "\u0627\u0644\u0625\u0639\u062F\u0627\u062F\u0627\u062A"
            sndPress { showPage(true) }
        }
        top.addView(gear, LinearLayout.LayoutParams(dp(46), dp(46)))
        root.add(top)

        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val orb = SndOrbView(this, p).apply {
            contentDescription = "\u0623\u062B\u064A\u0631"
            sndPress { if (SndStatus.state == 1 || SndStatus.state == 2) stopAll() else startSession() }
        }
        val size = minOf(dp(250), (resources.displayMetrics.heightPixels * 0.28f).toInt())
        center.add(orb, size, size, 8)
        statusLabel = sndText(this, "", 18f, p.text, true)
        center.add(statusLabel!!, -2, -2, 4)

        val chips = row()
        val model = prefs.getString("live_model", "gemini-live-1") ?: "gemini-live-1"
        chips.addView(pill(model + "  \u25BE") { pickModel() })
        chips.addView(pill(thinkingName() + "  \u25BE") { pickThinking() },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        center.add(chips, -2, -2, 10)

        val shortcuts = row().apply { gravity = Gravity.CENTER }
        val items = listOf(
            (if (prefs.getBoolean("yolo_mode", true)) "YOLO" else "\u0627\u0633\u0623\u0644\u0646\u064A \u0623\u0648\u0644\u0627\u064B") to { pickSafety() },
            languageName() to { pickLanguage() },
            modeName() to { pickMode() })
        for ((name, action) in items) {
            shortcuts.addView(pill(name, 12f, null, action),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
        center.add(shortcuts, -1, -2, 12)

        mainButton = pill("", 18f) { if (isActive()) stopAll() else startSession() }.apply { setPadding(0, dp(17), 0, dp(17)) }
        center.add(mainButton!!, -1, -2, 16)
        hideLink = sndText(this, "\u0625\u062E\u0641\u0627\u0621 \u0627\u0644\u0632\u0631 \u0627\u0644\u0639\u0627\u0626\u0645", 13f, p.muted).apply {
            setPadding(dp(12), dp(8), dp(12), dp(4))
            sndPress { stopService(Intent(this@MainActivity, MouseOverlayService::class.java)) }
        }
        center.add(hideLink!!, -2, -2, 2)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(center)
        }
        scroller = null
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val suggestions = row()
        listOf(
            "\u0643\u0645 \u0627\u0644\u0628\u0637\u0627\u0631\u064A\u0629\u061F",
            "\u0627\u0641\u062A\u062D \u0627\u0644\u0622\u0644\u0629 \u0627\u0644\u062D\u0627\u0633\u0628\u0629 \u0648\u0627\u062D\u0633\u0628 25 \u0636\u0631\u0628 4",
            "\u0627\u0641\u062A\u062D Gemini",
            "\u0627\u0636\u0628\u0637 \u0645\u0624\u0642\u062A 10 \u062F\u0642\u0627\u0626\u0642"
        ).forEach { s ->
            suggestions.addView(pill(s, 13f) { runCommand(s) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        root.add(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(suggestions)
        }, -1, -2, 8)

        val bar = row().apply {
            background = SndGlass(p, dp(28).toFloat())
            setPadding(dp(16), dp(4), dp(6), dp(4))
        }
        input = EditText(this).apply {
            hint = "\u0627\u0633\u0623\u0644 \u0623\u0648 \u0627\u0643\u062A\u0628 \u0623\u0645\u0631\u0627\u064B..."
            setTextColor(p.text)
            setHintTextColor(p.muted)
            textSize = 15f
            background = null
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setOnEditorActionListener { v, _, _ -> runCommand(v.text.toString()); true }
        }
        bar.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(pill("\u2191", 18f, intArrayOf(rgb("#2563EB"), rgb("#06B6D4"))) { runCommand(input?.text?.toString().orEmpty()) },
            LinearLayout.LayoutParams(dp(46), dp(46)))
        root.add(bar, -1, -2, 8)
    }

    private fun isActive(): Boolean = MouseOverlayService.instance != null &&
        (SndStatus.state == 1 || SndStatus.state == 2 || false)

    private fun refreshState() {
        val label = statusLabel ?: return
        val running = MouseOverlayService.instance != null
        val state = if (running) SndStatus.state else 0
        val active = isActive()
        val key = "$state $active $running"
        if (key == shown) return
        shown = key
        label.text = when (state) {
            1 -> "\u064A\u0633\u0645\u0639\u0643 \u0627\u0644\u0622\u0646"
            2 -> "\u064A\u0646\u0641\u0651\u0630..."
            3 -> "\u062C\u0627\u0647\u0632 \u0645\u062A\u0649 \u0645\u0627 \u0623\u0631\u062F\u062A"
            else -> "\u062C\u0627\u0647\u0632 \u0645\u062A\u0649 \u0645\u0627 \u0623\u0631\u062F\u062A"
        }
        dot?.alpha = if (running) 1f else 0.35f
        mainButton?.text = if (active) "\u0625\u064A\u0642\u0627\u0641 \u0627\u0644\u062C\u0644\u0633\u0629" else "\u0627\u0628\u062F\u0623 \u0627\u0644\u062C\u0644\u0633\u0629"
        mainButton?.setTextColor(android.graphics.Color.WHITE)
        mainButton?.background = SndGlass(p, dp(28).toFloat(),
            if (active) intArrayOf(rgb("#FB7185"), p.coral) else intArrayOf(rgb("#2563EB"), rgb("#06B6D4"), rgb("#7C3AED")))
        hideLink?.visibility = if (running && !active) View.VISIBLE else View.INVISIBLE
    }

    private fun hasKey() = !prefs.getString("api_key", "").isNullOrBlank()
    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ready(needMic: Boolean): Boolean {
        val problem = when {
            !Settings.canDrawOverlays(this) -> "\u0641\u0639\u0651\u0644 \u0627\u0644\u0638\u0647\u0648\u0631 \u0641\u0648\u0642 \u0627\u0644\u062A\u0637\u0628\u064A\u0642\u0627\u062A"
            !isAccOn() -> "\u0641\u0639\u0651\u0644 \u0625\u0645\u0643\u0627\u0646\u064A\u0629 \u0627\u0644\u0648\u0635\u0648\u0644"
            needMic && !hasMic() -> "\u0627\u0645\u0646\u062D \u0625\u0630\u0646 \u0627\u0644\u0645\u064A\u0643\u0631\u0648\u0641\u0648\u0646"
            !hasKey() -> "\u0627\u062D\u0641\u0638 \u0645\u0641\u062A\u0627\u062D API \u0623\u0648\u0644\u0627\u064B"
            else -> return true
        }
        toast(problem)
        showPage(true)
        return false
    }

    private fun service(action: String?, command: String? = null) {
        val i = Intent(this, MouseOverlayService::class.java)
        i.action = action
        if (command != null) i.putExtra(MouseOverlayService.EXTRA_COMMAND, command)
        ContextCompat.startForegroundService(this, i)
    }

    private fun startSession() {
        val mode = prefs.getString("listen_mode", "smart")
        if (!ready(mode != "text")) return
        when (mode) {
            "text" -> {
                service(null)
                input?.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
            }
            "wake" -> {
                service(null)
                MouseOverlayService.instance?.updateAlwaysListen(true)
            }
            else -> service(MouseOverlayService.ACTION_TALK)
        }
    }

    private fun stopAll() {
        stopService(Intent(this, MouseOverlayService::class.java))
        shown = ""
    }

    private fun runCommand(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) {
            toast("\u0627\u0643\u062A\u0628 \u0623\u0645\u0631\u0627\u064B \u0623\u0648\u0644\u0627\u064B")
            return
        }
        if (!ready(false)) return
        input?.setText("")
        service(MouseOverlayService.ACTION_RUN_COMMAND, cmd)
        moveTaskToBack(true)
    }

    // ---------------- choices ----------------

    private fun thinkingName() = when (prefs.getString("thinking_level", "fast")) {
        "low" -> "\u062E\u0641\u064A\u0641"
        "medium" -> "\u0645\u062A\u0648\u0633\u0637"
        else -> "\u0633\u0631\u064A\u0639"
    }

    private fun languageName() = when (prefs.getString("reply_lang", "auto")) {
        "ar" -> "\u0627\u0644\u0639\u0631\u0628\u064A\u0629"
        "en" -> "English"
        else -> "\u062A\u0644\u0642\u0627\u0626\u064A"
    }

    private fun modeName() = when (prefs.getString("listen_mode", "smart")) {
        "direct" -> "\u0645\u0628\u0627\u0634\u0631"
        "text" -> "\u0643\u062A\u0627\u0628\u0629"
        else -> "\u0630\u0643\u064A"
    }

    private fun choose(title: String, key: String, default: String, options: List<Triple<String, String, String>>) {
        sndSheet(this, p, title, options, prefs.getString(key, default) ?: default) {
            prefs.edit().putString(key, it).apply()
            showPage(settingsOpen)
        }
    }

    private val modelOptions = listOf(
        Triple("gemini-live-1", "gemini-live-1", "\u0627\u0644\u0645\u0648\u0635\u0649 \u0628\u0647"),
        Triple("gemini-4-live", "gemini-4-live", "\u0627\u0644\u0628\u062F\u064A\u0644"))
    private val thinkingOptions = listOf(
        Triple("fast", "\u0633\u0631\u064A\u0639", "\u0623\u0642\u0644 \u062A\u0623\u062E\u064A\u0631"),
        Triple("low", "\u062E\u0641\u064A\u0641", "\u0644\u0644\u0645\u0647\u0627\u0645 \u0645\u062A\u0639\u062F\u062F\u0629 \u0627\u0644\u062E\u0637\u0648\u0627\u062A"),
        Triple("medium", "\u0645\u062A\u0648\u0633\u0637", "\u062A\u0641\u0643\u064A\u0631 \u0623\u0639\u0645\u0642 \u0648\u0623\u0628\u0637\u0623"))

    private fun pickModel() = choose("\u0627\u0644\u0645\u0648\u062F\u064A\u0644", "live_model", "gemini-live-1", modelOptions)
    private fun pickThinking() = choose("\u0645\u0633\u062A\u0648\u0649 \u0627\u0644\u062A\u0641\u0643\u064A\u0631", "thinking_level", "fast", thinkingOptions)

    private fun pickLanguage() = choose("\u0644\u063A\u0629 \u0627\u0644\u0631\u062F", "reply_lang", "auto", listOf(
        Triple("auto", "\u062A\u0644\u0642\u0627\u0626\u064A", ""),
        Triple("ar", "\u0627\u0644\u0639\u0631\u0628\u064A\u0629", ""),
        Triple("en", "English", "")))

    private fun pickSafety() {
        val current = if (prefs.getBoolean("yolo_mode", true)) "yolo" else "ask"
        sndSheet(this, p, "\u0648\u0636\u0639 \u0627\u0644\u0623\u0645\u0627\u0646", listOf(
            Triple("ask", "\u0627\u0633\u0623\u0644\u0646\u064A \u0623\u0648\u0644\u0627\u064B", "\u062A\u0623\u0643\u064A\u062F \u0642\u0628\u0644 \u0627\u0644\u0625\u0631\u0633\u0627\u0644 \u0648\u0627\u0644\u062D\u0630\u0641 \u0648\u0627\u0644\u062F\u0641\u0639"),
            Triple("yolo", "YOLO", "\u062A\u0646\u0641\u064A\u0630 \u062F\u0648\u0646 \u0623\u064A \u062A\u0623\u0643\u064A\u062F")), current) {
            prefs.edit().putBoolean("yolo_mode", it == "yolo").apply()
            showPage(settingsOpen)
        }
    }

    private fun pickMode() {
        sndSheet(this, p, "\u0648\u0636\u0639 \u0627\u0644\u0627\u0633\u062A\u0645\u0627\u0639", listOf(
            Triple("smart", "\u0630\u0643\u064A", "\u062C\u0644\u0633\u0629 \u0635\u0648\u062A\u064A\u0629 \u062A\u0646\u062A\u0647\u064A \u0639\u0646\u062F \u0627\u0644\u0647\u062F\u0648\u0621"),
            Triple("direct", "\u0645\u0628\u0627\u0634\u0631", "\u062C\u0644\u0633\u0629 \u0645\u0641\u062A\u0648\u062D\u0629 \u062D\u062A\u0649 \u062A\u0648\u0642\u0641\u0647\u0627"),
            Triple("text", "\u0643\u062A\u0627\u0628\u0629", "\u0628\u062F\u0648\u0646 \u0645\u064A\u0643\u0631\u0648\u0641\u0648\u0646")),
            prefs.getString("listen_mode", "smart") ?: "smart") {
            prefs.edit().putString("listen_mode", it).putBoolean("always_listen", false).apply()
            MouseOverlayService.instance?.updateAlwaysListen(false)
            showPage(settingsOpen)
        }
    }

    // ---------------- settings ----------------

    private fun buildSettings(root: LinearLayout) {
        val top = row()
        top.addView(sndText(this, "\u0627\u0644\u0625\u0639\u062F\u0627\u062F\u0627\u062A", 24f, p.text, true), LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(pill("\u0631\u062C\u0648\u0639") { showPage(false) })
        root.add(top)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })

        var card = card(list, "\u0627\u0644\u062B\u064A\u0645")
        segment(card, listOf("aurora" to "Obsidian Aurora", "frost" to "\u062B\u0644\u062C\u064A"), prefs.getString("theme", "aurora") ?: "aurora") {
            prefs.edit().putString("theme", it).apply()
            recreate()
        }

        card = card(list, "\u0627\u0644\u0645\u0648\u062F\u064A\u0644 \u0648\u0627\u0644\u062A\u0641\u0643\u064A\u0631")
        segment(card, modelOptions.map { it.first to it.second }, prefs.getString("live_model", "gemini-live-1")!!) { save("live_model", it) }
        segment(card, thinkingOptions.map { it.first to it.second }, prefs.getString("thinking_level", "fast")!!) { save("thinking_level", it) }

        card = card(list, "\u0645\u0641\u0627\u062A\u064A\u062D API")
        keyField(card, "api_key", "\u0627\u0644\u0645\u0641\u062A\u0627\u062D \u0627\u0644\u0623\u0633\u0627\u0633\u064A")
        keyField(card, "api_key_2", "\u0627\u0644\u0645\u0641\u062A\u0627\u062D \u0627\u0644\u0627\u062D\u062A\u064A\u0627\u0637\u064A 1 (\u0627\u062E\u062A\u064A\u0627\u0631\u064A)")
        keyField(card, "api_key_3", "\u0627\u0644\u0645\u0641\u062A\u0627\u062D \u0627\u0644\u0627\u062D\u062A\u064A\u0627\u0637\u064A 2 (\u0627\u062E\u062A\u064A\u0627\u0631\u064A)")

        card = card(list, "\u0627\u0644\u0635\u0648\u062A \u0648\u0627\u0644\u0645\u0642\u0627\u0637\u0639\u0629")
        label(card, "\u0648\u0636\u0639 \u0627\u0644\u0645\u0642\u0627\u0637\u0639\u0629")
        segment(card, listOf("steer" to "\u062A\u0648\u062C\u064A\u0647", "queue" to "\u0627\u0646\u062A\u0638\u0627\u0631 \u0627\u0644\u062F\u0648\u0631"),
            if (prefs.getBoolean("steer_mode", true)) "steer" else "queue") {
            prefs.edit().putBoolean("steer_mode", it == "steer").apply()
            showPage(true)
        }
        label(card, "\u0645\u062F\u0629 \u0627\u0644\u0635\u0645\u062A (\u062B\u0627\u0646\u064A\u0629)")
        segment(card, listOf("800" to "0.8", "1200" to "1.2", "1800" to "1.8", "2500" to "2.5"), prefs.getInt("silence_ms", 800).toString()) {
            prefs.edit().putInt("silence_ms", it.toInt()).apply()
            showPage(true)
        }
        label(card, "\u0627\u0644\u0631\u062F \u0627\u0644\u0635\u0648\u062A\u064A")
        segment(card, listOf("off" to "\u0625\u064A\u0642\u0627\u0641", "gemini" to "Gemini", "system" to "\u0627\u0644\u0646\u0638\u0627\u0645"),
            prefs.getString("voice_reply", "off")!!) { save("voice_reply", it) }
        toggle(card, "\u0625\u0644\u063A\u0627\u0621 \u0627\u0644\u0635\u062F\u0649 (AEC)", "aec", true)
        toggle(card, "\u0625\u0646\u0647\u0627\u0621 \u0627\u0644\u062C\u0644\u0633\u0629 \u0627\u0644\u0647\u0627\u062F\u0626\u0629 \u0628\u0639\u062F \u062F\u0642\u064A\u0642\u062A\u064A\u0646", "idle_end", true)
        toggle(card, "\u0636\u063A\u0637\u0629 \u0645\u0637\u0648\u0644\u0629 \u0639\u0644\u0649 \u062E\u0641\u0636 \u0627\u0644\u0635\u0648\u062A \u0644\u0644\u062A\u062D\u062F\u062B", "vol_talk", false)
        toggle(card, "\u0648\u0636\u0639 YOLO (\u062F\u0648\u0646 \u062A\u0623\u0643\u064A\u062F)", "yolo_mode", false)

        card = card(list, "\u0627\u0644\u0632\u0631 \u0627\u0644\u0639\u0627\u0626\u0645 \u0648\u0627\u0644\u062E\u0637\u0648\u0627\u062A")
        toggle(card, "\u0625\u062E\u0641\u0627\u0621 \u0632\u0631 \u0627\u0644\u0645\u0627\u064A\u0643 \u0627\u0644\u0639\u0627\u0626\u0645", "hide_mic_btn", false)
        label(card, "\u062D\u062F \u0627\u0644\u062E\u0637\u0648\u0627\u062A")
        segment(card, listOf("25" to "25", "50" to "50", "0" to "\u0645\u0641\u062A\u0648\u062D"), prefs.getInt("max_steps", 25).toString()) {
            prefs.edit().putInt("max_steps", it.toInt()).apply()
            showPage(true)
        }

        card = card(list, "\u0627\u0644\u0635\u0644\u0627\u062D\u064A\u0627\u062A")
        permission(card, "\u062A\u062D\u0643\u0645 \u0625\u0645\u0643\u0627\u0646\u064A\u0629 \u0627\u0644\u0648\u0635\u0648\u0644", isAccOn()) { open(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
        permission(card, "\u0627\u0644\u0638\u0647\u0648\u0631 \u0641\u0648\u0642 \u0627\u0644\u062A\u0637\u0628\u064A\u0642\u0627\u062A", Settings.canDrawOverlays(this)) {
            open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)
        }
        permission(card, "\u0627\u0644\u0645\u064A\u0643\u0631\u0648\u0641\u0648\u0646", hasMic()) { ask(Manifest.permission.RECORD_AUDIO) }
        if (Build.VERSION.SDK_INT >= 33) {
            permission(card, "\u0627\u0644\u0625\u0634\u0639\u0627\u0631\u0627\u062A", granted(Manifest.permission.POST_NOTIFICATIONS)) { ask(Manifest.permission.POST_NOTIFICATIONS) }
        }
        val battery = (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        permission(card, "\u0628\u0637\u0627\u0631\u064A\u0629 \u063A\u064A\u0631 \u0645\u0642\u064A\u062F\u0629", battery) { open(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }
        val photos = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        permission(card, "\u0627\u0644\u0635\u0648\u0631", granted(photos)) { ask(photos) }

        list.add(sndText(this, "\u062A\u0645 \u062A\u0637\u0648\u064A\u0631\u0647 \u0628\u0648\u0627\u0633\u0637\u0629 \u0627\u0628\u0648 \u0633\u0646\u062F", 12f, p.muted).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_RTL
        }, -1, -2, 20)
        list.add(sndText(this, "\u0623\u062B\u064A\u0631 v2.3.0", 12f, p.muted).apply { gravity = Gravity.CENTER }, -1, -2, 4)
    }

    private fun save(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
        showPage(true)
    }

    private fun card(list: LinearLayout, title: String): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SndGlass(p, dp(24).toFloat())
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        box.add(sndText(this, title, 16f, p.cyan, true))
        list.add(box, -1, -2, 12)
        return box
    }

    private fun label(card: LinearLayout, text: String) = card.add(sndText(this, text, 13f, p.muted), -1, -2, 12)

    private fun segment(card: LinearLayout, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
        val line = row()
        for ((value, name) in options) {
            val colors = if (value == current) intArrayOf(fade(p.cyan, 110), fade(p.emerald, 110)) else null
            line.addView(pill(name, 12f, colors) { onPick(value) }.apply { setPadding(dp(4), dp(10), dp(4), dp(10)) },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        card.add(line, -1, -2, 8)
    }

    private fun toggle(card: LinearLayout, text: String, key: String, default: Boolean) {
        val sw = SwitchCompat(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(p.text)
            isChecked = prefs.getBoolean(key, default)
            setOnCheckedChangeListener { v, on ->
                prefs.edit().putBoolean(key, on).apply()
                v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                if (key == "hide_mic_btn") MouseOverlayService.instance?.applyMicVisibility()
            }
        }
        card.add(sw, -1, -2, 14)
    }

    private fun keyField(card: LinearLayout, key: String, name: String) {
        label(card, name)
        val field = EditText(this).apply {
            setText(prefs.getString(key, ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textDirection = View.TEXT_DIRECTION_RTL
            setTextColor(p.text)
            textSize = 14f
            background = SndGlass(p, dp(20).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.add(field, -1, -2, 4)
        val line = row()
        line.addView(pill("\u062D\u0641\u0638") {
            prefs.edit().putString(key, field.text.toString().trim()).apply()
            toast("\u062A\u0645 \u0627\u0644\u062D\u0641\u0638")
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        line.addView(pill("\u0627\u062E\u062A\u0628\u0627\u0631 \u0627\u0644\u0627\u062A\u0635\u0627\u0644") { testGemini(field.text.toString().trim()) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        card.add(line, -1, -2, 6)
    }

    private fun permission(card: LinearLayout, name: String, ok: Boolean, action: () -> Unit) {
        val line = row()
        line.addView(sndText(this, name, 14f, p.text), LinearLayout.LayoutParams(0, -2, 1f))
        val state = pill(if (ok) "\u0645\u0641\u0639\u0651\u0644 \u2713" else "\u062A\u0641\u0639\u064A\u0644", 12f, null, action)
        state.setTextColor(if (ok) p.emerald else rgb("#F59E0B"))
        line.addView(state)
        card.add(line, -1, -2, 10)
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun ask(permission: String) {
        val key = "asked_$permission"
        // after a permanent refusal the system shows no dialog: open the app page instead
        if (granted(permission) || (prefs.getBoolean(key, false) && !ActivityCompat.shouldShowRequestPermissionRationale(this, permission))) {
            open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true)
        } else {
            prefs.edit().putBoolean(key, true).apply()
            ActivityCompat.requestPermissions(this, arrayOf(permission), 101)
        }
    }

    private fun open(action: String, forThisApp: Boolean = false) {
        val i = Intent(action)
        if (forThisApp) i.data = Uri.parse("package:$packageName")
        try {
            startActivity(i)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun testGemini(key: String) {
        if (key.isEmpty()) {
            toast("\u0623\u062F\u062E\u0644 \u0627\u0644\u0645\u0641\u062A\u0627\u062D \u0623\u0648\u0644\u0627\u064B")
            return
        }
        toast("\u062C\u0627\u0631\u064D \u0627\u0644\u0627\u062E\u062A\u0628\u0627\u0631...")
        Thread {
            var ok = false
            var code = 0
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$key"
                val body = """{"contents":[{"parts":[{"text":"ping"}]}]}""".toRequestBody("application/json".toMediaType())
                httpClient.newCall(Request.Builder().url(url).post(body).build()).execute().use { r ->
                    code = r.code
                    ok = r.isSuccessful
                }
            } catch (_: Exception) {
                ok = false
            }
            runOnUiThread {
                toast(if (ok) "\u062A\u0645 \u0627\u0644\u0627\u062A\u0635\u0627\u0644 \u0628\u0646\u062C\u0627\u062D"
                else "\u0641\u0634\u0644 \u0627\u0644\u0627\u062A\u0635\u0627\u0644" + if (code > 0) " (HTTP $code)" else "")
            }
        }.start()
    }

    private fun isAccOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val sp = TextUtils.SimpleStringSplitter(':').apply { setString(s) }
        val ex = "$packageName/${VoiceAccessibilityService::class.java.name}"
        while (sp.hasNext()) if (sp.next().equals(ex, true)) return true
        return false
    }
}
