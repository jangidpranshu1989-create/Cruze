package inc.`fun`.joyride.agent

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Protocol pieces for Mode 2: the Gemini Live API over WebSocket
 * (BidiGenerateContent). Kept free of Android types so it is unit-tested.
 *
 * Docs: https://ai.google.dev/api/live and
 * https://ai.google.dev/gemini-api/docs/live-api/get-started-websocket
 */
object GeminiLive {
    /** GA Live model for BidiGenerateContent. Editable in settings because Live model IDs change often. */
    const val DEFAULT_MODEL = "gemini-live-1"
    const val PATH = "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    /**
     * WebSocket URL derived from the Gemini provider's base URL, so a custom
     * host (or a local mock on 10.0.2.2) works the same way as Google's.
     */
    fun endpoint(baseUrl: String, apiKey: String): String {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull()
        val secure = uri?.scheme?.lowercase(Locale.ROOT) != "http"
        val host = uri?.host?.takeIf { it.isNotBlank() } ?: "generativelanguage.googleapis.com"
        val port = if (uri != null && uri.port > 0) ":" + uri.port else ""
        return (if (secure) "wss://" else "ws://") + host + port + PATH + "?key=" + java.net.URLEncoder.encode(apiKey, "UTF-8")
    }

    fun systemInstruction(): String = """
You are Joyride, an agent that operates the user's Android phone in real time.
You receive a live stream of screenshots and, after every action, a numbered list of UI nodes in the form
[id] Role "label" at (x, y) {flags}. Coordinates are real screen pixels.
Act only by calling the provided functions, one at a time, and wait for each result before the next call.
Prefer node_id over x,y. Use open_app to launch apps. Scroll to find things that are not listed.
Never type passwords, payment details or one-time codes. Never confirm purchases, payments, deletions or messages to
new recipients unless the task explicitly asks; call done and ask the user instead.
When the task is complete or impossible, call done with a short answer in the user's language.
""".trim()

    private fun p(type: String, description: String, enum: List<String>? = null) = JSONObject()
        .put("type", type).put("description", description).apply { if (enum != null) put("enum", JSONArray(enum)) }

