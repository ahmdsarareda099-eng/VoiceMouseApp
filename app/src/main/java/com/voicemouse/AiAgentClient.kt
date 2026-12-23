package com.voicemouse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AgentAction(
    val action: String,
    val x: Float = 0f,
    val y: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val text: String = "",
    val appName: String = "",
    val reason: String = ""
)

object AiAgentClient {

    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
        "gemini-3.8-flash"
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun decideAction(
        apiKey: String,
        command: String,
        screenWidth: Int,
        screenHeight: Int,
        cursorX: Int,
        cursorY: Int,
        screenElements: String,
        currentPackage: String = "unknown",
        stepNumber: Int = 1,
        maxSteps: Int = 8,
        history: String = "none",
        installedApps: String = ""
    ): AgentAction = withContext(Dispatchers.IO) {
        val prompt = """
You are an autonomous Android agent controlling the phone step by step.
User goal (may be in Arabic or English): "$command"
Step: $stepNumber / $maxSteps
Screen size: ${screenWidth}x${screenHeight}
Current cursor: (${cursorX},${cursorY})
Current app package: $currentPackage
Previous steps:
$history

Installed apps (use exact label for open_app):
$installedApps

Visible UI elements ([edit] = text input, [click] = clickable, [info] = text):
$screenElements

Available actions:
- open_app: launch an app directly by appName (PREFERRED over searching app drawer)
- tap: click at (x, y)
- type: enter text into an [edit] field near (x, y)
- submit: press keyboard Enter/Search on focused input after typing
- scroll_down: scroll screen down
- scroll_up: scroll screen up
- swipe: swipe from (x, y) to (x2, y2)
- back: press Android back
- home: go to home screen
- wait: wait for app/screen to load
- done: goal is visibly completed

Rules:
- If the user asks to open an app and it is not open yet, use open_app with the matching installed app label.
- After typing a search query, use "submit" if no visible Send/Search button is obvious.
- Use "done" ONLY when the entire user goal is finished.

Return ONLY valid JSON:
{"action":"open_app|tap|type|submit|scroll_down|scroll_up|swipe|back|home|wait|done","x":0,"y":0,"x2":0,"y2":0,"text":"","appName":"","reason":"short reason"}
""".trimIndent()

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.1)
            })
        }

        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        var lastError = "No model responded"

        for (model in MODELS) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
                val body = payload.toString().toRequestBody(jsonMedia)
                val request = Request.Builder().url(url).post(body).build()

                client.newCall(request).execute().use { response ->
                    val raw = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        lastError = "$model HTTP ${response.code}"
                        if (response.code == 503 || response.code == 429 || response.code == 404) {
                            return@use
                        }
                        return@withContext AgentAction("done", reason = lastError)
                    }

                    val root = JSONObject(raw)
                    val text = root
                        .getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")

                    val result = JSONObject(text)
                    val why = result.optString("reason", "")
                    return@withContext AgentAction(
                        action = result.optString("action", "done"),
                        x = result.optDouble("x", 0.0).toFloat(),
                        y = result.optDouble("y", 0.0).toFloat(),
                        x2 = result.optDouble("x2", 0.0).toFloat(),
                        y2 = result.optDouble("y2", 0.0).toFloat(),
                        text = result.optString("text", ""),
                        appName = result.optString("appName", ""),
                        reason = "[$model] $why"
                    )
                }
            } catch (e: Exception) {
                lastError = "$model error: ${e.message}"
            }
        }

        AgentAction("done", reason = lastError)
    }
}
