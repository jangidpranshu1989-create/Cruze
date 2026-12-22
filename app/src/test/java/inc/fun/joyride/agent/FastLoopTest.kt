package inc.`fun`.joyride.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

/** Mode 1 (strict JSON fast loop) and Mode 2 (Gemini Live protocol) behaviour. */
class FastLoopTest {
    private val nodes = listOf(
        UiElement(1, "Button", "Send", 900, 2060, 980, 2140, clickable = true),
        UiElement(2, "Input", "Message", 40, 2060, 880, 2140, clickable = true, editable = true, focused = true),
        UiElement(3, "Text", "Hello there", 40, 300, 600, 360),
    )
    private val screen = Observation("com.example.chat", "Chat", 1080, 2400, nodes, null)

    private fun json(text: String) = LlmReply(null, null, text)

    @Test fun formatsCompactNodeTree() {
        assertEquals("[1] Button \"Send\" at (940, 2100) {tap}", UiTreeParser.line(nodes[0]))
        assertEquals("[2] Input \"Message\" at (460, 2100) {tap,edit,focused}", UiTreeParser.line(nodes[1]))
        assertEquals("[3] Text \"Hello there\" at (320, 330)", UiTreeParser.line(nodes[2]))
        assertEquals(2, UiTreeParser.actionable(nodes))
        assertEquals("(no readable nodes)", UiTreeParser.format(emptyList()))
        assertEquals("Input", UiTreeParser.role("android.widget.EditText", false))
        assertEquals("Button", UiTreeParser.role("android.widget.ImageButton", false))
        assertEquals("Switch", UiTreeParser.role("com.google.android.material.materialswitch.MaterialSwitch", false))
    }

    @Test fun nodeIdTapsExactCenter() {
        val d = AgentProtocol.decide(json("""{"thought":"send it","action":"tap","node_id":1,"x":5,"y":5,"text":""}"""), screen)!!
        assertEquals(AgentAction.Tap(940, 2100, 1), d.action)
        assertEquals("send it", d.thought)
    }

    @Test fun unknownNodeFallsBackToRawCoordinates() {
        val d = AgentProtocol.decide(json("""{"action":"tap","node_id":99,"x":540,"y":1200}"""), screen)!!
        assertEquals(AgentAction.Tap(540, 1200, null), d.action)
        assertNull(AgentProtocol.decide(json("""{"action":"tap","x":5000,"y":1}"""), screen))
    }

    @Test fun parsesEveryStrictAction() {
        fun a(s: String) = AgentProtocol.decide(json(s), screen)?.action
        assertEquals(AgentAction.Type("hi", 2, true, true), a("""{"action":"type","node_id":2,"text":"hi","submit":true}"""))
        assertEquals(AgentAction.Type("hi", null, true, false), a("""{"action":"type","node_id":42,"text":"hi"}"""))
        assertEquals(AgentAction.Swipe(500, 1800, 500, 600, 300), a("""{"action":"swipe","x":500,"y":1800,"x2":500,"y2":600}"""))
        assertEquals(AgentAction.Press("back"), a("""{"action":"back"}"""))
        assertEquals(AgentAction.Press("home"), a("""{"action":"home","node_id":null}"""))
        assertEquals(AgentAction.Scroll("down", null), a("""{"action":"scroll","direction":"down"}"""))
        assertEquals(AgentAction.OpenApp("Settings"), a("""{"action":"open_app","text":"Settings"}"""))
        assertTrue(a("""{"action":"wait"}""") is AgentAction.Wait)
        assertEquals(AgentAction.Finish("All done", true), a("""```json
{"thought":"ok","action":"done","text":"All done"}
```"""))
    }

    @Test fun promptIsTextFirstAndListsNodes() {
        val text = AgentProtocol.userPrompt("Say hi", screen, emptyList(), 1, 40, null)
        assertTrue(text.contains("[1] Button \"Send\" at (940, 2100) {tap}"))
        assertFalse(text.contains("Screenshot attached"))
        val withShot = AgentProtocol.userPrompt("Say hi", screen.copy(jpegBase64 = "x", imageWidth = 512, imageHeight = 1138), emptyList(), 1, 40, null)
        assertTrue(withShot.contains("Multiply screenshot pixels by 2.109"))
    }

    // ---- Fallback for the fast loop: JSON mode, no tool schemas ----

    private fun provider(id: String) = ProviderConfig(id, "custom", id.uppercase(), "https://$id.example/v1", listOf("k-$id"), listOf("m"))

