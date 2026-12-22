package inc.`fun`.joyride.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FallbackTest {
    private fun provider(id: String, keys: List<String> = listOf("k-$id"), models: List<String> = listOf("m-$id"), vision: Boolean = true) =
        ProviderConfig(id, "custom", id.uppercase(), "https://$id.example/v1", keys, models, vision = vision)

    private fun ok(tool: String = "tap", args: JSONObject = JSONObject().put("element", 1)) =
        HttpResult(200, JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject()
            .put("role", "assistant").put("tool_calls", JSONArray().put(JSONObject().put("type", "function")
                .put("function", JSONObject().put("name", tool).put("arguments", args.toString()))))))).toString(), emptyMap())

    private fun err(status: Int, body: String = "{}", headers: Map<String, String> = emptyMap()) = HttpResult(status, body, headers)

    private val prompt = ChatPrompt("sys", "user", "aGVsbG8=", AgentProtocol.tools)

    /** Scripted transport: url host → queue of responses. Records every call. */
    private class Script(val responses: Map<String, MutableList<HttpResult>>) : HttpTransport {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResult {
            val host = url.removePrefix("https://").substringBefore('.')
            calls += host to JSONObject(body ?: "{}")
            val queue = responses[host] ?: error("unexpected $host")
            return if (queue.size > 1) queue.removeAt(0) else queue.first()
        }
    }

    private class Clock(var now: Long = 1_000_000) { val slept = mutableListOf<Long>() }

    private fun router(script: Script, clock: Clock, vararg providers: ProviderConfig, events: MutableList<String> = mutableListOf()) =
        FallbackRouter(providers.flatMap { it.routes() }, LlmClient(script), FallbackRouter.HealthStore.Memory(),
            clock = { clock.now }, sleeper = { clock.slept += it; clock.now += it }, events = { events += it })

    @Test fun switchesProviderOnRateLimitAndReturnsLater() {
        val script = Script(mapOf("a" to mutableListOf(err(429, """{"error":{"message":"Rate limit reached"}}""", mapOf("retry-after" to "20")), ok()),
            "b" to mutableListOf(ok())))
        val clock = Clock()
        val events = mutableListOf<String>()
        val r = router(script, clock, provider("a"), provider("b"), events = events)
        assertEquals("b", r.complete(prompt).route!!.provider.id)
        assertTrue(events.any { it.contains("switching to B") })
        // Still cooling: stays on b.
        clock.now += 5_000
        assertEquals("b", r.complete(prompt).route!!.provider.id)
        // After Retry-After the primary is used again.
        clock.now += 20_000
        assertEquals("a", r.complete(prompt).route!!.provider.id)
    }

    @Test fun quotaBlocksWholeKeyButNextKeyWorks() {
        val p = provider("a", keys = listOf("key1", "key2"), models = listOf("x", "y"))
        val k1 = Route.fingerprint("key1")
        var n = 0
        val transport = HttpTransport { _, _, headers, _, _ ->
            n++
            if (headers["Authorization"] == "Bearer key1") err(429, """{"error":{"code":"insufficient_quota","message":"You exceeded your current quota"}}""")
            else ok()
        }
        val r = FallbackRouter(p.routes(), LlmClient(transport), FallbackRouter.HealthStore.Memory(), clock = { 0L }, sleeper = {})
        val reply = r.complete(prompt)
        assertNotEquals(k1, reply.route!!.keyId)
        // key1/x failed once, then key1/y was skipped because quota is per key.
        assertEquals(2, n)
    }

    @Test fun authFailureSkipsAndNeverRetries() {
        val script = Script(mapOf("a" to mutableListOf(err(401, """{"error":{"message":"Invalid API Key"}}""")), "b" to mutableListOf(ok())))
        val r = router(script, Clock(), provider("a"), provider("b"))
        repeat(3) { assertEquals("b", r.complete(prompt).route!!.provider.id) }
        assertEquals(1, script.calls.count { it.first == "a" })
    }

    @Test fun visionRejectionRetriesSameRouteWithoutImage() {
        val script = Script(mapOf("a" to mutableListOf(err(400, """{"error":{"message":"Invalid content type. image_url is only supported by certain models."}}"""), ok())))
        val r = router(script, Clock(), provider("a"))
        assertEquals("a", r.complete(prompt).route!!.provider.id)
        val second = script.calls[1].second.getJSONArray("messages").getJSONObject(1)
        assertTrue(second.get("content") is String)
        // Learned for later steps: no image sent again.
        r.complete(prompt)
        assertTrue(script.calls[2].second.getJSONArray("messages").getJSONObject(1).get("content") is String)
    }

    @Test fun toolRejectionFallsBackToJsonMode() {
        val json = HttpResult(200, """{"choices":[{"message":{"content":"```json\n{\"action\":\"scroll\",\"direction\":\"down\"}\n```"}}]}""", emptyMap())
        val script = Script(mapOf("a" to mutableListOf(err(400, """{"error":{"message":"tools is not supported for this model"}}"""), json)))
        val r = router(script, Clock(), provider("a"))
        val reply = r.complete(prompt)
        assertFalse(script.calls[1].second.has("tools"))
        val d = AgentProtocol.decide(reply, obs())!!
        assertEquals(AgentAction.Scroll("down", null), d.action)
    }

    @Test fun waitsForShortCooldownWhenEverythingIsLimited() {
        val script = Script(mapOf("a" to mutableListOf(err(429, "{}", mapOf("retry-after" to "3")), ok())))
        val clock = Clock()
        val r = router(script, clock, provider("a"))
        assertEquals("a", r.complete(prompt).route!!.provider.id)
        assertEquals(listOf(3_000L), clock.slept)
    }

    @Test fun reportsAllFailedWithSummary() {
        val script = Script(mapOf("a" to mutableListOf(err(402, """{"error":{"message":"Insufficient credits"}}""")),
            "b" to mutableListOf(err(404, """{"error":{"message":"The model `m-b` does not exist"}}"""))))
        val r = router(script, Clock(), provider("a"), provider("b"))
        val e = assertThrows(FallbackRouter.AllProvidersFailed::class.java) { r.complete(prompt) }
        assertTrue(e.summary, e.summary.contains("A · m-a"))
        assertTrue(e.summary.contains("B · m-b"))
    }

    @Test fun serverErrorAndNetworkMoveOn() {
        val script = Script(mapOf("a" to mutableListOf(err(503)), "b" to mutableListOf(ok())))
        assertEquals("b", router(script, Clock(), provider("a"), provider("b")).complete(prompt).route!!.provider.id)
        val failing = HttpTransport { _, url, _, _, _ -> if ("a." in url) throw java.net.UnknownHostException() else ok() }
        val r = FallbackRouter(listOf(provider("a"), provider("b")).flatMap { it.routes() }, LlmClient(failing), clock = { 0L }, sleeper = {})
        assertEquals("b", r.complete(prompt).route!!.provider.id)
    }

    @Test fun invalidOutputGetsOneRetryThenFallsBack() {
        val junk = HttpResult(200, """{"choices":[{"message":{"content":""}}]}""", emptyMap())
        val script = Script(mapOf("a" to mutableListOf(junk), "b" to mutableListOf(ok())))
        val r = router(script, Clock(), provider("a"), provider("b"))
        assertEquals("b", r.complete(prompt).route!!.provider.id)
        assertEquals(2, script.calls.count { it.first == "a" })
    }

    @Test fun classification() {
        val caps = Capabilities(true, true)
        fun k(status: Int, body: String = "{}") = LlmClient.classify(status, body, emptyMap(), caps).kind
        assertEquals(FailureKind.RATE_LIMIT, k(429, """{"error":{"message":"Rate limit reached for model in organization on tokens per minute"}}"""))
        assertEquals(FailureKind.QUOTA, k(429, """{"error":{"code":429,"message":"You exceeded your current quota","status":"RESOURCE_EXHAUSTED"}}"""))
        assertEquals(FailureKind.QUOTA, k(429, """{"error":{"message":"Rate limit exceeded: free-models-per-day"}}"""))
        assertEquals(FailureKind.QUOTA, k(402))
        assertEquals(FailureKind.AUTH, k(401))
        assertEquals(FailureKind.AUTH, k(403, """{"error":"forbidden"}"""))
        assertEquals(FailureKind.MODEL, k(404))
        assertEquals(FailureKind.MODEL, k(400, """{"error":{"message":"The model `x` has been decommissioned"}}"""))
        assertEquals(FailureKind.CONTEXT, k(400, """{"error":{"message":"This model's maximum context length is 8192 tokens"}}"""))
        assertEquals(FailureKind.SERVER, k(529))
        assertEquals(FailureKind.BAD_REQUEST, k(400, """{"error":{"message":"bad"}}"""))
        assertEquals(20_000L, LlmClient.retryAfter(emptyMap(), """{"error":{"details":[{"retryDelay":"20s"}]}}"""))
        assertEquals(7_500L, LlmClient.retryAfter(emptyMap(), "Please try again in 7.5s."))
        assertEquals(90_000L, LlmClient.retryAfter(mapOf("x-ratelimit-reset-requests" to "1m30s"), ""))
    }

    private fun obs() = Observation("com.android.settings", "Settings", 720, 1600, listOf(
        UiElement(1, "TextView", "Display", 0, 100, 720, 200, clickable = true),
        UiElement(2, "EditText", "Search", 0, 0, 720, 90, clickable = true, editable = true)), null)

    @Test fun decidesActionsFromVariousShapes() {
        val o = obs()
        fun d(tool: String?, args: String?, text: String? = null) = AgentProtocol.decide(LlmReply(tool, args?.let(::JSONObject), text), o)?.action
        assertEquals(AgentAction.Tap(360, 150, 1), d("tap", """{"element":1}"""))
        assertEquals(AgentAction.Tap(360, 150, 1), d("click", """{"element":"#1"}"""))
        assertEquals(AgentAction.Tap(10, 20, null), d("tap", """{"x":10,"y":20}"""))
        assertNull(d("tap", """{"element":99}"""))
        assertNull(d("tap", """{"x":5000,"y":20}"""))
        assertEquals(AgentAction.Type("wifi", 2, true, true), d("type_text", """{"text":"wifi","element":2,"submit":true}"""))
        assertEquals(AgentAction.Press("back"), d("press", """{"key":"BACK"}"""))
        assertEquals(AgentAction.OpenApp("Settings"), d(null, null, """Sure: {"action":"open_app","name":"Settings"}"""))
        assertEquals(AgentAction.Finish("Dark mode is on.", true), d(null, null, "Dark mode is on."))
        assertEquals(AgentAction.Tap(360, 150, 1), d(null, null, """{"name":"tap","arguments":{"element":1}}"""))
        assertNull(d("fly", "{}"))
    }

    @Test fun requestBodyShape() {
        val route = provider("openrouter").copy(preset = "openrouter").routes().first()
        val client = LlmClient()
        val body = client.body(route, prompt, Capabilities(true, true))
        assertEquals("m-openrouter", body.getString("model"))
        assertEquals("auto", body.getString("tool_choice"))
        val parts = body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertTrue(parts.getJSONObject(1).getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,"))
        assertFalse(body.has("temperature"))
        assertEquals("Joyride", client.headers(route)["X-Title"])
        assertEquals("Bearer k-openrouter", client.headers(route)["Authorization"])
    }

    @Test fun configRoundTripAndSplit() {
        val p = provider("a", keys = ProviderConfig.split("k1\nk2, k1"), models = ProviderConfig.split("m1, m2"))
        assertEquals(listOf("k1", "k2"), p.apiKeys)
        assertEquals(4, p.routes().size)
        assertEquals(p, ProviderConfig.fromJson(p.toJson()))
        assertTrue(p.copy(enabled = false).routes().isEmpty())
        assertTrue(ProviderConfig("o", "ollama", "Ollama", "http://10.0.2.2:11434/v1", emptyList(), listOf("q")).usable)
        assertFalse(ProviderConfig("g", "gemini", "Gemini", "https://x/v1", emptyList(), listOf("q")).usable)
    }
}
