package com.voicemouse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    @Volatile private var lastW = 1080f
    @Volatile private var lastH = 2400f
    @Volatile private var lastForceNorm = false


    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.8-flash"
    )

    @Volatile var lastModelUsed: String = ""
    @Volatile var lastError: String = ""

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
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
        maxSteps: Int = 25,
        history: String = "none",
        installedApps: String = "",
        screenshotBase64: String? = null
    ): AgentAction = withContext(Dispatchers.IO) {
        lastW = screenWidth.toFloat()
        lastH = screenHeight.toFloat()
        lastForceNorm = (!screenshotBase64.isNullOrBlank() && (screenElements == "EMPTY_SCREEN" || screenElements.length < 350))

        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm (EEEE)", Locale.ENGLISH).format(Date())
        val prompt = """
You are a reliable autonomous Android agent executing complex multi-step user goals one step at a time.

User goal (Arabic or English): "$command"
Step: $stepNumber / $maxSteps
Orientation: ${if (screenWidth > screenHeight) "LANDSCAPE" else "PORTRAIT"}.\nScreen size: ${screenWidth}x${screenHeight}${if (!screenshotBase64.isNullOrBlank()) "\nVISION MODE: When choosing (x,y) from the attached screenshot image (not Screen elements), return normalized 0..1000 coords (x: 0=left..1000=right, y: 0=top..1000=bottom) and set \"norm\": true in JSON." else ""}
Current cursor: ($cursorX,$cursorY)
Current local time: $nowStr
Current app package: $currentPackage
Previous steps:
$history

${if (stepNumber <= 2 || currentPackage.contains("launcher", true) || currentPackage.contains("home", true)) "${if (stepNumber <= 2 || currentPackage.contains("launcher", true) || currentPackage.contains("home", true)) "Installed apps (for open_app):\n" + installedApps else "Installed apps: omitted (already inside app)"}" else "Installed apps: omitted (already inside app)"}

Visible UI elements ([tag|state] (x,y) "text"; states: ON=checked, OFF=unchecked, SEL=selected, DIS=disabled):
$screenElements

Strict planning rules:
1. Break complex goals into small concrete steps and execute ONLY the single best next step now.
2. Check Previous steps carefully. If a tap/action did NOT advance the goal or change the screen, DO NOT repeat the exact same coordinates. Try scrolling, tapping a different element, pressing back, or using open_app.
3. Prefer open_app to jump directly into an app by name instead of hunting on the home screen.
4. For typing into a search bar or input field, use action "type" with the field coordinates (x,y) and exact "text" (preserve Arabic/English exactly as the user wants). Follow with "submit" if needed to trigger search/send.
5. Once the final requested action is clearly executed (e.g. alarm/timer set, message or photo sent, screenshot sent, or target screen opened), IMMEDIATELY return "done" on the very next step! NEVER repeat a completed action or keep tapping after finishing.
6. Never guess risky irreversible actions (sending money, deleting files, publishing). If unsure, explain in "reason" and return "done".
7. For screenshot requests ("screenshot", "\u0633\u0643\u0631\u064a\u0646 \u0634\u0648\u062a", "\u0644\u0642\u0637\u0629 \u0634\u0627\u0634\u0629"), ALWAYS use action "screenshot" - NEVER open the Camera app!
8. Do NOT press "home" or "back" when you are already inside the target app unless you are clearly on the wrong screen.
9. For "take a screenshot and send it to app X": call "screenshot" ONCE ONLY (never twice!). If Previous steps already shows "screenshot", IMMEDIATELY call "open_app" for X. Attach ONLY the newest screenshot once, tap Send ONCE, then IMMEDIATELY return "done" so you NEVER send duplicates.
10. To set an alarm (e.g. 5:00 AM, 7:30 PM), ALWAYS use action "set_alarm" with "x"=hour (0..23), "y"=minute (0..59), and "text"=optional label. NEVER scroll the Clock wheel manually!
11. To set a countdown timer (e.g. 10 minutes), ALWAYS use action "set_timer" with "x"=total seconds, and "text"=optional label.
12. Attached screenshots have a faint cyan 100..900 grid overlay (0=left/top, 1000=right/bottom) to help you read exact normalized (x,y) positions!
13. After taking a screenshot, use action "share_latest_screenshot" with "appName"=target app (e.g. "WhatsApp", "Gemini", "Telegram") to share it directly instead of opening file picker.
14. To open a system setting directly, use action "open_setting" with "text" = wifi | bluetooth | battery | display | sound | apps | location.
15. STREAMING GUARD: In AI chat apps (Gemini/Claude/ChatGPT/DeepSeek), NEVER tap "Copy" or leave the app while a reply is STILL generating! If a Stop/Cancel generating button is visible OR the code is not yet closed with </html>/```, ALWAYS return action "wait" until generation completely finishes and bottom action buttons (like/dislike/share) appear.
16. To paste clipboard content into a focused input/editor (Termux/Acode), use action "paste" directly (or tap the visible "Paste" button).
17. When a button has an exact label in Screen elements (e.g. "Copy", "Share", "Send", "\u0646\u0633\u062e", "\u0625\u0631\u0633\u0627\u0644"), ALWAYS use its exact pixel (x,y) from Screen elements (norm=false) instead of guessing from the image. NEVER confuse Copy (two squares) with Share (three connected dots)!
18. Right after \n19. COPY GUARD: NEVER tap Copy/\u0646\u0633\u062e twice. After tapping Copy ONCE (or seeing a checkmark / Copied / \u062a\u0645 \u0627\u0644\u0646\u0633\u062e), the code is already in clipboard; IMMEDIATELY move to the next step (open Acode / paste).\n20. CONVERSATIONAL REPLY & LIVE STEERING: If the user is only greeting, checking if you hear them, or asking a question (without asking to tap/open/navigate), return JSON {\\n21. OPEN-ONLY GUARD: If the user only asked to open/enter an app (e.g. open YouTube, go to WhatsApp/store) with NO extra task, call open_app ONCE and IMMEDIATELY return {\"action\":\"done\"} on the next step. NEVER tap the search bar or type the app's own name inside itself."action\":\"reply\",\"text\":\"<short natural Arabic reply>\"} immediately and do NOT touch the screen. If history contains USER_STEER:, STOP the old conflicting path and obey USER_STEER immediately."type" in any chat app when the user asked to send, IMMEDIATELY tap the visible Send button or call "submit" on the very next step.
7. Arabic-Indic digits match Western digits: 0=\u0660, 1=\u0661, 2=\u0662, 3=\u0663, 4=\u0664, 5=\u0665, 6=\u0666, 7=\u0667, 8=\u0668, 9=\u0669. Map math words (darb/multiply -> x/*, taqsim/divide -> /, zaid/plus -> +, naqis/minus -> -, yusawi/equals -> =) to the exact visible button.
8. For alarms or timers with relative time (e.g., "after 2 minutes"), ALWAYS compute the exact target hour and minute from "Current local time" above and set it precisely.

Allowed actions (return ONLY one JSON object, no markdown):
{"action":"open_app","appName":"exact app name","reason":"short reason"}
{"action":"tap","x":540,"y":1200,"reason":"short reason"}
{"action":"long_press","x":540,"y":1200,"reason":"open context menu/hold"}
{"action":"type","x":540,"y":300,"text":"text to type","reason":"short reason"}
{"action":"submit","reason":"press IME search/enter"}
{"action":"scroll_down","reason":"reveal more items"}
{"action":"scroll_up","reason":"scroll back up"}
{"action":"swipe","x":540,"y":1600,"x2":540,"y2":400,"reason":"short reason"}
{"action":"back","reason":"go back"}
{"action":"home","reason":"go home"}
{"action":"wait","reason":"wait for loading"}
{"action":"done","reason":"final status summary"}
""".trimIndent()

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                val partsArr = JSONArray().put(JSONObject().put("text", prompt))
            if (!screenshotBase64.isNullOrBlank()) {
                partsArr.put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", screenshotBase64)
                }))
            }
            put("parts", partsArr)
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
                put("maxOutputTokens", 150)
                put("maxOutputTokens", 150)
                put("responseMimeType", "application/json")
            })
        }.toString().toRequestBody("application/json".toMediaType())

        var errMsg = "No response"
        val keys = apiKey.split(",", "\n", ";", " ").map { it.trim() }.filter { it.length > 10 }.distinct().ifEmpty { listOf(apiKey.trim()) }

        for (attempt in 0..1) {
            for (curKey in keys) {
                for (model in MODELS) {
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$curKey"
                    val req = Request.Builder().url(url).post(payload).build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.isSuccessful) {
                            val raw = extractModelText(body)
                            val parsed = parseAction(raw)
                            if (parsed != null) {
                                lastModelUsed = model
                                lastError = ""
                                return@withContext parsed
                            }
                            errMsg = "Invalid JSON from $model"
                        } else {
                            errMsg = "$model HTTP${resp.code}"
                            if (resp.code == 400 || resp.code == 401 || resp.code == 403) {
                                lastError = errMsg
                                return@withContext AgentAction("done", reason = "API Error $errMsg")
                            }
                        }
                    }
                } catch (e: Exception) {
                    errMsg = "$model:${e.message ?: "network error"}"
                }
            }
            if (attempt == 0) delay(900)
        }
        }
        lastError = errMsg
        AgentAction("done", reason = "AI unavailable ($errMsg)")
    }

    private fun extractModelText(body: String): String {
        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return ""
        val parts = content.optJSONArray("parts") ?: return ""
        if (parts.length() == 0) return ""
        return parts.getJSONObject(0).optString("text", "")
    }

    private fun parseAction(raw: String): AgentAction? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return try {
            val j = JSONObject(cleaned.substring(start, end + 1))
            val act = j.optString("action", "").trim().lowercase()
            if (act.isEmpty()) return null
            val isNorm = j.optBoolean("norm", false) || lastForceNorm
            fun nx(k: String): Float { val v = j.optDouble(k, 0.0).toFloat(); return (if (isNorm && v in 0f..1000f) (v / 1000f) * lastW else v).coerceIn(0f, lastW) }
            fun ny(k: String): Float { val v = j.optDouble(k, 0.0).toFloat(); return (if (isNorm && v in 0f..1000f) (v / 1000f) * lastH else v).coerceIn(0f, lastH) }
            AgentAction(
                action = act,
                x = nx("x"),
                y = ny("y"),
                x2 = nx("x2"),
                y2 = ny("y2"),
                text = j.optString("text", ""),
                appName = j.optString("appName", ""),
                reason = j.optString("reason", "")
            )
        } catch (_: Exception) {
            null
        }
    }
}
