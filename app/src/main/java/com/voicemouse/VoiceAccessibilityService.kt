package com.voicemouse

import android.graphics.Bitmap
import android.util.Base64
import android.view.Display
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.hypot

class VoiceAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: VoiceAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    private var volumeFired = false
    private var volumeHeld = false
    private val volumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val volumeTalk = Runnable {
        volumeFired = true
        MouseOverlayService.instance?.talk()
    }

    // long press on volume down talks; a short press still lowers the volume
    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            if (event.repeatCount > 0) return volumeHeld
            val on = getSharedPreferences("voicemouse_prefs", MODE_PRIVATE).getBoolean("vol_talk", false)
            volumeHeld = on && MouseOverlayService.instance != null
            if (volumeHeld) {
                volumeFired = false
                volumeHandler.postDelayed(volumeTalk, 500L)
            }
            return volumeHeld
        }
        if (!volumeHeld) return false
        volumeHeld = false
        volumeHandler.removeCallbacks(volumeTalk)
        if (!volumeFired) {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).adjustSuggestedStreamVolume(
                android.media.AudioManager.ADJUST_LOWER,
                android.media.AudioManager.USE_DEFAULT_STREAM_TYPE,
                android.media.AudioManager.FLAG_SHOW_UI)
        }
        return true
    }


    override fun onDestroy() {
        SndFx.release(this)
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun getCurrentPackageName(): String {
        return rootInActiveWindow?.packageName?.toString() ?: "unknown"
    }

    private val lastNodes = mutableListOf<AccessibilityNodeInfo>()

    fun nodeTarget(id: Int): Triple<Float, Float, String>? {
        val n = lastNodes.getOrNull(id) ?: return null
        if (!n.refresh() || !n.isVisibleToUser) return null
        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.isEmpty) return null
        val label = listOfNotNull(n.text, n.contentDescription, n.viewIdResourceName).joinToString(" ").lowercase()
        return Triple(r.exactCenterX(), r.exactCenterY(), label)
    }

    fun pasteButton(): Triple<Float, Float, String>? {
        val i = lastNodes.indexOfFirst { n ->
            !n.isEditable && listOf(n.text, n.contentDescription).any {
                val s = it?.toString()?.trim()?.lowercase()
                s == "paste" || s == "\u0644\u0635\u0642"
            }
        }
        return if (i < 0) null else nodeTarget(i)
    }

    fun hasPasswordField(): Boolean {
        fun scan(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || depth > 40) return false
            if (n.isPassword && n.isVisibleToUser) return true
            for (i in 0 until n.childCount) if (scan(n.getChild(i), depth + 1)) return true
            return false
        }
        return scan(rootInActiveWindow, 0)
    }

    fun pasteFocused(): Boolean =
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.ACTION_PASTE) ?: false

    suspend fun tapAwait(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        performTap(x, y) { ok -> if (cont.isActive) cont.resume(ok) }
    }

    fun dumpScreenElements(maxItems: Int = 120): String {
        val root = rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val items = mutableListOf<String>()
        val rect = Rect()
        lastNodes.clear()
        val real = android.util.DisplayMetrics().also {
            (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(it)
        }

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || items.size >= maxItems) return
            val label = when {
                !node.text.isNullOrBlank() -> node.text.toString().trim()
                !node.contentDescription.isNullOrBlank() -> node.contentDescription.toString().trim()
                !node.hintText.isNullOrBlank() -> "hint:${node.hintText}"
                else -> ""
            }
            val interesting = node.isVisibleToUser &&
                (label.isNotEmpty() || node.isClickable || node.isEditable)
            if (interesting) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    val clean = label.ifEmpty { node.viewIdResourceName?.substringAfterLast('/').orEmpty() }.replace("\n", " ").take(45)
                    val tag = when {
                        node.isEditable -> "edit"
                        node.isClickable -> "click"
                        else -> "info"
                    }
                    val st = buildString {
                            if (node.isCheckable) append(if (node.isChecked) "|ON" else "|OFF")
                            if (node.isSelected) append("|SEL")
                            if (!node.isEnabled) append("|DIS")
                        }
                        items.add("#${lastNodes.size} [$tag$st] (${cx * 1000 / real.widthPixels},${cy * 1000 / real.heightPixels}) \"$clean\"")
                lastNodes.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                if (items.size >= maxItems) break
                traverse(node.getChild(i))
            }
        }

        try {
            val allWins = windows
            if (!allWins.isNullOrEmpty()) {
                allWins.sortedBy { if (it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) 1 else 0 }
                    .forEach { w ->
                        val wr = w.root ?: return@forEach
                        if (wr.packageName?.toString() != packageName && w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                            traverse(wr)
                        }
                    }
            }
        } catch (_: Exception) {}
        if (items.isEmpty()) traverse(root)
        return if (items.isEmpty()) "EMPTY_SCREEN" else items.joinToString("\n")
    }

    fun typeText(text: String, targetX: Float? = null, targetY: Float? = null): Boolean {
        val root = rootInActiveWindow ?: return false

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            return applyText(focused, text)
        }

        val editables = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && node.isEditable) {
                editables.add(node)
            }
            for (i in 0 until node.childCount) {
                collect(node.getChild(i))
            }
        }
        collect(root)
        if (editables.isEmpty()) return false

        val chosen = if (targetX != null && targetY != null && (targetX > 0f || targetY > 0f)) {
            val r = Rect()
            editables.minByOrNull { node ->
                node.getBoundsInScreen(r)
                hypot((r.centerX() - targetX).toDouble(), (r.centerY() - targetY).toDouble())
            } ?: editables.first()
        } else {
            editables.first()
        }

        chosen.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return applyText(chosen, text)
    }

    private fun applyText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun submitFocused(): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return false
    }

    fun performTap(x: Float, y: Float, onComplete: ((Boolean) -> Unit)? = null) {
        SndFx.ripple(this, x, y)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 70)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onComplete?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                onComplete?.invoke(false)
            }
        }, null)
    }

    fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 350,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onComplete?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                onComplete?.invoke(false)
            }
        }, null)
    }

    fun scrollDown(width: Int, height: Int, onComplete: ((Boolean) -> Unit)? = null) {
        val cx = width / 2f
        performSwipe(cx, height * 0.78f, cx, height * 0.25f, 380, onComplete)
    }

    fun scrollUp(width: Int, height: Int, onComplete: ((Boolean) -> Unit)? = null) {
        val cx = width / 2f
        performSwipe(cx, height * 0.28f, cx, height * 0.78f, 380, onComplete)
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun takeScreenshotAction(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        }
        return false
    }


    private fun drawVisionGrid(src: Bitmap): Bitmap {
        return try {
            val b = src.copy(Bitmap.Config.ARGB_8888, true)
            val c = android.graphics.Canvas(b)
            val w = b.width.toFloat()
            val h = b.height.toFloat()
            val lineP = android.graphics.Paint().apply {
                color = android.graphics.Color.argb(95, 0, 229, 255)
                strokeWidth = 1.5f
            }
            val txtP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.argb(190, 255, 255, 0)
                textSize = (w * 0.022f).coerceIn(14f, 26f)
                setShadowLayer(2f, 1f, 1f, android.graphics.Color.BLACK)
            }
            for (i in 1..9) {
                val gx = w * i / 10f
                val gy = h * i / 10f
                c.drawLine(gx, 0f, gx, h, lineP)
                c.drawLine(0f, gy, w, gy, lineP)
                c.drawText("${i * 100}", gx + 3f, txtP.textSize + 2f, txtP)
                c.drawText("${i * 100}", 4f, gy - 4f, txtP)
            }
            b
        } catch (_: Exception) { src }
    }

    suspend fun captureScreenBase64(maxWidth: Int = 960, quality: Int = 70): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                result.hardwareBuffer.close()
                                if (bmp == null) { cont.resume(null); return }
                                val scale = if (bmp.width > maxWidth) maxWidth.toFloat() / bmp.width else 1f
                                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                                val out = ByteArrayOutputStream()
                                drawVisionGrid(scaled).compress(Bitmap.CompressFormat.JPEG, quality, out)
                                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                bmp.recycle(); if (scaled != bmp) scaled.recycle(); hw.recycle()
                                cont.resume(b64)
                            } catch (_: Exception) {
                                cont.resume(null)
                            }
                        }
                        override fun onFailure(errorCode: Int) {
                            cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                cont.resume(null)
            }
        }
    }


    fun performLongPress(x: Float, y: Float, durationMs: Long = 750L, onComplete: ((Boolean) -> Unit)? = null) {
        SndFx.ripple(this, x, y)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onComplete?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                onComplete?.invoke(false)
            }
        }, null)
    }

}
