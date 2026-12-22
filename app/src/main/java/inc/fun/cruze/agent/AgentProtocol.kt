package inc.`fun`.cruze.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One visible UI element, in screenshot coordinates. */
data class UiElement(
    val id: Int,
    val role: String,
    val text: String,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
) {
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2

    fun describe(): String {
        val flags = buildList {
            if (clickable) add("tap")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (checked == true) add("checked")
            if (checked == false) add("unchecked")
            if (selected) add("selected")
            if (focused) add("focused")
            if (!enabled) add("disabled")
        }
        val label = text.replace('\n', ' ').take(80)
        return "#$id $role" + (if (label.isNotBlank()) " \"$label\"" else "") +
            " [$left,$top,$right,$bottom]" + (if (flags.isNotEmpty()) " " + flags.joinToString(",") else "")
    }
}

data class Observation(
    val app: String,
    val appLabel: String,
    val width: Int,
    val height: Int,
    val elements: List<UiElement>,
    val jpegBase64: String?,
    val keyboardOpen: Boolean = false,
    /** Size of the attached screenshot, 0 when none. */
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val imageMime: String = "image/jpeg",
) {
    val tree get() = UiTreeParser.format(elements)
}

/** A validated action the device can run. */
sealed class AgentAction {
    data class Tap(val x: Int, val y: Int, val element: Int?, val long: Boolean = false) : AgentAction()
    data class Type(val text: String, val element: Int?, val clear: Boolean, val submit: Boolean) : AgentAction()
    data class Scroll(val direction: String, val element: Int?) : AgentAction()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val durationMs: Long) : AgentAction()
    data class Press(val key: String) : AgentAction()
    data class OpenApp(val name: String) : AgentAction()
    data class Wait(val seconds: Double) : AgentAction()
    data class Finish(val message: String, val success: Boolean) : AgentAction()

    fun summary(): String = when (this) {
        is Tap -> (if (long) "long_press" else "tap") + (element?.let { " #$it" } ?: " ($x,$y)")
        is Type -> "type \"" + text.take(40) + "\"" + (element?.let { " into #$it" } ?: "") + (if (submit) " + enter" else "")
        is Scroll -> "scroll $direction" + (element?.let { " #$it" } ?: "")
        is Swipe -> "swipe ($x1,$y1)→($x2,$y2)"
        is Press -> "press $key"
        is OpenApp -> "open_app \"$name\""
        is Wait -> "wait ${seconds}s"
        is Finish -> "finish: " + message.take(60)
    }
}

data class Decision(val action: AgentAction, val thought: String)

/** One look at the screen, several actions. [rest] are raw steps resolved just before they run. */
data class Plan(val first: AgentAction, val rest: List<JSONObject>, val thought: String = "")

object AgentProtocol {
    val keys = listOf("back", "home", "recents", "notifications", "quick_settings", "enter")

    /** Most steps a single reply may plan ahead. */
    const val PLAN_MAX = 4

    /**
     * Terse plan-ahead prompt. One look at the screen yields up to four actions, so a
     * typical task needs one or two model calls instead of one per tap. No prose is
     * allowed in the reply, which keeps output tokens (and latency) minimal.
     */
    fun system(): String = """
You operate an Android phone. Input: task, recent actions, app, and UI nodes as [id] Role "label" at (x, y) {flags}.
A screenshot with numbered boxes is attached only when nodes can't describe the screen.

Reply with ONLY JSON, no prose:
{"actions":[{"action":"tap","node_id":3},{"action":"type","label":"Search","text":"Rahul","submit":true},{"action":"tap","label":"Rahul"}]}

action: tap|long_press|type|swipe|scroll|back|home|enter|open_app|wait|done
- First action: use node_id from the list (or x,y only if no node fits).
- Plan up to 4 actions you are confident of. For actions on screens you have not seen yet, give "label":
  the exact visible text you expect to tap/type into there. Stop the plan where you can't predict the screen.
- type: "text", optional "submit":true. open_app: "text" = app name. scroll: "direction" up|down|left|right.
  swipe: x,y,x2,y2. done: "text" = short answer in the user's language, "success":false if it failed. done must be last.
- Use open_app to launch apps. Never type passwords, payment details or codes. Never confirm purchases,
  payments or deletions unless the task says so. If the last action changed nothing, try something else.
""".trim()

