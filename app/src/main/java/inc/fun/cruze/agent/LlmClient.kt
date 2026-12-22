package inc.`fun`.cruze.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

/** Why a provider call failed. The router decides what to do from the kind alone. */
enum class FailureKind {
    /** Bad or revoked key, or no access to this model. Skip this key until it is edited. */
    AUTH,
    /** Short-term rate limit (requests or tokens per minute). Cool down briefly. */
    RATE_LIMIT,
    /** Credits, billing or daily quota exhausted. Cool down for a long time. */
    QUOTA,
    /** Model ID doesn't exist or was retired. Skip this model. */
    MODEL,
    /** The model rejected the screenshot. Retry the same route text-only. */
    NO_VISION,
    /** The endpoint rejected function calling. Retry the same route in JSON mode. */
    NO_TOOLS,
    /** Prompt too large. Retry text-only, then move on. */
    CONTEXT,
    /** 5xx, overloaded, gateway errors. */
    SERVER,
    /** DNS, TLS, connection reset, timeouts. */
    NETWORK,
    /** 200 OK but nothing usable came back. */
    INVALID_OUTPUT,
    /** Any other 4xx. The request itself is wrong for this route. */
    BAD_REQUEST,
}

class LlmFailure(val kind: FailureKind, val status: Int = 0, val retryAfterMs: Long? = null,
                 detail: String = "") : IOException(kind.name + (if (status > 0) " ($status)" else "") +
                     (if (detail.isNotBlank()) ": " + detail.take(160) else ""))

data class HttpResult(val status: Int, val body: String, val headers: Map<String, String>)

/** Swappable for tests. */
fun interface HttpTransport {
    fun send(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResult
}

object UrlTransport : HttpTransport {
    override fun send(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResult {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = minOf(timeoutMs, 8_000)
            connection.readTimeout = timeoutMs
            connection.requestMethod = method
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream: InputStream? = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { String(it.readNBytes(4 * 1024 * 1024), Charsets.UTF_8) }.orEmpty()
            val out = mutableMapOf<String, String>()
            connection.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) out[k.lowercase(Locale.ROOT)] = v.first() }
            // No disconnect(): closing the stream returns the socket to the keep-alive pool,
            // which saves a TLS handshake (often 100-300 ms) on every agent step.
            return HttpResult(status, text, out)
        } catch (e: IOException) {
            connection.disconnect()
            throw e
        }
    }
}

/** What the model asked for: a tool name and its JSON arguments, or plain text. */
data class LlmReply(val tool: String?, val arguments: JSONObject?, val text: String?, val route: Route? = null)

/** Per-request capability switches. The router downgrades them when a route rejects a feature. */
data class Capabilities(val vision: Boolean, val tools: Boolean, val json: Boolean = false)

data class ChatPrompt(
    val system: String,
    val userText: String,
    val imageJpegBase64: String?,
    val toolSchema: JSONArray = JSONArray(),
    val imageMime: String = "image/jpeg",
    /** Caps the reply. 0 leaves it to the provider. Short replies come back faster. */
    val maxTokens: Int = 0,
) {
    /** Fast loop: no tool schemas (fewer tokens), strict JSON object reply instead. */
    val jsonOnly get() = toolSchema.length() == 0
}

class LlmClient(private val transport: HttpTransport = UrlTransport, private val timeoutMs: Int = 90_000) {
    /** Per-request timeout. A slow provider is treated like a failed one so the router can move on. */
    val timeout get() = timeoutMs


    fun headers(route: Route): Map<String, String> {
        val h = linkedMapOf("Content-Type" to "application/json", "Accept" to "application/json",
            "User-Agent" to "Cruze-Android/2")
        if (route.apiKey.isNotEmpty()) h["Authorization"] = "Bearer " + route.apiKey
        if (route.provider.preset == "openrouter") {
            h["HTTP-Referer"] = "https://github.com/jangidpranshu1989-create/Cruze"
            h["X-Title"] = "Cruze"
        }
        return h
    }

