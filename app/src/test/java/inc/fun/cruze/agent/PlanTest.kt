package inc.`fun`.cruze.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Plan-ahead replies, label resolution, speed switches and hedged requests. */
class PlanTest {
    private val home = Observation("launcher", "Home", 1080, 2400, listOf(
        UiElement(1, "Button", "WhatsApp", 100, 100, 300, 300, clickable = true)), null)
    private val chats = Observation("com.whatsapp", "WhatsApp", 1080, 2400, listOf(
        UiElement(1, "Text", "Chats", 0, 0, 200, 80),
        UiElement(2, "Button", "Search", 900, 60, 1000, 160, clickable = true),
        UiElement(3, "Input", "Search…", 100, 60, 880, 160, clickable = true, editable = true, focused = true),
        UiElement(4, "Text", "Rahul Sharma", 120, 400, 900, 480, clickable = true)), null, keyboardOpen = true)

    private fun reply(text: String) = LlmReply(null, null, text)

    @Test fun onePlanManySteps() {
        val plan = AgentProtocol.plan(reply("""{"actions":[{"action":"tap","node_id":1},
            {"action":"tap","label":"Search"},{"action":"type","label":"Search","text":"Rahul"},
            {"action":"tap","label":"Rahul"},{"action":"done","text":"x"}]}"""), home)!!
        assertEquals(AgentAction.Tap(200, 200, 1), plan.first)
        assertEquals(AgentProtocol.PLAN_MAX - 1, plan.rest.size)
        assertEquals(AgentAction.Tap(950, 110, 2), AgentProtocol.resolve(plan.rest[0], chats))
        assertEquals(AgentAction.Type("Rahul", 3, true, false), AgentProtocol.resolve(plan.rest[1], chats))
        assertEquals(AgentAction.Tap(510, 440, 4), AgentProtocol.resolve(plan.rest[2], chats))
    }

    @Test fun unexpectedScreenStopsThePlan() {
        val step = JSONObject("""{"action":"tap","label":"Allow"}""")
        assertNull(AgentProtocol.resolve(step, chats))
    }

    @Test fun nodeIdsOnLaterStepsBecomeLabels() {
        val plan = AgentProtocol.plan(reply("""{"actions":[{"action":"back"},{"action":"tap","node_id":1}]}"""), home)!!
        assertEquals("WhatsApp", plan.rest[0].optString("label"))
    }

    @Test fun singleActionRepliesStillWork() {
        val plan = AgentProtocol.plan(reply("""{"thought":"go","action":"open_app","text":"WhatsApp"}"""), home)!!
        assertEquals(AgentAction.OpenApp("WhatsApp"), plan.first)
        assertTrue(plan.rest.isEmpty())
        assertNull(AgentProtocol.plan(reply("""{"actions":[{"action":"tap","node_id":77}]}"""), home))
    }

    @Test fun promptIsTerse() {
        assertTrue(AgentProtocol.system().length < 1500)
        assertTrue(AgentProtocol.system().contains("\"actions\""))
    }

    // ---- Speed switches ----

    private fun ok(content: String) = HttpResult(200, JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("finish_reason", "stop").put("message", JSONObject().put("role", "assistant").put("content", content)))).toString(), emptyMap())

    @Test fun sendsSpeedSwitchesAndDropsRejectedOnes() {
        val provider = ProviderConfig("sp1", "groq", "Groq", "https://g.example/v1", listOf("k"), listOf("qwen/qwen3-32b"))
        val route = Route(provider, "k", "qwen/qwen3-32b")
        LlmClient.stripped.remove(route.id)
        val bodies = mutableListOf<JSONObject>()
        val client = LlmClient(HttpTransport { _, _, _, body, _ ->
            val json = JSONObject(body!!); bodies += json
            if (json.has("reasoning_effort")) HttpResult(400, """{"error":{"message":"reasoning_effort is not supported with this model"}}""", emptyMap())
            else ok("""{"action":"back"}""")
        })
        val prompt = ChatPrompt("s", "u", "d2VicA==", imageMime = "image/webp", maxTokens = 300)
        client.complete(route, prompt, Capabilities(vision = true, tools = false, json = true))
        assertEquals(2, bodies.size)
        assertEquals(300, bodies[0].getInt("max_tokens"))
        assertEquals(0, bodies[0].getInt("temperature"))
        assertFalse(bodies[1].has("reasoning_effort"))
        assertTrue(bodies[1].toString().contains("data:image/webp;base64"))
        client.complete(route, prompt, Capabilities(vision = true, tools = false, json = true))
        assertEquals("rejected switch is remembered", 3, bodies.size)
    }

    @Test fun openAiUsesMaxCompletionTokens() {
        val provider = ProviderConfig("sp2", "openai", "OpenAI", "https://o.example/v1", listOf("k"), listOf("gpt-5-mini"))
        val body = LlmClient().body(Route(provider, "k", "gpt-5-mini"), ChatPrompt("s", "u", null, maxTokens = 200), Capabilities(false, false, true))
        assertEquals(200, body.getInt("max_completion_tokens"))
        assertFalse(body.has("max_tokens"))
        assertFalse(LlmClient().body(Route(provider, "k", "m"), ChatPrompt("s", "u", null), Capabilities(false, false)).has("temperature"))
    }

    // ---- Hedged requests ----

    @Test fun slowProviderIsRacedByTheNextOne() {
        fun p(id: String) = ProviderConfig(id, "custom", id.uppercase(), "https://$id.example/v1", listOf("k-$id"), listOf("m"))
        val transport = HttpTransport { _, url, _, _, _ ->
            if (url.contains("slow")) { Thread.sleep(1500); ok("""{"action":"home"}""") } else ok("""{"action":"back"}""")
        }
        val routes = listOf(p("slow"), p("fast")).flatMap { it.routes() }
        val router = FallbackRouter(routes, LlmClient(transport), hedgeMs = 200)
        val t = System.currentTimeMillis()
        val reply = router.complete(ChatPrompt("s", "u", null))
        assertTrue(System.currentTimeMillis() - t < 1200)
        assertEquals("FAST", reply.route?.provider?.label)
        assertTrue(reply.text!!.contains("back"))
    }
}
