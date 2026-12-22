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
    val reason: String = ""
)

object AiAgentClient {

    private const val MODEL = "gemini-3.8-flash"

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
        screenElements: String
    ): AgentAction = withContext(Dispatchers.IO) {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent?key=$apiKey"

        val prompt = """
You control an Android phone mouse cursor.
Screen size: ${screenWidth}x${screenHeight}
Current cursor: (${cursorX},${cursorY})
Visible UI elements:
$screenElements

User voice command: "$command"

Return ONLY valid JSON:
{"action":"tap|swipe|back|home|none","x":0,"y":0,"x2":0,"y2":0,"reason":"short reason"}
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

        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url(url).post(body).build()

        client.newCall(request).execute().use { response ->
            val raw = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                return@withContext AgentAction("none", reason = "HTTP ${response.code}")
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
            AgentAction(
                action = result.optString("action", "none"),
                x = result.optDouble("x", 0.0).toFloat(),
                y = result.optDouble("y", 0.0).toFloat(),
                x2 = result.optDouble("x2", 0.0).toFloat(),
                y2 = result.optDouble("y2", 0.0).toFloat(),
                reason = result.optString("reason", "")
            )
        }
    }
}