    private fun okJson(content: String) = HttpResult(200, JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("message", JSONObject().put("role", "assistant").put("content", content)))).toString(), emptyMap())

    private val prompt = ChatPrompt("sys", "user", null)

    private fun run(vararg failures: (String) -> HttpResult): Pair<String, List<Pair<String, JSONObject>>> {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val transport = HttpTransport { _, url, _, body, _ ->
            val host = url.removePrefix("https://").substringBefore('.')
            calls += host to JSONObject(body!!)
            if (host == "a") failures[0](host) else okJson("""{"action":"back"}""")
        }
        val r = FallbackRouter(listOf(provider("a"), provider("b")).flatMap { it.routes() }, LlmClient(transport),
            clock = { 1_000_000 }, sleeper = {})
        return r.complete(prompt).route!!.provider.id to calls
    }

    @Test fun switchesOn429_401_403_5xxAndTimeout() {
        val cases = listOf<(String) -> HttpResult>(
            { HttpResult(429, """{"error":{"message":"Rate limit reached"}}""", emptyMap()) },
            { HttpResult(401, """{"error":{"message":"Invalid API key"}}""", emptyMap()) },
            { HttpResult(403, """{"error":{"message":"Forbidden"}}""", emptyMap()) },
            { HttpResult(500, "oops", emptyMap()) },
            { HttpResult(503, "overloaded", emptyMap()) },
            { throw SocketTimeoutException("read timed out") },
        )
        for (c in cases) {
            val (used, calls) = run(c)
            assertEquals("b", used)
            // The exact same UI state (same prompt) is retried on the next provider.
            assertEquals(calls.first().second.getJSONArray("messages").toString(), calls.last().second.getJSONArray("messages").toString())
        }
    }

    @Test fun fastLoopUsesJsonModeWithoutToolSchemas() {
        val (_, calls) = run({ okJson("""{"action":"back"}""") })
        val body = calls.first().second
        assertFalse(body.has("tools"))
        assertEquals("json_object", body.getJSONObject("response_format").getString("type"))
    }

    @Test fun dropsResponseFormatWhenEndpointRejectsIt() {
        val bodies = mutableListOf<JSONObject>()
        val transport = HttpTransport { _, _, _, body, _ ->
            val json = JSONObject(body!!); bodies += json
            if (json.has("response_format")) HttpResult(400, """{"error":{"message":"response_format json_object is not supported"}}""", emptyMap())
            else okJson("""{"action":"home"}""")
        }
        val r = FallbackRouter(provider("a").routes(), LlmClient(transport), clock = { 0 }, sleeper = {})
        assertEquals("a", r.complete(prompt).route!!.provider.id)
        assertFalse(bodies.last().has("response_format"))
        r.complete(prompt)
        assertFalse("downgrade is remembered", bodies.last().has("response_format"))
    }

    // ---- Mode 2: Gemini Live ----

    @Test fun liveEndpointFollowsProviderHost() {
        assertEquals("wss://generativelanguage.googleapis.com" + GeminiLive.PATH + "?key=abc",
            GeminiLive.endpoint("https://generativelanguage.googleapis.com/v1beta/openai", "abc"))
        assertEquals("ws://10.0.2.2:8004" + GeminiLive.PATH + "?key=k%2B1", GeminiLive.endpoint("http://10.0.2.2:8004/v1beta/openai", "k+1"))
    }

    @Test fun liveSetupDeclaresUiTools() {
        val setup = GeminiLive.setup("gemini-live-1", false).getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))
        val names = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").let { a ->
            (0 until a.length()).map { a.getJSONObject(it).getString("name") } }
        assertTrue(names.containsAll(listOf("tap", "swipe", "type", "back", "home", "done")))
    }

    @Test fun parsesLiveToolCallsAndContent() {
        val e = GeminiLive.parse("""{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"node_id":1}}]}}""")
        e as GeminiLive.Event.ToolCall
        assertEquals("c1", e.calls[0].id)
        val action = AgentProtocol.decide(LlmReply(e.calls[0].name, e.calls[0].args, null), screen)!!.action
        assertEquals(AgentAction.Tap(940, 2100, 1), action)
        val c = GeminiLive.parse("""{"serverContent":{"outputTranscription":{"text":"Opening"},"turnComplete":true}}""")
        c as GeminiLive.Event.Content
        assertEquals("Opening", c.transcript); assertTrue(c.turnComplete)
        assertTrue(GeminiLive.parse("""{"setupComplete":{}}""") is GeminiLive.Event.SetupComplete)
    }

    @Test fun liveCloseCodesMapToFallbackKinds() {
        assertEquals(FailureKind.RATE_LIMIT, GeminiLive.classify(1011, "RESOURCE_EXHAUSTED: rate limit").kind)
        assertEquals(FailureKind.QUOTA, GeminiLive.classify(1011, "You exceeded your current quota").kind)
        assertEquals(FailureKind.AUTH, GeminiLive.classify(1008, "API key not valid").kind)
        assertEquals(FailureKind.RATE_LIMIT, GeminiLive.classify(429, "").kind)
        assertEquals(FailureKind.NETWORK, GeminiLive.classify(1006, "").kind)
        assertEquals(FailureKind.SERVER, GeminiLive.classify(1011, "Internal error").kind)
    }
}
