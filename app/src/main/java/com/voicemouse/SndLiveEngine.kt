package com.voicemouse

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SndConfig(
    val keys: List<String>,
    val model: String,
    val thinking: String,
    val silenceMs: Int,
    val steer: Boolean,
    val aec: Boolean,
    val instruction: String,
    val speaker: SndVoice?,
    val idleEnd: Boolean
)

interface SndHost {
    suspend fun runTool(name: String, args: JSONObject): JSONObject
    suspend fun frame(): String?
    fun bubble(text: String)
    fun busy(working: Boolean)
    fun isStop(text: String): Boolean
    fun ended(reason: String)
    fun failed(reason: String, pendingText: String?)
}

/** One Gemini Live (BidiGenerateContent) session. All state is touched on the main thread. */
class SndLiveEngine(
    private val cfg: SndConfig,
    private val scope: CoroutineScope,
    private val host: SndHost
) {
    private class Call(val id: String, val name: String, val args: JSONObject, val gen: Int)

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val models = listOf(cfg.model, if (cfg.model == "gemini-live-1") "gemini-4-live" else "gemini-live-1")
    private val combos = models.flatMap { m -> cfg.keys.map { k -> m to k } }
    private var combo = 0
    private var failures = 0
    private var reconnects = 0
    private var gen = 0

    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var stopped = false
    @Volatile private var micOn = false

    private var handle: String? = null
    private val pendingText = mutableListOf<String>()
    private val calls = Channel<Call>(Channel.UNLIMITED)
    private val cancelled = mutableSetOf<String>()
    private var waiting = 0
    private var serverBusy = false
    private var worker: Job? = null
    private var frames: Job? = null
    private var watchdog: Job? = null
    private var recorder: Thread? = null
    private var lastActivity = SystemClock.elapsedRealtime()
    private var lastFrameAt = 0L
    private var lastFrameHash = 0
    private val said = StringBuilder()
    private val heard = StringBuilder()
    private val checkStop = Runnable {
        val t = heard.toString().trim()
        heard.setLength(0)
        if (t.isNotEmpty() && host.isStop(t)) stop("stopped")
    }

    val listening: Boolean get() = micOn

    fun start(withMic: Boolean, firstText: String?) {
        if (!firstText.isNullOrBlank()) pendingText.add(firstText)
        worker = scope.launch { for (c in calls) execute(c) }
        frames = scope.launch {
            while (!stopped) {
                delay(1500L)
                if (ready && waiting == 0 && (micOn || serverBusy)) sendFrame()
            }
        }
        watchdog = scope.launch {
            while (!stopped) {
                delay(2000L)
                val quiet = SystemClock.elapsedRealtime() - lastActivity
                val idle = waiting == 0 && pendingText.isEmpty()
                // typed-only sessions close 30s after the answer, voice sessions after 2 quiet minutes
                if (idle && ((!micOn && !serverBusy && quiet > 30000L) || (cfg.idleEnd && quiet > 120000L))) stop("idle")
            }
        }
        if (withMic) enableMic()
        connect()
    }

    fun sendText(text: String) {
        touch()
        if (!ready || (!cfg.steer && (serverBusy || waiting > 0))) {
            pendingText.add(text)
        } else {
            send(JSONObject().put("realtimeInput", JSONObject().put("text", text)))
            serverBusy = true
        }
    }

    fun stop(reason: String) {
        if (stopped) return
        stopped = true
        ready = false
        micOn = false
        main.removeCallbacks(checkStop)
        worker?.cancel()
        frames?.cancel()
        watchdog?.cancel()
        calls.close()
        socket?.close(1000, null)
        socket = null
        cfg.speaker?.release()
        host.ended(reason)
    }

    private fun touch() {
        lastActivity = SystemClock.elapsedRealtime()
    }

    private fun send(json: JSONObject) {
        socket?.send(json.toString())
    }

    private fun connect() {
        if (stopped) return
        ready = false
        val myGen = ++gen
        val key = combos[combo].second
        val url = "https://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + key
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(setupMessage().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = post(myGen, text)

            // the server also delivers JSON in binary frames
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = post(myGen, bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                main.post { dropped(myGen, "$code $reason") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val why = response?.let { "HTTP " + it.code } ?: t.javaClass.simpleName
                main.post { dropped(myGen, why) }
            }
        })
        main.postDelayed({
            if (!stopped && gen == myGen && !ready) {
                socket?.cancel()
                dropped(myGen, "setup timeout")
            }
        }, 12000L)
    }

    private fun post(myGen: Int, raw: String) {
        main.post {
            if (stopped || gen != myGen) return@post
            try {
                handleMessage(JSONObject(raw))
            } catch (_: Exception) {
            }
        }
    }

    private fun dropped(myGen: Int, why: String) {
        if (stopped || gen != myGen) return
        gen++
        val wasReady = ready
        ready = false
        socket = null
        val quota = listOf("429", "quota", "exhaust", "rate").any { why.contains(it, true) }
        if (wasReady && !quota && reconnects < 3) {
            reconnects++
            main.postDelayed({ connect() }, 500L * reconnects)
            return
        }
        if (!wasReady && handle != null) {
            handle = null
            connect()
            return
        }
        handle = null
        failures++
        if (failures >= combos.size) {
            val text = pendingText.lastOrNull()
            pendingText.clear()
            host.failed(why.take(120), text)
            stop("failed")
            return
        }
        combo = (combo + 1) % combos.size
        host.bubble("\u200F" + "\u062A\u0628\u062F\u064A\u0644 \u0627\u0644\u0645\u0641\u062A\u0627\u062D \u0623\u0648 \u0627\u0644\u0645\u0648\u062F\u064A\u0644...")
        main.postDelayed({ connect() }, 600L)
    }

    private fun handleMessage(msg: JSONObject) {
        if (msg.has("setupComplete")) {
            ready = true
            failures = 0
            val queued = pendingText.toList()
            pendingText.clear()
            queued.forEach { sendText(it) }
        }
        msg.optJSONObject("sessionResumptionUpdate")?.let {
            val h = it.optString("newHandle")
            if (it.optBoolean("resumable") && h.isNotEmpty()) handle = h
        }
        if (msg.has("goAway") && waiting == 0) {
            socket?.close(1000, null)
            gen++
            connect()
            return
        }
        msg.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            for (i in 0 until ids.length()) cancelled.add(ids.getString(i))
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { list ->
            touch()
            for (i in 0 until list.length()) {
                val f = list.getJSONObject(i)
                waiting++
                host.busy(true)
                calls.trySend(Call(f.optString("id"), f.optString("name"), f.optJSONObject("args") ?: JSONObject(), gen))
            }
        }
        val content = msg.optJSONObject("serverContent") ?: return
        content.optJSONObject("inputTranscription")?.optString("text")?.let {
            if (it.isNotEmpty()) {
                touch()
                heard.append(it)
                main.removeCallbacks(checkStop)
                main.postDelayed(checkStop, 900L)
            }
        }
        content.optJSONObject("outputTranscription")?.optString("text")?.let {
            if (it.isNotEmpty()) {
                touch()
                serverBusy = true
                said.append(it)
                host.bubble(said.toString())
            }
        }
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val data = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data").orEmpty()
                if (data.isNotEmpty()) cfg.speaker?.play(data)
            }
        }
        if (content.has("modelTurn")) {
            touch()
            serverBusy = true
        }
        if (content.optBoolean("interrupted")) {
            said.setLength(0)
            cfg.speaker?.interrupt()
        }
        if (content.optBoolean("turnComplete")) {
            touch()
            cfg.speaker?.say(said.toString())
            said.setLength(0)
            reconnects = 0
            serverBusy = content.optString("interactionStatus") == "IN_PROGRESS"
            if (!serverBusy && waiting == 0 && pendingText.isNotEmpty()) sendText(pendingText.removeAt(0))
        }
    }

    private suspend fun execute(c: Call) {
        try {
            if (c.id in cancelled) return
            val result = try {
                host.runTool(c.name, c.args)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "tool failed")
            }
            if (stopped || c.id in cancelled) return
            lastFrameHash = 0
            sendFrame()
            // ids of a dropped connection are still valid after a session resumption
            if (c.gen == gen || handle != null) {
                send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(
                    JSONObject().put("id", c.id).put("name", c.name).put("response", result)))))
                serverBusy = true
            }
        } finally {
            waiting--
            touch()
            if (waiting == 0) host.busy(false)
        }
    }

    private suspend fun sendFrame() {
        val now = SystemClock.elapsedRealtime()
        if (!ready || now - lastFrameAt < 1000L) return
        lastFrameAt = now
        val b64 = host.frame() ?: return
        if (b64.hashCode() == lastFrameHash) return
        lastFrameHash = b64.hashCode()
        send(JSONObject().put("realtimeInput", JSONObject().put("video",
            JSONObject().put("mimeType", "image/jpeg").put("data", b64))))
    }

    @SuppressLint("MissingPermission")
    fun enableMic() {
        if (micOn || stopped) return
        micOn = true
        touch()
        recorder = Thread {
            var rec: AudioRecord? = null
            var echo: AcousticEchoCanceler? = null
            var noise: NoiseSuppressor? = null
            try {
                val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200) * 2)
                if (cfg.aec && AcousticEchoCanceler.isAvailable()) {
                    echo = AcousticEchoCanceler.create(rec.audioSessionId)
                    echo?.setEnabled(true)
                }
                if (NoiseSuppressor.isAvailable()) {
                    noise = NoiseSuppressor.create(rec.audioSessionId)
                    noise?.setEnabled(true)
                }
                rec.startRecording()
                val buf = ByteArray(3200)
                while (micOn && !stopped) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n > 0) SndLevel.update(buf, n)
                    val ws = socket
                    if (n > 0 && ready && cfg.speaker?.blocksMic != true && ws != null && ws.queueSize() < 500000L) {
                        val data = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                        ws.send("{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$data\"}}}")
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                rec?.release()
                SndLevel.set(0f)
                echo?.release()
                noise?.release()
                main.post { if (!stopped && micOn) { micOn = false; host.bubble("\u200F" + "\u062A\u0639\u0630\u0631 \u0641\u062A\u062D \u0627\u0644\u0645\u064A\u0643\u0631\u0648\u0641\u0648\u0646") } }
            }
        }.also { it.start() }
    }

    private fun setupMessage(): JSONObject {
        val generation = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        if (cfg.thinking == "low" || cfg.thinking == "medium") {
            generation.put("thinkingConfig", JSONObject().put("thinkingLevel", cfg.thinking.uppercase()))
        }
        val resume = JSONObject()
        handle?.let { resume.put("handle", it) }
        val setup = JSONObject()
            .put("model", "models/" + combos[combo].first)
            .put("generationConfig", generation)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", cfg.instruction))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations())))
            .put("realtimeInputConfig", JSONObject()
                .put("automaticActivityDetection", JSONObject().put("silenceDurationMs", cfg.silenceMs))
                .put("activityHandling", if (cfg.steer) "START_OF_ACTIVITY_INTERRUPTS" else "NO_INTERRUPTION"))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("sessionResumption", resume)
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
        return JSONObject().put("setup", setup)
    }

    private fun declarations(): JSONArray {
        val out = JSONArray()
        fun add(name: String, desc: String, vararg params: String) {
            val d = JSONObject().put("name", name).put("description", desc).put("behavior", "NON_BLOCKING")
            if (params.isNotEmpty()) {
                val props = JSONObject()
                for (p in params) {
                    val (key, type) = p.split(":")
                    props.put(key, JSONObject().put("type", type))
                }
                d.put("parameters", JSONObject().put("type", "OBJECT").put("properties", props))
            }
            out.put(d)
        }
        add("look_screen", "List visible UI elements with their ids, the current app and battery level.")
        add("tap", "Tap an element by id, or at x,y (0..1000).", "id:INTEGER", "x:NUMBER", "y:NUMBER")
        add("long_press", "Long press an element by id, or at x,y (0..1000).", "id:INTEGER", "x:NUMBER", "y:NUMBER")
        add("type", "Set the text of an input field.", "text:STRING", "id:INTEGER", "x:NUMBER", "y:NUMBER")
        add("paste", "Paste the clipboard into the focused field.")
        add("submit", "Press the keyboard enter/search/send key.")
        add("swipe", "Swipe from x,y to x2,y2 (0..1000). Swipe upward to scroll down.", "x:NUMBER", "y:NUMBER", "x2:NUMBER", "y2:NUMBER")
        add("back", "Go back.")
        add("home", "Go to the home screen.")
        add("recents", "Open recent apps.")
        add("open_app", "Open an installed app by name.", "name:STRING")
        add("open_setting", "Open a system settings page: wifi, bluetooth, battery, display, sound, apps, location.", "name:STRING")
        add("screenshot", "Save a screenshot to the gallery.")
        add("share_latest_screenshot", "Share the newest image to an app.", "app:STRING")
        add("set_alarm", "Set an alarm (24h clock).", "hour:INTEGER", "minute:INTEGER", "label:STRING")
        add("set_timer", "Start a countdown timer.", "seconds:INTEGER", "label:STRING")
        add("reply_text", "Show a written answer to the user in the floating bubble.", "text:STRING")
        return out
    }
}
