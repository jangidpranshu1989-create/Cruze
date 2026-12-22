package inc.`fun`.joyride.agent

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Add, order and test OpenAI-compatible providers. Order = fallback priority. */
class ProvidersActivity : ComponentActivity() {
    private val store by lazy { ProviderStore(this) }
    private lateinit var list: LinearLayout
    private val ink = 0xffe6e6e6.toInt()
    private val muted = 0xffa1a1a6.toInt()
    private val card = 0xff1c1c1e.toInt()

    private fun dp(v: Int) = (resources.displayMetrics.density * v).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom); insets
            }
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(32)) }
        root.addView(text("AI providers", 26, ink, 600))
        root.addView(text("Use your own API keys from any OpenAI-compatible provider. No ChatGPT subscription needed. " +
            "Joyride tries providers from top to bottom and switches automatically when one hits a rate limit, runs out of quota or fails.",
            14, muted).apply { setPadding(0, dp(8), 0, dp(16)) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        root.addView(button("Add provider", true) { pickPreset() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        root.addView(button("Reset cooldowns", false) {
            ProviderStore.health(this).reset(); render()
            Toast.makeText(this, "All providers are available again.", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(Switch(this).apply {
            text = "Speak results aloud"
            setTextColor(ink); textSize = 15f
            isChecked = store.speakResults
            setOnCheckedChangeListener { _, on -> store.speakResults = on }
            setPadding(0, dp(16), 0, 0)
        })
        root.addView(text("Speed & modes", 17, ink, 600).apply { setPadding(0, dp(24), 0, dp(4)) })
        root.addView(switch("Always Vision", "Attach a 512 px screenshot every step. Off = text-first: the UI node list only, " +
            "with a screenshot just for web views, games and images (faster, cheaper).", store.alwaysVision) { store.alwaysVision = it })
        liveSwitch = switch("Gemini Live Mode (Real-Time)", "", store.liveMode) { on ->
            store.liveMode = on; if (on) store.liveBlockedUntil = 0; renderModes()
        }
        root.addView(liveSwitch)
        micSwitch = switch("Live: talk with the microphone", "Stream your voice to Gemini Live and hear its replies.", store.liveMic) { on ->
            store.liveMic = on
            if (on && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4)
        }
        root.addView(micSwitch)
        liveModel = small("") { editLiveModel() }
        root.addView(liveModel)
        root.addView(button("Done", false) { setResult(RESULT_OK); finish() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        scroll.addView(root)
        setContentView(scroll)
        render()
        if (state == null && store.load().isEmpty()) pickPreset()
    }

    private lateinit var liveSwitch: View
    private lateinit var micSwitch: View
    private lateinit var liveModel: TextView

    /** A switch with a muted explanation underneath. The subtitle view is tagged for updates. */
    private fun switch(title: String, subtitle: String, checked: Boolean, changed: (Boolean) -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, 0)
        val sw = Switch(this@ProvidersActivity).apply {
            text = title; setTextColor(ink); textSize = 15f; isChecked = checked; tag = "switch"
            setOnCheckedChangeListener { _, on -> changed(on) }
        }
        addView(sw)
        addView(text(subtitle, 13, muted).apply { tag = "subtitle"; visibility = if (subtitle.isEmpty()) View.GONE else View.VISIBLE })
    }

    private fun renderModes() {
        if (!::liveSwitch.isInitialized) return
        val available = store.liveAvailable
        val sw = liveSwitch.findViewWithTag<Switch>("switch")
        sw.isEnabled = available
        val sub = liveSwitch.findViewWithTag<TextView>("subtitle")
        val blocked = store.liveBlockedUntil - System.currentTimeMillis()
        sub.text = when {
            !available -> "Add a Google Gemini provider with an API key to use real-time mode."
            blocked > 0 && store.liveMode -> "Live limit reached. Using the fast loop for " + FallbackRouter.human(blocked) + "."
            else -> "Streams the screen to Gemini over a WebSocket and lets it act through function calls. " +
                "If Live hits a quota or rate limit, the task continues in the fast loop with your other providers."
        }
        sub.visibility = View.VISIBLE
        val liveOn = available && store.liveMode
        micSwitch.visibility = if (liveOn) View.VISIBLE else View.GONE
        liveModel.visibility = if (liveOn) View.VISIBLE else View.GONE
        liveModel.text = "Live model: " + store.liveModel + " (change)"
    }

    private fun editLiveModel() {
        val input = field("Live model ID", store.liveModel)
        AlertDialog.Builder(this).setTitle("Gemini Live model")
            .setMessage("Default: ${GeminiLive.DEFAULT_MODEL}. Use any model that supports the Live API (BidiGenerateContent).")
            .setView(FrameLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(input) })
            .setPositiveButton("Save") { _, _ -> store.liveModel = input.text.toString(); renderModes() }
            .setNeutralButton("Default") { _, _ -> store.liveModel = GeminiLive.DEFAULT_MODEL; renderModes() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun text(s: CharSequence, size: Int = 15, color: Int = ink, weight: Int = 400) = TextView(this).apply {
        text = s; textSize = size.toFloat(); setTextColor(color)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
    }

    private fun button(label: String, primary: Boolean, tap: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 16f
        setTextColor(if (primary) Color.BLACK else ink)
        background = GradientDrawable().apply { cornerRadius = dp(100).toFloat(); setColor(if (primary) Color.WHITE else 0xff262626.toInt()) }
        minimumHeight = dp(52)
        stateListAnimator = null
        setOnClickListener { tap() }
    }

    private fun small(label: String, tap: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(0xff8ab4f8.toInt()); textSize = 14f
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setOnClickListener { tap() }
    }

    private fun render() {
        renderModes()
        list.removeAllViews()
        val providers = store.load()
        if (providers.isEmpty()) list.addView(text("No providers yet. Free options: Google Gemini, Groq, OpenRouter, NVIDIA NIM.", 14, muted))
        val health = ProviderStore.health(this)
        providers.forEachIndexed { index, p ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(8), dp(4))
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(card) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(text("${index + 1}. ${p.label}", 17, ink, 600), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(Switch(this).apply {
                isChecked = p.enabled
                contentDescription = "Enable ${p.label}"
                setOnCheckedChangeListener { _, on -> store.upsert(p.copy(enabled = on)); render() }
            })
            box.addView(head)
            val keys = if (p.apiKeys.isEmpty()) "no key" else "${p.apiKeys.size} key" + (if (p.apiKeys.size > 1) "s" else "")
            box.addView(text(p.models.joinToString(" → ") + "\n" + keys + (if (p.vision) " · reads screenshots" else " · text only"), 13, muted))
            health.status(p)?.let { box.addView(text(it, 13, 0xfffbbc04.toInt())) }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(small("Edit") { edit(p, null) })
            actions.addView(small("Test") { test(p) })
            if (index > 0) actions.addView(small("Up") { store.move(p.id, -1); render() })
            if (index < providers.size - 1) actions.addView(small("Down") { store.move(p.id, 1); render() })
            actions.addView(small("Delete") {
                AlertDialog.Builder(this).setMessage("Delete ${p.label}?")
                    .setPositiveButton("Delete") { _, _ -> store.remove(p.id); render() }
                    .setNegativeButton(android.R.string.cancel, null).show()
            })
            box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(actions) })
            list.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
    }

    private fun pickPreset() {
        val presets = ProviderPresets.all
        AlertDialog.Builder(this).setTitle("Add provider")
            .setItems(presets.map { it.label + "\n" + it.note }.toTypedArray()) { _, i -> edit(null, presets[i]) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun field(hint: String, value: String, multi: Boolean = false, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 15f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0) or
            (if (secret) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI)
        if (multi) { minLines = 1; maxLines = 4 }
    }

    private fun edit(existing: ProviderConfig?, preset: ProviderPreset?) {
        val p = preset ?: ProviderPresets.find(existing?.preset ?: "custom") ?: ProviderPresets.all.last()
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val label = field("Name", existing?.label ?: p.label)
        val url = field("Base URL (…/v1)", existing?.baseUrl ?: p.baseUrl)
        val keys = field(if (p.keyRequired) "API key(s), one per line" else "API key (optional)",
            existing?.apiKeys?.joinToString("\n").orEmpty(), multi = true, secret = true)
        val models = field("Model(s), comma separated. First is tried first.", existing?.models?.joinToString(", ") ?: p.models.joinToString(", "), multi = true)
        val vision = CheckBox(this).apply { text = "Model can read screenshots (vision)"; isChecked = existing?.vision ?: p.vision }
        form.addView(text(label = "Name")); form.addView(label)
        form.addView(text(label = "Base URL")); form.addView(url)
        form.addView(text(label = "API keys")); form.addView(keys)
        form.addView(text(label = "Models")); form.addView(models)
        form.addView(vision)
        if (p.keyUrl.isNotBlank()) form.addView(small("Get a key: " + p.keyUrl) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.keyUrl))) }
        })
        form.addView(small("Load models from server") {
            val draft = draft(existing, p, label, url, keys, models, vision)
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { LlmClient().listModels(draft) } }
                result.onSuccess { ids ->
                    if (ids.isEmpty()) return@onSuccess toast("The server returned no models.")
                    val chosen = BooleanArray(ids.size) { ids[it] in ProviderConfig.split(models.text.toString()) }
                    AlertDialog.Builder(this@ProvidersActivity).setTitle("Choose models (in order)")
                        .setMultiChoiceItems(ids.toTypedArray(), chosen) { _, i, on -> chosen[i] = on }
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            val current = ProviderConfig.split(models.text.toString()).filter { it in ids && chosen[ids.indexOf(it)] }
                            val added = ids.filterIndexed { i, id -> chosen[i] && id !in current }
                            models.setText((current + added).joinToString(", "))
                        }.setNegativeButton(android.R.string.cancel, null).show()
                }.onFailure { toast("Couldn't load models: " + (it.message ?: it.javaClass.simpleName)) }
            }
        })
        AlertDialog.Builder(this).setTitle(if (existing == null) "Add ${p.label}" else "Edit ${existing.label}")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save") { _, _ ->
                val config = draft(existing, p, label, url, keys, models, vision)
                when {
                    !config.baseUrl.startsWith("http") -> toast("Enter a base URL starting with https://")
                    config.models.isEmpty() -> toast("Enter at least one model ID.")
                    p.keyRequired && config.apiKeys.isEmpty() -> toast("Enter an API key.")
                    else -> { store.upsert(config); render(); test(config) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun text(label: String) = text(label, 12, muted).apply { setPadding(0, dp(10), 0, 0) }

    private fun draft(existing: ProviderConfig?, p: ProviderPreset, label: EditText, url: EditText, keys: EditText,
                      models: EditText, vision: CheckBox) = ProviderConfig(
        id = existing?.id ?: ProviderStore.newId(), preset = p.id,
        label = label.text.toString().trim().ifBlank { p.label },
        baseUrl = url.text.toString().trim().trimEnd('/'),
        apiKeys = ProviderConfig.split(keys.text.toString()),
        models = ProviderConfig.split(models.text.toString()),
        enabled = existing?.enabled ?: true, vision = vision.isChecked, tools = existing?.tools ?: true)

    /** Sends a tiny request through each model of this provider. */
    private fun test(p: ProviderConfig) {
        toast("Testing ${p.label}…")
        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) {
                p.routes().map { route ->
                    val prompt = ChatPrompt("Reply with the single word OK.", "Say OK.", null)
                    val outcome = runCatching { LlmClient(timeoutMs = 30_000).complete(route, prompt, Capabilities(false, false)) }
                    route.name + ": " + outcome.fold({ "works" }, { (it as? LlmFailure)?.message ?: it.javaClass.simpleName })
                }
            }
            AlertDialog.Builder(this@ProvidersActivity).setTitle("Test results")
                .setMessage(lines.ifEmpty { listOf("Nothing to test. Add a key and a model.") }.joinToString("\n\n"))
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