    private fun prop(type: String, description: String, enum: List<String>? = null) = JSONObject()
        .put("type", type).put("description", description).apply { if (enum != null) put("enum", JSONArray(enum)) }

    private fun tool(name: String, description: String, props: Map<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val properties = JSONObject().put("thought", prop("string", "One short sentence: why this action."))
        props.forEach { (k, v) -> properties.put(k, v) }
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required))))
    }

    val tools: JSONArray by lazy {
        val element = prop("integer", "Element id from the list.")
        val x = prop("integer", "Screenshot x coordinate, if no element fits.")
        val y = prop("integer", "Screenshot y coordinate, if no element fits.")
        JSONArray()
            .put(tool("tap", "Tap an element or point.", mapOf("element" to element, "x" to x, "y" to y)))
            .put(tool("long_press", "Long-press an element or point.", mapOf("element" to element, "x" to x, "y" to y)))
            .put(tool("type_text", "Type into the focused field, or into the given editable element.", mapOf(
                "text" to prop("string", "Text to enter."), "element" to element,
                "clear" to prop("boolean", "Replace existing text (default true)."),
                "submit" to prop("boolean", "Press Enter/Search afterwards.")), listOf("text")))
            .put(tool("scroll", "Scroll the screen or a scrollable element. 'down' reveals content below.", mapOf(
                "direction" to prop("string", "Direction", listOf("up", "down", "left", "right")), "element" to element), listOf("direction")))
            .put(tool("swipe", "Swipe between two screenshot points.", mapOf(
                "x1" to prop("integer", "start x"), "y1" to prop("integer", "start y"),
                "x2" to prop("integer", "end x"), "y2" to prop("integer", "end y"),
                "duration_ms" to prop("integer", "Duration, default 300.")), listOf("x1", "y1", "x2", "y2")))
            .put(tool("press", "Press a system key.", mapOf("key" to prop("string", "Key", keys)), listOf("key")))
            .put(tool("open_app", "Launch an installed app by its name.", mapOf("name" to prop("string", "App name, e.g. Settings")), listOf("name")))
            .put(tool("wait", "Wait for loading.", mapOf("seconds" to prop("number", "1 to 10"))))
            .put(tool("finish", "End the task and tell the user the result.", mapOf(
                "message" to prop("string", "Answer or summary for the user."),
                "success" to prop("boolean", "Whether the task was completed.")), listOf("message")))
    }

    fun userPrompt(task: String, observation: Observation, history: List<String>, step: Int, maxSteps: Int, note: String?): String {
        val sb = StringBuilder()
        sb.append("Task: ").append(task).append('\n')
        sb.append("Step ").append(step).append('/').append(maxSteps).append('\n')
        if (history.isNotEmpty()) {
            sb.append("Recent actions:\n")
            history.forEach { sb.append("- ").append(it).append('\n') }
        }
        if (note != null) sb.append("Note: ").append(note).append('\n')
        sb.append("App: ").append(observation.appLabel).append(" (").append(observation.app).append(")\n")
        sb.append("Screen: ").append(observation.width).append('x').append(observation.height)
        if (observation.keyboardOpen) sb.append(", keyboard open")
        sb.append('\n')
        if (observation.jpegBase64 != null) {
            val f = observation.width.toDouble() / observation.imageWidth.coerceAtLeast(1)
            sb.append("Screenshot attached at ").append(observation.imageWidth).append('x').append(observation.imageHeight)
                .append(". Multiply screenshot pixels by ").append(String.format(Locale.ROOT, "%.3f", f))
                .append(" to get screen x,y. Numbered boxes match node ids.\n")
        }
        sb.append("Nodes:\n").append(observation.tree).append('\n')
        sb.append("Reply with the JSON plan.")
        return sb.toString()
    }

    /** Converts a model reply into a validated action, or null when it is unusable. */
    fun decide(reply: LlmReply, observation: Observation): Decision? {
        var name = reply.tool
        var args = reply.arguments
        if (name == null) {
            val json = reply.text?.let { LlmClient.extractJson(it) }
            if (json == null) {
                // A plain-text answer without a tool call is treated as the final answer.
                val text = reply.text?.trim().orEmpty()
                return if (text.isNotEmpty() && text.length < 2000 && !text.contains('{'))
                    Decision(AgentAction.Finish(text, true), "") else null
            }
            name = json.optString("action").ifBlank { json.optString("name").ifBlank { json.optString("tool") } }
            args = json.optJSONObject("arguments") ?: json.optJSONObject("parameters") ?: json.optJSONObject("args") ?: json
        }
        val a = args ?: JSONObject()
        val thought = a.optString("thought").ifBlank { a.optString("reason") }
        val action = toAction(name.lowercase(Locale.ROOT).trim(), a, observation) ?: return null
        return Decision(action, thought)
    }

    /**
     * A plan of up to [PLAN_MAX] steps. Single-action replies (and tool calls) are a
     * one-step plan. The first step is resolved against [observation]; later steps are
     * resolved by [resolve] against the screen as it looks when their turn comes.
     */
    fun plan(reply: LlmReply, observation: Observation): Plan? {
        val json = if (reply.tool == null) reply.text?.let { LlmClient.extractJson(it) } else null
        val list = json?.optJSONArray("actions") ?: json?.optJSONArray("plan") ?: json?.optJSONArray("steps")
        if (list == null || list.length() == 0) return decide(reply, observation)?.let { Plan(it.action, emptyList(), it.thought) }
        val steps = (0 until minOf(list.length(), PLAN_MAX)).mapNotNull { list.optJSONObject(it) }
        if (steps.isEmpty()) return null
        val first = steps[0]
        val firstAction = resolve(first, observation) ?: return null
        val rest = steps.drop(1).map { step ->
            // A node id is only meaningful on the screen it came from; carry its label along.
            if (!step.has("label")) {
                val id = step.int("node_id", "element", "id")
                observation.elements.firstOrNull { it.id == id }?.text?.takeIf { it.isNotBlank() }?.let { step.put("label", it) }
            }
            step
        }
        return Plan(firstAction, rest, first.optString("thought"))
    }

    /** Turns one plan step into an action on the current screen, or null if its target isn't there. */
    fun resolve(step: JSONObject, observation: Observation): AgentAction? {
        val name = step.optString("action").ifBlank { step.optString("name").ifBlank { step.optString("tool") } }
            .lowercase(Locale.ROOT).trim()
        val label = step.optString("label").trim()
        val args = JSONObject(step.toString())
        if (label.isNotEmpty() && name in targeted) {
            val wantsEdit = name in listOf("type", "type_text", "input_text", "set_text")
            val match = find(observation, label, wantsEdit)
            if (match != null) {
                args.put("node_id", match.id); args.remove("x"); args.remove("y")
            } else if (!wantsEdit || !observation.keyboardOpen) return null
            else args.remove("node_id")
        }
        return toAction(name, args, observation)
    }

    private val targeted = setOf("tap", "click", "long_press", "longpress", "type", "type_text", "input_text", "set_text", "scroll")

    /** Best on-screen node for a label: exact text first, then contains; actionable nodes win ties. */
    fun find(observation: Observation, label: String, editable: Boolean = false): UiElement? {
        val want = label.lowercase(Locale.ROOT)
        fun score(e: UiElement): Int {
            val text = e.text.lowercase(Locale.ROOT)
            if (text.isEmpty()) return 0
            val base = when {
                text == want -> 100
                text.startsWith(want) -> 70
                text.contains(want) -> 50
                want.contains(text) && text.length >= 3 -> 30
                else -> return 0
            }
            return base + (if (editable && e.editable) 40 else 0) + (if (e.clickable || e.editable) 10 else 0)
        }
        return observation.elements.map { it to score(it) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    private fun JSONObject.int(vararg names: String): Int? {
        for (n in names) {
            if (!has(n) || isNull(n)) continue
            val v = opt(n)
            when (v) {
                is Number -> return v.toInt()
                is String -> v.trim().removePrefix("#").toDoubleOrNull()?.let { return it.toInt() }
            }
        }
        return null
    }

    private fun point(a: JSONObject, o: Observation): Triple<Int, Int, Int?>? {
        val id = a.int("node_id", "element", "element_id", "node", "id", "index")
        // node_id wins: its center is an exact target. Unknown ids fall back to raw x,y.
        o.elements.firstOrNull { it.id == id }?.let { return Triple(it.cx, it.cy, it.id) }
        var x = a.int("x")
        var y = a.int("y")
        if (x == null || y == null) {
            val c = a.optJSONArray("coordinate") ?: a.optJSONArray("point")
            if (c != null && c.length() >= 2) { x = c.optInt(0); y = c.optInt(1) }
        }
        if (x == null || y == null || x !in 0 until o.width || y !in 0 until o.height) return null
        return Triple(x, y, null)
    }

    private fun toAction(name: String, a: JSONObject, o: Observation): AgentAction? = when (name) {
        "tap", "click", "press_element" -> point(a, o)?.let { AgentAction.Tap(it.first, it.second, it.third) }
        "long_press", "longpress", "long_click" -> point(a, o)?.let { AgentAction.Tap(it.first, it.second, it.third, long = true) }
        "type_text", "type", "input_text", "set_text" -> {
            val text = a.optString("text").ifEmpty { a.optString("value") }
            val element = a.int("node_id", "element", "element_id", "id")
            if (text.isEmpty() || text.length > 4000) null
            else AgentAction.Type(text, element?.takeIf { id -> o.elements.any { it.id == id } },
                a.optBoolean("clear", true), a.optBoolean("submit", a.optBoolean("enter", false)))
        }
        "scroll" -> {
            val direction = a.optString("direction").ifBlank { a.optString("text") }.ifBlank { "down" }.lowercase(Locale.ROOT)
            val element = a.int("node_id", "element", "element_id", "id")
            if (direction !in listOf("up", "down", "left", "right")) null
            else AgentAction.Scroll(direction, element?.takeIf { id -> o.elements.any { it.id == id } })
        }
        "swipe", "drag" -> {
            val x1 = a.int("x1", "from_x", "start_x", "x"); val y1 = a.int("y1", "from_y", "start_y", "y")
            val x2 = a.int("x2", "to_x", "end_x"); val y2 = a.int("y2", "to_y", "end_y")
            if (x1 == null || y1 == null || x2 == null || y2 == null) null
            else AgentAction.Swipe(x1.coerceIn(0, o.width - 1), y1.coerceIn(0, o.height - 1),
                x2.coerceIn(0, o.width - 1), y2.coerceIn(0, o.height - 1),
                a.optLong("duration_ms", 300).coerceIn(50, 3000))
        }
        "press", "press_key", "key", "navigate" -> {
            val key = a.optString("key").ifBlank { a.optString("button") }.lowercase(Locale.ROOT)
                .replace("go_", "").replace("_button", "").let { if (it == "return") "enter" else if (it == "recent" || it == "overview") "recents" else it }
            if (key in keys) AgentAction.Press(key) else null
        }
        "back", "home", "recents", "enter" -> AgentAction.Press(name)
        "open_app", "launch", "launch_app", "open" -> a.optString("name").ifBlank { a.optString("app").ifBlank { a.optString("text") } }
            .takeIf { it.isNotBlank() }?.let { AgentAction.OpenApp(it.trim()) }
        "wait", "sleep" -> AgentAction.Wait(a.optDouble("seconds", 2.0).takeIf { !it.isNaN() }?.coerceIn(0.5, 10.0) ?: 2.0)
        "finish", "done", "answer", "complete", "stop" -> AgentAction.Finish(
            a.optString("message").ifBlank { a.optString("text").ifBlank { a.optString("answer").ifBlank { "Done." } } },
            a.optBoolean("success", true))
        else -> null
    }
}
