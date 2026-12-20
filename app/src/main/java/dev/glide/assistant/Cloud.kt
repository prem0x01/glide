package dev.glide.assistant

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** One-shot text completion against Claude, OpenAI or Gemini using the user's own API key. */
object Cloud {
    private const val TAG = "GlideCloud"
    @Volatile private var conn: HttpURLConnection? = null

    class CloudError(message: String) : IOException(message)

    fun cancel() { runCatching { conn?.disconnect() } }

    /** Used by the agent: the model picked in settings, the stored key. */
    fun ask(ctx: Context, p: Provider, system: String, prompt: String, fullReply: Boolean): String {
        val key = Models.key(ctx, p) ?: throw CloudError("No ${p.label.substringBefore(" ·")} API key saved. Add one in the Glide app.")
        val text = call(p, key, Models.modelName(ctx, p), system, prompt, if (fullReply) 400 else 80)
        return if (fullReply) text.trim() else text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    /** Settings screen "Test": returns null when it works, else a human-readable problem. */
    fun test(p: Provider, key: String, model: String): String? = try {
        val r = call(p, key, model.ifBlank { p.defaultModel }, "Reply with the single word OK.", "Say OK.", 20)
        if (r.isBlank()) "The model answered with nothing. Try another model name." else null
    } catch (e: CloudError) { e.message } catch (e: Throwable) { "Failed: ${e.message}" }

    private fun call(p: Provider, key: String, model: String, system: String, user: String, maxTokens: Int): String {
        val name = p.label.substringBefore(" ·")
        val (url, headers, body) = when (p) {
            Provider.CLAUDE -> Triple(
                "https://api.anthropic.com/v1/messages",
                mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"),
                JSONObject().put("model", model).put("max_tokens", maxTokens).put("system", system)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user))),
            )
            Provider.OPENAI -> Triple(
                "https://api.openai.com/v1/chat/completions",
                mapOf("Authorization" to "Bearer $key"),
                JSONObject().put("model", model).put("max_completion_tokens", maxOf(maxTokens, 200))
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", user))),
            )
            Provider.GEMINI -> Triple(
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent",
                mapOf("x-goog-api-key" to key),
                JSONObject()
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
                    .put("generationConfig", JSONObject().put("maxOutputTokens", maxOf(maxTokens, 200)).put("temperature", 0).also {
                        // Flash models think by default, which costs seconds; we want the answer straight away.
                        if (model.contains("flash")) it.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                    }),
            )
            else -> throw CloudError("Not a cloud model")
        }
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 8000; readTimeout = 25000; doOutput = true
            setRequestProperty("content-type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        conn = c
        val t0 = System.currentTimeMillis()
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val raw = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw CloudError(explain(name, code, raw))
            val out = parse(p, raw)
            Log.i(TAG, "$name $model ${System.currentTimeMillis() - t0} ms → '${out.take(80)}'")
            return out
        } catch (e: CloudError) { throw e
        } catch (e: UnknownHostException) { throw CloudError("Can't reach $name. Check your internet connection.")
        } catch (e: SocketTimeoutException) { throw CloudError("$name took too long to answer.")
        } catch (e: IOException) { throw CloudError("Connection to $name failed: ${e.message}")
        } finally { conn = null; c.disconnect() }
    }

    private fun parse(p: Provider, raw: String): String {
        val j = JSONObject(raw)
        return when (p) {
            Provider.CLAUDE -> j.getJSONArray("content").let { a -> (0 until a.length()).joinToString("") { a.getJSONObject(it).optString("text") } }
            Provider.OPENAI -> j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            Provider.GEMINI -> j.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                ?.let { a -> (0 until a.length()).joinToString("") { a.getJSONObject(it).optString("text") } }.orEmpty()
            else -> ""
        }
    }

    private fun explain(name: String, code: Int, raw: String): String {
        val detail = runCatching { JSONObject(raw).optJSONObject("error")?.optString("message") ?: JSONObject(raw).optString("message") }
            .getOrNull()?.takeIf { it.isNotBlank() }?.take(160)
        val badKey = code == 400 && detail?.contains("API key", ignoreCase = true) == true
        return when (if (badKey) 401 else code) {
            401, 403 -> "$name rejected the API key. Check it was copied completely." + (detail?.let { " ($it)" } ?: "")
            404 -> "$name doesn't know that model name." + (detail?.let { " ($it)" } ?: "")
            429 -> "$name says: too many requests or no credit left." + (detail?.let { " ($it)" } ?: "")
            400 -> "$name refused the request." + (detail?.let { " ($it)" } ?: "")
            else -> "$name error $code." + (detail?.let { " $it" } ?: "")
        }
    }
}