    fun body(route: Route, prompt: ChatPrompt, caps: Capabilities): JSONObject {
        val user: Any = if (caps.vision && prompt.imageJpegBase64 != null) JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt.userText))
            .put(JSONObject().put("type", "image_url").put("image_url",
                JSONObject().put("url", "data:" + prompt.imageMime + ";base64," + prompt.imageJpegBase64)))
        else prompt.userText
        val body = JSONObject().put("model", route.model).put("stream", false)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", prompt.system))
                .put(JSONObject().put("role", "user").put("content", user)))
        if (caps.tools && prompt.toolSchema.length() > 0) body.put("tools", prompt.toolSchema).put("tool_choice", "auto")
        else if (caps.json) body.put("response_format", JSONObject().put("type", "json_object"))
        if (prompt.maxTokens > 0) speed(route, prompt).forEach { (k, v) -> body.put(k, v) }
        return body
    }

    /**
     * Speed switches for agent steps: a short reply, no sampling, and as little hidden
     * "thinking" as the provider allows. Any switch a provider rejects is dropped for
     * that route and never sent again.
     */
    private fun speed(route: Route, prompt: ChatPrompt): Map<String, Any> {
        val out = linkedMapOf<String, Any>("temperature" to 0)
        out[if (route.provider.preset == "openai") "max_completion_tokens" else "max_tokens"] = prompt.maxTokens
        when (route.provider.preset) {
            "groq" -> if (route.model.contains("qwen", true)) out["reasoning_effort"] = "none"
                else if (route.model.contains("gpt-oss", true)) out["reasoning_effort"] = "low"
            "gemini", "openai" -> out["reasoning_effort"] = "low"
        }
        val skip = stripped[route.id].orEmpty()
        return out.filterKeys { it !in skip }
    }

    fun complete(route: Route, prompt: ChatPrompt, caps: Capabilities): LlmReply {
        repeat(3) {
            val result = send(route, prompt, caps)
            if (result.status in 400..422 && prompt.maxTokens > 0) {
                val rejected = rejectedSwitches(route, prompt, result.body)
                if (rejected.isNotEmpty()) {
                    stripped.getOrPut(route.id) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.addAll(rejected)
                    return@repeat
                }
            }
            if (result.status !in 200..299) throw classify(result.status, result.body, result.headers, caps)
            try {
                return parse(result.body, caps).copy(route = route)
            } catch (e: LlmFailure) {
                // Hidden reasoning ate the whole token budget: retry without the cap.
                val cap = if (route.provider.preset == "openai") "max_completion_tokens" else "max_tokens"
                if (e.kind == FailureKind.INVALID_OUTPUT && prompt.maxTokens > 0 && result.body.contains("\"length\"") &&
                    stripped[route.id]?.contains(cap) != true) {
                    stripped.getOrPut(route.id) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(cap)
                    return@repeat
                }
                throw e
            }
        }
        throw LlmFailure(FailureKind.BAD_REQUEST, detail = "request rejected")
    }

    private fun rejectedSwitches(route: Route, prompt: ChatPrompt, body: String): Set<String> {
        val sent = speed(route, prompt).keys
        if (sent.isEmpty()) return emptySet()
        val text = body.lowercase(Locale.ROOT)
        val named = sent.filter { text.contains(it) }.toSet()
        if (named.isNotEmpty()) return named
        val generic = listOf("unsupported parameter", "unknown parameter", "unrecognized", "not supported", "invalid parameter")
        return if (generic.any { text.contains(it) } && !text.contains("image") && !text.contains("tool")) sent else emptySet()
    }

    private fun send(route: Route, prompt: ChatPrompt, caps: Capabilities): HttpResult {
        return try {
            transport.send("POST", route.provider.chatUrl, headers(route), body(route, prompt, caps).toString(), timeoutMs)
        } catch (e: SocketTimeoutException) {
            throw LlmFailure(FailureKind.NETWORK, detail = "timeout")
        } catch (e: LlmFailure) {
            throw e
        } catch (e: IOException) {
            throw LlmFailure(FailureKind.NETWORK, detail = e.javaClass.simpleName)
        }
    }

    /** GET /models. Used by settings to let the user pick a live model ID. */
    fun listModels(provider: ProviderConfig): List<String> {
        val route = Route(provider, provider.apiKeys.firstOrNull().orEmpty(), "")
        val result = try {
            transport.send("GET", provider.modelsUrl, headers(route) - "Content-Type", null, 20_000)
        } catch (e: IOException) { throw LlmFailure(FailureKind.NETWORK, detail = e.javaClass.simpleName) }
        if (result.status !in 200..299) throw classify(result.status, result.body, result.headers, Capabilities(false, false))
        val json = runCatching { JSONObject(result.body) }.getOrNull() ?: throw LlmFailure(FailureKind.INVALID_OUTPUT)
        val data = json.optJSONArray("data") ?: json.optJSONArray("models") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            when (val item = data.get(i)) {
                is JSONObject -> item.optString("id").ifBlank { item.optString("name") }.removePrefix("models/")
                is String -> item
                else -> null
            }?.takeIf { it.isNotBlank() }
        }.distinct().sorted()
    }

    companion object {
        /** Speed switches each route rejected (route id → parameter names). */
        val stripped = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

        fun parse(text: String, caps: Capabilities): LlmReply {
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw LlmFailure(FailureKind.INVALID_OUTPUT, detail = "not JSON")
            // Some gateways return 200 with an error object.
            json.optJSONObject("error")?.let {
                throw classify(it.optInt("code", 500).takeIf { c -> c in 400..599 } ?: 500, text, emptyMap(), caps)
            }
            val choice = json.optJSONArray("choices")?.optJSONObject(0)
                ?: throw LlmFailure(FailureKind.INVALID_OUTPUT, detail = "no choices")
            val message = choice.optJSONObject("message") ?: throw LlmFailure(FailureKind.INVALID_OUTPUT, detail = "no message")
            val call = message.optJSONArray("tool_calls")?.optJSONObject(0)?.optJSONObject("function")
                ?: message.optJSONObject("function_call")
            val content = contentText(message.opt("content"))
            if (call != null) {
                val name = call.optString("name")
                val args = when (val raw = call.opt("arguments")) {
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrNull() ?: extractJson(raw)
                    else -> JSONObject()
                } ?: JSONObject()
                if (name.isNotBlank()) return LlmReply(name, args, content)
            }
            if (content.isNullOrBlank()) throw LlmFailure(FailureKind.INVALID_OUTPUT, detail = "empty reply")
            return LlmReply(null, null, content)
        }

        private fun contentText(value: Any?): String? = when (value) {
            is String -> value
            is JSONArray -> (0 until value.length()).mapNotNull {
                val part = value.opt(it)
                if (part is JSONObject) part.optString("text").takeIf { t -> t.isNotEmpty() } else part as? String
            }.joinToString("\n")
            else -> null
        }

        /** Pull the first balanced {...} object out of free text, including ```json fences. */
        fun extractJson(text: String): JSONObject? {
            var start = text.indexOf('{')
            while (start >= 0) {
                var depth = 0
                var inString = false
                var escape = false
                for (i in start until text.length) {
                    val c = text[i]
                    if (inString) {
                        if (escape) escape = false
                        else if (c == '\\') escape = true
                        else if (c == '"') inString = false
                        continue
                    }
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> if (--depth == 0) {
                            runCatching { JSONObject(text.substring(start, i + 1)) }.getOrNull()?.let { return it }
                            break
                        }
                    }
                }
                start = text.indexOf('{', start + 1)
            }
            return null
        }

        private val retryHint = Regex("""(?:retry|try again)[^0-9]{0,24}([0-9]+(?:\.[0-9]+)?)\s*(ms|s|sec|seconds|m|min|minutes)?""", RegexOption.IGNORE_CASE)
        private val retryDelay = Regex(""""retryDelay"\s*:\s*"([0-9.]+)s"""")

        fun retryAfter(headers: Map<String, String>, body: String): Long? {
            headers["retry-after-ms"]?.toDoubleOrNull()?.let { return it.toLong() }
            headers["retry-after"]?.trim()?.toDoubleOrNull()?.let { return (it * 1000).toLong() }
            retryDelay.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return (it * 1000).toLong() }
            for (name in listOf("x-ratelimit-reset-requests", "x-ratelimit-reset-tokens", "x-ratelimit-reset")) {
                headers[name]?.let(::duration)?.let { return it }
            }
            val match = retryHint.find(body) ?: return null
            val n = match.groupValues[1].toDoubleOrNull() ?: return null
            return when (match.groupValues[2].lowercase(Locale.ROOT)) {
                "ms" -> n.toLong()
                "m", "min", "minutes" -> (n * 60_000).toLong()
                else -> (n * 1000).toLong()
            }
        }

        /** Parses "1m30s", "6.5s", "250ms" or plain seconds. Epoch timestamps are ignored. */
        private fun duration(text: String): Long? {
            text.toDoubleOrNull()?.let { return if (it > 1e6) null else (it * 1000).toLong() }
            val parts = Regex("""([0-9.]+)(ms|h|m|s)""").findAll(text).toList()
            if (parts.isEmpty()) return null
            return parts.sumOf { m ->
                val v = m.groupValues[1].toDoubleOrNull() ?: 0.0
                when (m.groupValues[2]) { "ms" -> v; "s" -> v * 1000; "m" -> v * 60_000; else -> v * 3_600_000 }
            }.toLong()
        }

        fun classify(status: Int, body: String, headers: Map<String, String>, caps: Capabilities): LlmFailure {
            val text = body.lowercase(Locale.ROOT).take(8192)
            val wait = retryAfter(headers, body)
            fun has(vararg words: String) = words.any { text.contains(it) }
            val quota = has("insufficient_quota", "exceeded your current quota", "quota exceeded", "billing",
                "credit", "per day", "perday", "daily", "requests per day", "out of tokens", "payment required",
                "free-models-per-day", "plan limit", "usage limit")
            return when {
                status == 402 -> LlmFailure(FailureKind.QUOTA, status, wait, "payment required")
                status == 429 || has("rate limit", "rate_limit", "resource_exhausted", "too many requests") && status !in 200..299 ->
                    if (quota) LlmFailure(FailureKind.QUOTA, status, wait, "quota") else LlmFailure(FailureKind.RATE_LIMIT, status, wait, "rate limit")
                status == 401 -> LlmFailure(FailureKind.AUTH, status, detail = "invalid API key")
                status == 403 -> if (quota) LlmFailure(FailureKind.QUOTA, status, wait, "quota")
                    else LlmFailure(FailureKind.AUTH, status, detail = "access denied")
                status == 404 || (status in 400..499 && has("model_not_found", "does not exist", "decommissioned",
                    "no endpoints found", "unknown model", "model not found", "is not a valid model", "not supported model",
                    "no such model", "invalid model")) -> LlmFailure(FailureKind.MODEL, status, detail = "model unavailable")
                status in 400..499 && caps.vision && has("image", "vision", "multimodal", "image_url",
                    "content must be a string", "does not support images", "modalit") ->
                    LlmFailure(FailureKind.NO_VISION, status, detail = "model can't read images")
                status in 400..499 && caps.json && has("response_format", "json_object", "json mode", "json_mode", "json_schema") ->
                    LlmFailure(FailureKind.NO_TOOLS, status, detail = "JSON mode unsupported")
                status in 400..499 && caps.tools && has("tool", "function call", "function_call", "functions") ->
                    LlmFailure(FailureKind.NO_TOOLS, status, detail = "function calling unsupported")
                status in 400..499 && has("context length", "context_length", "maximum context", "too long", "too large",
                    "reduce the length", "max_tokens", "request entity", "payload") || status == 413 ->
                    LlmFailure(FailureKind.CONTEXT, status, detail = "prompt too large")
                status == 408 || status == 409 || status == 425 || status >= 500 ->
                    LlmFailure(FailureKind.SERVER, status, wait, "server error")
                else -> LlmFailure(FailureKind.BAD_REQUEST, status, detail = "rejected request")
            }
        }
    }
}