    private fun fn(name: String, description: String, props: Map<String, JSONObject> = emptyMap(), required: List<String> = emptyList()) =
        JSONObject().put("name", name).put("description", description).put("behavior", "BLOCKING").apply {
            if (props.isNotEmpty()) put("parameters", JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
                .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) })
        }

    /** Android UI actions as Live function-calling tools. */
    val functionDeclarations: JSONArray by lazy {
        val node = p("INTEGER", "Node id from the latest node list. Preferred.")
        val x = p("INTEGER", "Screen x in pixels, only if no node fits.")
        val y = p("INTEGER", "Screen y in pixels, only if no node fits.")
        JSONArray()
            .put(fn("tap", "Tap a node or a screen point.", mapOf("node_id" to node, "x" to x, "y" to y)))
            .put(fn("long_press", "Long-press a node or a screen point.", mapOf("node_id" to node, "x" to x, "y" to y)))
            .put(fn("type", "Type text into a node or the focused field.", mapOf("text" to p("STRING", "Text to enter."),
                "node_id" to node, "submit" to p("BOOLEAN", "Press Enter/Search/Send afterwards.")), listOf("text")))
            .put(fn("swipe", "Swipe from (x, y) to (x2, y2) in screen pixels.", mapOf("x" to x, "y" to y,
                "x2" to p("INTEGER", "End x."), "y2" to p("INTEGER", "End y.")), listOf("x", "y", "x2", "y2")))
            .put(fn("scroll", "Scroll the screen or a scrollable node.", mapOf(
                "direction" to p("STRING", "Direction", listOf("up", "down", "left", "right")), "node_id" to node), listOf("direction")))
            .put(fn("back", "Press the system Back button."))
            .put(fn("home", "Go to the home screen."))
            .put(fn("open_app", "Launch an installed app by name.", mapOf("text" to p("STRING", "App name, e.g. Settings.")), listOf("text")))
            .put(fn("wait", "Wait for loading.", mapOf("seconds" to p("NUMBER", "1 to 10"))))
            .put(fn("done", "Finish the task and tell the user the result.", mapOf(
                "text" to p("STRING", "Short answer or summary for the user."),
                "success" to p("BOOLEAN", "Whether the task was completed.")), listOf("text")))
    }

    fun setup(model: String, withAudioReply: Boolean): JSONObject = JSONObject().put("setup", JSONObject()
        .put("model", if (model.startsWith("models/")) model else "models/$model")
        // Live models answer in audio; the transcript is what the user sees.
        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction()))))
        .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", functionDeclarations)))
        .put("outputAudioTranscription", JSONObject())
        .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
        .apply { if (withAudioReply) put("inputAudioTranscription", JSONObject()) })

    fun text(text: String) = JSONObject().put("realtimeInput", JSONObject().put("text", text))

    fun frame(jpegBase64: String) = JSONObject().put("realtimeInput", JSONObject()
        .put("video", JSONObject().put("mimeType", "image/jpeg").put("data", jpegBase64)))

    fun audio(pcmBase64: String) = JSONObject().put("realtimeInput", JSONObject()
        .put("audio", JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", pcmBase64)))

    fun toolResponse(responses: List<Triple<String, String, JSONObject>>) = JSONObject().put("toolResponse", JSONObject()
        .put("functionResponses", JSONArray().apply {
            responses.forEach { (id, name, response) -> put(JSONObject().put("id", id).put("name", name).put("response", response)) }
        }))

    fun taskPrompt(task: String, o: Observation, history: List<String>): String = buildString {
        append("Task: ").append(task).append('\n')
        if (history.isNotEmpty()) { append("Already done:\n"); history.forEach { append("- ").append(it).append('\n') } }
        append("App: ").append(o.appLabel).append(" (").append(o.app).append(")\n")
        append("Screen: ").append(o.width).append('x').append(o.height).append('\n')
        append("Nodes:\n").append(o.tree).append('\n')
        append("Start now by calling a function.")
    }

    /** One function call from a toolCall message. */
    data class Call(val id: String, val name: String, val args: JSONObject)

    /** What a server message means to the client. */
    sealed class Event {
        object SetupComplete : Event()
        data class ToolCall(val calls: List<Call>) : Event()
        data class Content(val transcript: String?, val audioBase64: List<String>, val turnComplete: Boolean, val interrupted: Boolean) : Event()
        data class GoAway(val timeLeft: String) : Event()
        data class Error(val failure: LlmFailure) : Event()
        object Other : Event()
    }

    fun parse(message: String): Event {
        val json = runCatching { JSONObject(message) }.getOrNull() ?: return Event.Other
        if (json.has("setupComplete")) return Event.SetupComplete
        json.optJSONObject("error")?.let {
            return Event.Error(classify(it.optInt("code", 1011), it.optString("status") + " " + it.optString("message")))
        }
        json.optJSONObject("toolCall")?.let { tc ->
            val arr = tc.optJSONArray("functionCalls") ?: JSONArray()
            return Event.ToolCall((0 until arr.length()).mapNotNull { i ->
                val f = arr.optJSONObject(i) ?: return@mapNotNull null
                Call(f.optString("id"), f.optString("name"), f.optJSONObject("args") ?: JSONObject())
            })
        }
        json.optJSONObject("goAway")?.let { return Event.GoAway(it.optString("timeLeft")) }
        json.optJSONObject("serverContent")?.let { sc ->
            val audio = mutableListOf<String>()
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts") ?: JSONArray()
            val texts = mutableListOf<String>()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                part.optJSONObject("inlineData")?.optString("data")?.takeIf { it.isNotEmpty() }?.let(audio::add)
                part.optString("text").takeIf { it.isNotBlank() && !part.optBoolean("thought") }?.let(texts::add)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let(texts::add)
            return Event.Content(texts.joinToString("").ifBlank { null }, audio,
                sc.optBoolean("turnComplete"), sc.optBoolean("interrupted"))
        }
        return Event.Other
    }

    /**
     * Maps a WebSocket close (or a handshake HTTP status) to the same failure kinds
     * the REST router uses. Per the Live API docs, 1011 carries 429 RESOURCE_EXHAUSTED,
     * 500 and 503; 1008 carries 401/403/404 and the inactivity timeout.
     */
    fun classify(code: Int, reason: String): LlmFailure {
        val r = reason.lowercase(Locale.ROOT)
        fun has(vararg w: String) = w.any { r.contains(it) }
        val quotaWords = has("quota", "billing", "per day", "daily", "exceeded your current")
        return when {
            code == 429 || has("resource_exhausted", "rate limit", "rate_limit", "too many requests", "429") ->
                if (quotaWords) LlmFailure(FailureKind.QUOTA, 429, detail = "Live quota") else LlmFailure(FailureKind.RATE_LIMIT, 429, detail = "Live rate limit")
            quotaWords -> LlmFailure(FailureKind.QUOTA, code, detail = "Live quota")
            code == 401 || code == 403 || has("api key", "api_key", "permission", "unauthenticated", "permission_denied") ->
                LlmFailure(FailureKind.AUTH, code, detail = "Live key rejected")
            code == 404 || has("not found", "not supported", "unsupported model", "is not found") ->
                LlmFailure(FailureKind.MODEL, code, detail = "Live model unavailable")
            code == 1007 || code == 400 -> LlmFailure(FailureKind.BAD_REQUEST, code, detail = reason.ifBlank { "bad request" })
            code == 1006 || code == 0 -> LlmFailure(FailureKind.NETWORK, code, detail = reason.ifBlank { "connection lost" })
            else -> LlmFailure(FailureKind.SERVER, code, detail = reason.ifBlank { "server error" })
        }
    }
}
