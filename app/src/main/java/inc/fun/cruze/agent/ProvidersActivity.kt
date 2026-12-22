package inc.`fun`.cruze.agent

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
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Bring your own AI: add, order and test OpenAI-compatible providers. Order = fallback priority.
 * Styled like the rest of Cruze: black page, Joy on top, centered title, rounded cards and pill buttons.
 */
class ProvidersActivity : ComponentActivity() {
    private val store by lazy { ProviderStore(this) }
    private lateinit var list: LinearLayout
    private val ink = 0xffe6e6e6.toInt()
    private val muted = 0xffa1a1a6.toInt()
    private val card = 0xff161618.toInt()
    private val fieldBg = 0xff1c1c1e.toInt()
    private val blue = 0xff459dff.toInt()
    private val amber = 0xfffbbc04.toInt()

    private fun dp(v: Int) = (resources.displayMetrics.density * v).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom); insets
            }
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(4), dp(24), dp(32)) }
        root.addView(ImageButton(this).apply {
            setImageResource(inc.`fun`.cruze.R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { setResult(RESULT_OK); finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = -dp(14) })
        root.addView(ImageView(this).apply {
            setImageResource(inc.`fun`.cruze.R.drawable.cursor)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(76), dp(76)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4) })
        root.addView(centered("Bring your own AI", 24, ink, 500).apply { isAccessibilityHeading = true; setPadding(0, dp(18), 0, 0) })
        root.addView(centered("Use your own API keys. No subscription needed. Cruze tries your providers from top to bottom " +
            "and switches automatically on a rate limit, empty quota or error.", 15, muted, 500).apply { setPadding(dp(4), dp(10), dp(4), dp(24)) })

        root.addView(section("Providers"))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        root.addView(pill("Add provider", true) { pickPreset() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        root.addView(section("Voice"))
        val voice = group()
        voice.addView(row("Hands-free voice", voiceDetail(), null, null))
        voice.addView(divider())
        voice.addView(row("Speak results aloud", "Cruze tells you what it did, then listens for your next request.", store.speakResults) { store.speakResults = it })
        root.addView(voice)

        root.addView(section("Speed & modes"))
        val modes = group()
        modes.addView(row("Always Vision", "Attach a 512 px screenshot every step. Off = text-first: the UI node list only, " +
            "with a screenshot just for web views, games and images (faster, cheaper).", store.alwaysVision) { store.alwaysVision = it })
        modes.addView(divider())
        liveSwitch = row("Gemini Live Mode (Real-Time)", "", store.liveMode) { on ->
            store.liveMode = on; if (on) store.liveBlockedUntil = 0; renderModes()
        }
        modes.addView(liveSwitch)
        micDivider = divider().also { modes.addView(it) }
        micSwitch = row("Live: talk with the microphone", "Stream your voice to Gemini Live and hear its replies.", store.liveMic) { on ->
            store.liveMic = on
            if (on && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4)
        }
        modes.addView(micSwitch)
        liveModel = chip("") { editLiveModel() }
        modes.addView(liveModel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(14), 0, 0, dp(14)) })
        root.addView(modes)

        root.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(pill("Reset cooldowns", false) {
            ProviderStore.health(this).reset(); render()
            Toast.makeText(this, "All providers are available again.", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(28) })
        root.addView(pill("Done", true) { setResult(RESULT_OK); finish() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        scroll.addView(root)
        setContentView(scroll)
        render()
        if (state == null && store.load().isEmpty()) pickPreset()
    }

    private lateinit var liveSwitch: View
    private lateinit var micSwitch: View
    private lateinit var micDivider: View
    private lateinit var liveModel: TextView
    private var voiceRow: TextView? = null

    private fun voiceDetail(): String {
        val names = VoiceInput.transcribers(store.load()).map { it.name }.distinct()
        return if (names.isEmpty()) "Tap Start and just talk. Cruze listens with your phone's speech service, no popup. " +
            "Add a Groq, OpenAI or Gemini key to transcribe with your own key."
        else "Tap Start and just talk, no popup. Transcribed with " + names.joinToString(" → ") +
            ", then your phone's speech service if those fail."
    }

    // ---- Building blocks, matching the setup pages --------------------------------------

    private fun centered(s: CharSequence, size: Int, color: Int, weight: Int) = TextView(this).apply {
        text = s; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
    }

    private fun text(s: CharSequence, size: Int = 15, color: Int = ink, weight: Int = 400) = TextView(this).apply {
        text = s; textSize = size.toFloat(); setTextColor(color)
        setLineSpacing(dp(1).toFloat(), 1f)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
    }

    private fun section(label: String) = text(label.uppercase(), 12, muted, 600).apply {
        letterSpacing = .08f
        setPadding(dp(6), dp(26), 0, dp(10))
        isAccessibilityHeading = true
    }

    private fun rounded(color: Int, radius: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat(); setColor(color)
        if (stroke) setStroke(maxOf(1, dp(1) - 1), 0x1fffffff)
    }

    private fun group() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 24, stroke = true)
        clipToOutline = true
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(0x14ffffff)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, maxOf(1, dp(1) - 1)).apply { marginStart = dp(18) }
    }

    /** A settings row: title, muted detail, and a switch when [checked] isn't null. Subtitle is tagged for updates. */
    private fun row(title: String, subtitle: String, checked: Boolean?, changed: ((Boolean) -> Unit)?) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), dp(16), dp(14), dp(16))
        val words = LinearLayout(this@ProvidersActivity).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(title, 16, ink, 500))
        words.addView(text(subtitle, 13, muted).apply {
            tag = "subtitle"; setPadding(0, dp(4), 0, 0)
            visibility = if (subtitle.isEmpty()) View.GONE else View.VISIBLE
        })
        addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (checked != null) {
            val sw = Switch(this@ProvidersActivity).apply {
                isChecked = checked; tag = "switch"; contentDescription = title
                setOnCheckedChangeListener { _, on -> changed?.invoke(on) }
            }
            addView(sw, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12) })
            setOnClickListener { if (sw.isEnabled) sw.toggle() }
        } else if (title == "Hands-free voice") voiceRow = words.findViewWithTag("subtitle")
    }

    private fun pill(label: String, primary: Boolean, tap: () -> Unit) = object : Button(this) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .97f else 1f
            animate().scaleX(scale).scaleY(scale).alpha(if (pressed) .85f else 1f)
                .setInterpolator(if (pressed) null else OvershootInterpolator())
                .setDuration(if (pressed) 80 else 200).start()
        }
    }.apply {
        text = label; isAllCaps = false; textSize = 17f; letterSpacing = 0f
        includeFontPadding = false; gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(60)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        stateListAnimator = null
        setTextColor(if (primary) Color.BLACK else ink)
        background = rounded(if (primary) Color.WHITE else 0xff262626.toInt(), 100)
        setOnClickListener { tap() }
    }

    private fun chip(label: String, danger: Boolean = false, tap: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        setTextColor(if (danger) 0xffff8a80.toInt() else ink)
        background = rounded(0xff262626.toInt(), 100)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { tap() }
    }

    private fun renderModes() {
        if (!::liveSwitch.isInitialized) return
        voiceRow?.text = voiceDetail()
        val available = store.liveAvailable
        val sw = liveSwitch.findViewWithTag<Switch>("switch")
        sw.isEnabled = available
        liveSwitch.alpha = if (available) 1f else .55f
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
        micDivider.visibility = if (liveOn) View.VISIBLE else View.GONE
        liveModel.visibility = if (liveOn) View.VISIBLE else View.GONE
        liveModel.text = "Live model: " + store.liveModel
    }

    private fun editLiveModel() {
        val input = field("Live model ID", store.liveModel)
        val form = form()
        form.addView(fieldLabel("Model")); form.addView(input)
        sheet("Gemini Live model",
            "Default: ${GeminiLive.DEFAULT_MODEL}. Use any model that supports the Live API (BidiGenerateContent).", form,
            listOf("Save" to { store.liveModel = input.text.toString(); renderModes(); true },
                "Use default" to { store.liveModel = GeminiLive.DEFAULT_MODEL; renderModes(); true }))
    }

    /** A dark rounded dialog in the app's style. Each action returns true to close. */
    private fun sheet(title: String, message: String?, body: View?, actions: List<Pair<String, () -> Boolean>>,
                      cancel: String? = "Cancel"): android.app.Dialog {
        val dialog = android.app.Dialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 28, stroke = true)
            setPadding(dp(22), dp(24), dp(22), dp(18))
        }
        box.addView(centered(title, 20, ink, 500))
        if (!message.isNullOrBlank()) box.addView(centered(message, 14, muted, 400).apply { setPadding(0, dp(8), 0, 0) })
        if (body != null) box.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(body) },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(14) })
        actions.forEachIndexed { i, (label, act) ->
            box.addView(pill(label, i == 0) { if (act()) dialog.dismiss() }.apply { minimumHeight = dp(52); textSize = 16f },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(if (i == 0) 18 else 8) })
        }
        if (cancel != null) box.addView(TextView(this).apply {
            text = cancel; textSize = 15f; setTextColor(muted); gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 500, false)
            setPadding(0, dp(14), 0, dp(4))
            setOnClickListener { dialog.dismiss() }
        })
        val frame = FrameLayout(this).apply { setPadding(dp(16), dp(16), dp(16), dp(16)); addView(box) }
        dialog.setContentView(frame)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(minOf(resources.displayMetrics.widthPixels, dp(460)), WRAP_CONTENT)
            setDimAmount(.7f)
        }
        dialog.show()
        return dialog
    }

    private fun form() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun fieldLabel(label: String) = text(label, 13, muted, 500).apply { setPadding(dp(4), dp(12), 0, dp(6)) }

    private fun render() {
        renderModes()
        list.removeAllViews()
        val providers = store.load()
        if (providers.isEmpty()) list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 24, stroke = true)
            setPadding(dp(20), dp(22), dp(20), dp(22))
            addView(centered("No providers yet", 16, ink, 500))
            addView(centered("Free options: Google Gemini, Groq, OpenRouter, NVIDIA NIM.", 14, muted, 400).apply { setPadding(0, dp(6), 0, 0) })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        val health = ProviderStore.health(this)
        providers.forEachIndexed { index, p ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(12), dp(14))
                background = rounded(card, 24, stroke = true)
                alpha = if (p.enabled) 1f else .6f
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(TextView(this).apply {
                text = "${index + 1}"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(blue) }
                contentDescription = "Priority ${index + 1}"
            }, LinearLayout.LayoutParams(dp(28), dp(28)))
            head.addView(text(p.label, 17, ink, 600).apply { setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(Switch(this).apply {
                isChecked = p.enabled
                contentDescription = "Enable ${p.label}"
                setOnCheckedChangeListener { _, on -> store.upsert(p.copy(enabled = on)); render() }
            })
            box.addView(head)
            val keys = if (p.apiKeys.isEmpty()) "no key" else "${p.apiKeys.size} key" + (if (p.apiKeys.size > 1) "s" else "")
            box.addView(text(p.models.joinToString(" → "), 14, ink).apply { setPadding(dp(40), dp(8), dp(4), 0) })
            box.addView(text(keys + (if (p.vision) " · reads screenshots" else " · text only"), 13, muted).apply { setPadding(dp(40), dp(3), 0, 0) })
            health.status(p)?.let { box.addView(text(it, 13, amber).apply { setPadding(dp(40), dp(6), dp(4), 0) }) }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(40), 0, 0, 0) }
            fun add(v: View) = actions.addView(v, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            add(chip("Test") { test(p) })
            add(chip("Edit") { edit(p, null) })
            if (index > 0) add(chip("Up") { store.move(p.id, -1); render() })
            if (index < providers.size - 1) add(chip("Down") { store.move(p.id, 1); render() })
            add(chip("Delete", danger = true) {
                sheet("Delete ${p.label}?", "Its keys are removed from this phone.", null,
                    listOf("Delete" to { store.remove(p.id); render(); true }))
            })
            box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(actions) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
            list.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
    }

    private fun pickPreset() {
        val items = form()
        lateinit var dialog: android.app.Dialog
        ProviderPresets.all.forEach { preset ->
            items.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(fieldBg, 18)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(text(preset.label, 16, ink, 500))
                addView(text(preset.note, 13, muted).apply { setPadding(0, dp(3), 0, 0) })
                setOnClickListener { dialog.dismiss(); edit(null, preset) }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
        dialog = sheet("Add provider", "Pick where your API key is from.", items, emptyList())
    }

    private fun field(hint: String, value: String, multi: Boolean = false, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 15f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0) or
            (if (secret) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI)
        if (multi) { minLines = 1; maxLines = 4 }
        setTextColor(ink); setHintTextColor(0xff6e6e73.toInt())
        background = rounded(fieldBg, 16)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    private fun edit(existing: ProviderConfig?, preset: ProviderPreset?) {
        val p = preset ?: ProviderPresets.find(existing?.preset ?: "custom") ?: ProviderPresets.all.last()
        val form = form()
        val label = field("Name", existing?.label ?: p.label)
        val url = field("Base URL (…/v1)", existing?.baseUrl ?: p.baseUrl)
        val keys = field(if (p.keyRequired) "API key(s), one per line" else "API key (optional)",
            existing?.apiKeys?.joinToString("\n").orEmpty(), multi = true, secret = true)
        val models = field("Model(s), comma separated. First is tried first.", existing?.models?.joinToString(", ") ?: p.models.joinToString(", "), multi = true)
        val vision = CheckBox(this).apply {
            text = "Model can read screenshots (vision)"; setTextColor(ink); textSize = 15f
            isChecked = existing?.vision ?: p.vision
            setPadding(dp(6), 0, 0, 0)
        }
        form.addView(fieldLabel("Name")); form.addView(label)
        form.addView(fieldLabel("Base URL")); form.addView(url)
        form.addView(fieldLabel("API keys")); form.addView(keys)
        form.addView(fieldLabel("Models")); form.addView(models)
        form.addView(vision, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (p.keyUrl.isNotBlank()) tools.addView(chip("Get a key") {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.keyUrl))) }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        form.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tools) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        tools.addView(chip("Load models") {
            val draft = draft(existing, p, label, url, keys, models, vision)
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { LlmClient().listModels(draft) } }
                result.onSuccess { ids ->
                    if (ids.isEmpty()) return@onSuccess toast("The server returned no models.")
                    val chosen = BooleanArray(ids.size) { ids[it] in ProviderConfig.split(models.text.toString()) }
                    AlertDialog.Builder(this@ProvidersActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Choose models (in order)")
                        .setMultiChoiceItems(ids.toTypedArray(), chosen) { _, i, on -> chosen[i] = on }
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            val current = ProviderConfig.split(models.text.toString()).filter { it in ids && chosen[ids.indexOf(it)] }
                            val added = ids.filterIndexed { i, id -> chosen[i] && id !in current }
                            models.setText((current + added).joinToString(", "))
                        }.setNegativeButton(android.R.string.cancel, null).show()
                }.onFailure { toast("Couldn't load models: " + (it.message ?: it.javaClass.simpleName)) }
            }
        })
        sheet(if (existing == null) "Add ${p.label}" else "Edit ${existing.label}", p.note.takeIf { existing == null }, form,
            listOf("Save" to {
                val config = draft(existing, p, label, url, keys, models, vision)
                when {
                    !config.baseUrl.startsWith("http") -> { toast("Enter a base URL starting with https://"); false }
                    config.models.isEmpty() -> { toast("Enter at least one model ID."); false }
                    p.keyRequired && config.apiKeys.isEmpty() -> { toast("Enter an API key."); false }
                    else -> { store.upsert(config); render(); test(config); true }
                }
            }))
    }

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
            if (isFinishing) return@launch
            val body = form()
            lines.ifEmpty { listOf("Nothing to test. Add a key and a model.") }.forEach { line ->
                val ok = line.endsWith(": works")
                body.addView(LinearLayout(this@ProvidersActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(fieldBg, 16)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    addView(text(line.substringBefore(": "), 14, ink, 500))
                    addView(text(if (line.contains(": ")) line.substringAfter(": ") else line, 13,
                        if (ok) 0xff7ee0a1.toInt() else amber).apply { setPadding(0, dp(3), 0, 0) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
            sheet("Test results", null, body, listOf("OK" to { true }), cancel = null)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
