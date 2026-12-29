package com.anchovy.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Minimal OpenAI-chat-compatible client with optional image input. Uses HttpURLConnection so there is no SDK. */
object LlmClient {

    class LlmException(message: String) : Exception(message)

    /** Token counts reported by the provider for one request. */
    class TokenUsage(val prompt: Int, val completion: Int) {
        val total: Int get() = prompt + completion
    }

    class Reply(val content: String, val usage: TokenUsage?, val truncated: Boolean = false)

    suspend fun complete(
        s: AppSettings,
        system: String,
        user: String,
        imageJpegBase64: String? = null,
    ): Reply = withContext(Dispatchers.IO) {
        // With an image the content is a list of parts; without one it is plain text.
        val content: Any = if (imageJpegBase64 == null) user else JSONArray()
            .put(JSONObject().put("type", "text").put("text", user))
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$imageJpegBase64")
                )
            )
        val body = JSONObject()
            .put("model", s.model.trim())
            .put("temperature", 0.2)
            // Long enough for a file's text or a drawing's points; a reply cut off here would be broken JSON.
            .put("max_tokens", MAX_TOKENS)
            // Ask for a plain JSON object where the provider can enforce that; it makes replies valid.
            .put("response_format", JSONObject().put("type", "json_object"))
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", content))
            )
            .toString()

        var lastError: IOException? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                return@withContext send(s, body)
            } catch (e: IOException) {
                lastError = e
                if (attempt < MAX_ATTEMPTS - 1) delay(1500L * (attempt + 1))
            }
        }
        val t = Language.from(s.language).strings
        throw LlmException(t.networkError(MAX_ATTEMPTS, lastError?.message.orEmpty()))
    }

    private fun send(s: AppSettings, body: String): Reply {
        try {
            return request(s, body)
        } catch (e: LlmException) {
            // Not every endpoint knows response_format; one that rejects it gets the same request without.
            if (!e.message.orEmpty().contains("response_format")) throw e
            val plain = JSONObject(body).apply { remove("response_format") }.toString()
            return request(s, plain)
        }
    }

    private fun request(s: AppSettings, body: String): Reply {
        val t = Language.from(s.language).strings
        val url = s.baseUrl.trim().trimEnd('/') + "/chat/completions"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer " + s.apiKey.trim())
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { r -> r.readText() } ?: ""
            if (code !in 200..299) throw LlmException(t.httpError(code, text.take(400)))
            val parsed = JSONObject(text)
            val finish = parsed.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason").orEmpty()
            return Reply(extractContent(text, t), extractUsage(text), finish == "length")
        } finally {
            conn.disconnect()
        }
    }

    /** Reads `usage` if the provider sent it; otherwise null and no counter is shown. */
    internal fun extractUsage(responseJson: String): TokenUsage? {
        val usage = JSONObject(responseJson).optJSONObject("usage") ?: return null
        fun count(key: String): Int? {
            if (!usage.has(key) || usage.isNull(key)) return null
            return usage.optInt(key, -1).takeIf { it >= 0 }
        }
        val prompt = count("prompt_tokens") ?: count("input_tokens") ?: return null
        val completion = count("completion_tokens") ?: count("output_tokens") ?: return null
        return TokenUsage(prompt, completion)
    }

    /** `content` is a string on most providers; a few return an array of parts. */
    internal fun extractContent(responseJson: String, t: Strings = En): String {
        val choice = JSONObject(responseJson).getJSONArray("choices").getJSONObject(0)
        val message = if (choice.has("message")) choice.getJSONObject("message") else choice
        if (!message.has("content")) {
            val finish = choice.optString("finish_reason")
            throw LlmException(t.noContent(finish))
        }
        return when (val content = message.get("content")) {
            is String -> content
            is JSONArray -> {
                val parts = ArrayList<String>()
                for (i in 0 until content.length()) {
                    val part = content.get(i)
                    if (part is JSONObject) {
                        val t = part.optString("text")
                        if (part.optString("type") != "image_url" && t.isNotEmpty()) parts.add(t)
                    } else if (part is String) parts.add(part)
                }
                parts.joinToString("")
            }
            else -> ""
        }
    }

    /** Finds the first top-level `{ ... }` object, ignoring code fences and prose around it. */
    internal fun extractJson(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            val end = text.lastIndexOf("```")
            if (end >= 0) text = text.substring(0, end)
        }
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        return null
    }

    /** Optional short system prompt for the post-task memory call. */
    fun memorySystem(): String = "You extract reusable lessons from a phone-operating agent's task log. Reply with ONE JSON object and nothing else."

    private const val MAX_ATTEMPTS = 3

    /** Most of a reply's length is a file's text or a stroke's points, so leave room for them. */
    const val MAX_TOKENS = 8192
}
