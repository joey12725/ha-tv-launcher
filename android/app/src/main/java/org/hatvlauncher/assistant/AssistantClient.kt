package org.hatvlauncher.assistant

import android.util.Log
import org.hatvlauncher.App
import org.hatvlauncher.config.AssistantConfig
import org.hatvlauncher.demo.DemoData
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * One-shot chat turns against an OpenAI-compatible Chat Completions endpoint (a Hermes agent's API
 * server by default). The conversation lives only in the open panel; nothing is stored on the TV.
 */
class AssistantClient(private val app: App) {
    data class Turn(val role: String, val text: String)

    private val cfg: AssistantConfig? get() = app.config.assistant

    /** Configured, or demo mode (which answers with setup instructions). */
    val enabled get() = cfg != null || app.config.demo
    val name get() = cfg?.name ?: "Assistant"

    /** Blocking; call off the main thread. */
    fun ask(history: List<Turn>): Result<String> {
        val c = cfg ?: return if (app.config.demo) Result.success(DemoData.ASSISTANT_REPLY)
            else Result.failure(Exception("No assistant is set up for this TV"))
        val body = requestBody(c, history)
        val req = Request.Builder().url("${c.url}/chat/completions")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        if (c.apiKey.isNotBlank()) req.header("Authorization", "Bearer ${c.apiKey}")
        c.headers.forEach { (k, v) -> req.header(k, v) }
        val http = app.http.newBuilder()
            .readTimeout(c.timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .callTimeout(c.timeoutSeconds.toLong() + 10, TimeUnit.SECONDS)
            .build()
        return try {
            http.newCall(req.build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                when {
                    r.code == 401 || r.code == 403 -> Result.failure(Exception("${c.name} refused the API key (HTTP ${r.code})"))
                    !r.isSuccessful -> Result.failure(Exception("${c.name}: ${errorMessage(text) ?: "HTTP ${r.code}"}"))
                    else -> replyText(text)?.let { Result.success(it) }
                        ?: Result.failure(Exception("${c.name} sent an empty reply"))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ask failed", e)
            Result.failure(Exception("Couldn't reach ${c.name}"))
        }
    }

    companion object {
        private const val TAG = "Assistant"

        fun requestBody(c: AssistantConfig, history: List<Turn>): JSONObject {
            val messages = JSONArray()
            c.systemPrompt?.let { messages.put(JSONObject().put("role", "system").put("content", it)) }
            history.forEach { messages.put(JSONObject().put("role", it.role).put("content", it.text)) }
            return JSONObject().put("model", c.model).put("messages", messages).put("stream", false)
        }

        /** choices[0].message.content as a string, or the text parts of a content array. */
        fun replyText(json: String): String? {
            val msg = runCatching { JSONObject(json) }.getOrNull()
                ?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
            val content = msg.opt("content")
            val text = when (content) {
                is String -> content
                is JSONArray -> (0 until content.length()).mapNotNull { i ->
                    content.optJSONObject(i)?.takeIf { it.optString("type", "text") == "text" }?.optString("text")
                }.joinToString("")
                else -> ""
            }
            return text.trim().ifBlank { null }
        }

        fun errorMessage(json: String): String? = runCatching {
            val o = JSONObject(json)
            o.optJSONObject("error")?.optString("message")?.ifBlank { null } ?: o.optString("error").ifBlank { null }
        }.getOrNull()
    }
}
