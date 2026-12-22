package inc.`fun`.cruze.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import inc.`fun`.cruze.MainActivity
import inc.`fun`.cruze.R
import inc.`fun`.cruze.StartWidget
import inc.`fun`.cruze.skydive.SkydiveOverlays
import inc.`fun`.cruze.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Runs a task with the user's own API keys: observe → ask the model → act, until
 * the model calls finish. No ChatGPT subscription or MediaProjection needed.
 */
class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineName("Agent"))
    private var job: Job? = null
    private var joy: SkydiveOverlays? = null
    private var tts: TextToSpeech? = null
    private var router: FallbackRouter? = null
    private var watcher: ScreenWatcher? = null

    /** What one task ended with. */
    private data class Done(val message: String, val success: Boolean)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stop("Stopped."); return START_NOT_STICKY }
        val voice = intent?.getBooleanExtra(EXTRA_VOICE, false) == true
        val task = intent?.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
        @Suppress("DEPRECATION")
        val projection = intent?.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        startForegroundSafely(voice, projection != null)
        if (projection != null && job?.isActive != true) ScreenStream.start(this, projection)
        if ((task.isEmpty() && !voice) || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        running.value = true
        StartWidget.refresh(this)
        job = scope.launch { if (voice) voiceSession() else run(task) }
        return START_NOT_STICKY
    }

    /** Adds the microphone type for voice sessions and Live mic; never fails the task over it. */
    private fun startForegroundSafely(voice: Boolean, recording: Boolean = false) {
        val store = ProviderStore(this)
        val wantMic = (voice || (store.liveMode && store.liveMic)) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        micForeground = false
        // Screen recording, like the original Joyride: the projection needs its own service type.
        val screen = if (recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        if (wantMic) try {
            startForeground(NOTIFICATION, notification(if (voice) "Listening…" else "Starting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or screen)
            micForeground = true
            return
        } catch (e: Exception) { Log.i("Cruze", "Microphone unavailable in background: ${e.javaClass.simpleName}") }
        if (screen != 0) try {
            startForeground(NOTIFICATION, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or screen)
            return
        } catch (e: Exception) { Log.i("Cruze", "Microphone unavailable in background: ${e.javaClass.simpleName}") }
        startForeground(NOTIFICATION, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    /** Everything a session needs once: accessibility, the Joy overlays, device control, screen watcher. */
    private class Rig(val ax: SkydiveWindows, val store: ProviderStore, val device: DeviceControl, val screen: ScreenWatcher)

    private suspend fun rig(voice: Boolean): Rig? {
        val ax = SkydiveWindows.instance ?: return null
        val store = ProviderStore(this)
        val overlays = try { SkydiveOverlays(ax, ANNOUNCE_MS).also { joy = it } }
            catch (e: Exception) { Log.w("Cruze", "Overlay unavailable", e); null }
        val device = DeviceControl(ax,
            hideOverlay = { hidden -> withContext(Dispatchers.Main) { joy?.hidden(hidden) } },
            pointer = { x, y, press, travel -> withContext(Dispatchers.Main) { joy?.point(x, y, press, travel) } })
        val screen = ScreenWatcher(ax).also { it.start(); watcher = it }
        val since = SystemClock.uptimeMillis()
        ax.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        screen.awaitSettle(since)
        overlays?.targetChanged(true)
        // No greeting bubble or banners on screen: only the touch cursor is ever drawn.
        overlays?.connected(false)
        return Rig(ax, store, device, screen)
    }

    /** A typed or widget task: run it once, speak the result, end. */
    private suspend fun run(task: String) {
        val rig = rig(voice = false) ?: return finish("Turn on Cruze controls in Accessibility settings first.", false)
        if (rig.store.speakResults) tts = newTts()
        try {
            val done = execute(task, rig, emptyList())
            finish(done.message, done.success)
        } finally { rig.screen.stop() }
    }

    /**
     * The hands-free loop, like the original Joyride: Joy greets you, listens without any popup,
     * does the task while you watch the cursor, says what happened, then listens again.
     * Ends on Stop, "stop"/"bas", two quiet turns in a row, or after ten minutes.
     */
    private suspend fun voiceSession() {
        val rig = rig(voice = true) ?: return finish("Turn on Cruze controls in Accessibility settings first.", false)
        val voice = VoiceInput(this, rig.store)
        val started = System.currentTimeMillis()
        tts = newTts()
        var quiet = 0
        var ending = "Cruze session ended"
        try {
            delay(300)
            while (currentCoroutineContext().isActive && System.currentTimeMillis() - started < MAX_MS) {
                status("Listening…")
                val heard = voice.listen()
                Log.i("Cruze", "Voice turn: $heard")
                when (heard) {
                    is VoiceInput.Heard.Silence -> {
                        quiet++
                        if (quiet >= QUIET_TURNS) { ending = "Cruze is resting. Tap Start to talk again."; break }
                        if (quiet == 1) say("I'm listening.")
                    }
                    is VoiceInput.Heard.Failed -> {
                        ending = heard.reason
                        say(heard.reason); break
                    }
                    is VoiceInput.Heard.Text -> {
                        quiet = 0
                        val words = heard.text.trim()
                        Log.i("Cruze", "Heard (${heard.via}): $words")
                        if (isGoodbye(words)) { say("Okay, see you."); break }
                        val done = execute(words, rig, emptyList())
                        Log.i("Cruze", "Task done (success=${done.success}): ${done.message}")
                        lastResult.value = done.message
                        MainActivity.update(done.message)
                        say(done.message)
                    }
                }
            }
            if (System.currentTimeMillis() - started >= MAX_MS) ending = "Session time limit reached"
        } finally {
            rig.screen.stop()
        }
        current.value = null
        MainActivity.update(ending)
        endSession(ending)
    }

    private fun isGoodbye(text: String): Boolean {
        val t = text.lowercase().trim().trimEnd('.', '!', '?')
        return t in setOf("stop", "bye", "goodbye", "that's all", "thats all", "bas", "bas karo", "ruk jao", "band karo", "khatam", "exit", "quit", "nothing")
    }

    /** One task: Gemini Live first when on, otherwise or on any Live failure the fast JSON loop. */
    private suspend fun execute(task: String, rig: Rig, previous: List<String>): Done {
        val store = rig.store
        val routes = store.routes()
        val live = store.liveMode && store.liveAvailable && store.liveBlockedUntil < System.currentTimeMillis()
        if (routes.isEmpty() && !live) return Done("Add at least one AI provider with an API key first.", false)
        val started = System.currentTimeMillis()
        return try {
            var history = previous
            if (live) {
                Log.i("Cruze", "Mode 2: Gemini Live")
                when (val outcome = LiveAgent(this, store, rig.device, rig.screen) { status(it, transient = true) }
                    .run(task, MAX_STEPS, started + TASK_MS)) {
                    is LiveAgent.Outcome.Finished -> return Done(outcome.message, outcome.success)
                    is LiveAgent.Outcome.Fallback -> {
                        history = outcome.history
                        if (routes.isEmpty()) return Done(outcome.reason + ". Add a Groq, NVIDIA or OpenRouter key for automatic fallback.", false)
                        Log.i("Cruze", "Fallback: Gemini Live → fast loop (${outcome.reason})")
                        status("Gemini Live: ${outcome.reason} → switching to fast mode", transient = true)
                    }
                }
            }
            fastLoop(task, store, routes, rig.device, rig.screen, history, started)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FallbackRouter.AllProvidersFailed) {
            Done(e.summary, false)
        } catch (e: DeviceControl.Blocked) {
            Done(e.message ?: "Paused.", false)
        } catch (e: Exception) {
            Log.w("Cruze", "Agent failed", e)
            Done("Something went wrong: " + e.javaClass.simpleName, false)
        }
    }

    private suspend fun newTts(): TextToSpeech? = withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine { cont ->
            var engine: TextToSpeech? = null
            engine = TextToSpeech(this@AgentService) { code ->
                if (cont.isActive) cont.resume(if (code == TextToSpeech.SUCCESS) engine else null) {}
            }
        }
    }

    /** Speaks and waits until done, so Cruze never listens to itself. */
    private suspend fun say(text: String) {
        val engine = tts ?: return
        if (text.isBlank() || text.length > 600) return
        val id = "u" + SystemClock.uptimeMillis()
        withTimeoutOrNull(4_000L + text.length * 90L) {
            suspendCancellableCoroutine { cont ->
                engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) {} }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) {} }
                })
                if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS && cont.isActive) cont.resume(Unit) {}
                cont.invokeOnCancellation { engine.stop() }
            }
        }
        delay(250)
    }

    /**
     * Mode 1: observe → one small JSON request → act → wait for the screen to settle.
     * Text-first: the compact node tree is sent; a 512 px screenshot only when the tree
     * is empty, after the agent got stuck, or when Always Vision is on.
     */
    private suspend fun fastLoop(task: String, store: ProviderStore, routes: List<Route>, device: DeviceControl,
                                 screen: ScreenWatcher, previous: List<String>, started: Long): Done {
        Log.i("Cruze", "Mode 1: fast loop over ${routes.size} route(s)")
        val r = FallbackRouter(routes, LlmClient(timeoutMs = REQUEST_TIMEOUT_MS), ProviderStore.health(this),
            events = { Log.i("Cruze", "Fallback: $it"); status(it, transient = true) }, hedgeMs = HEDGE_MS)
        router = r
        val history = ArrayDeque(previous.takeLast(HISTORY))
        val alwaysVision = store.alwaysVision
        var note: String? = null
        var lastSignature = ""
        var repeats = 0
        var forceVision = false
        for (step in 1..MAX_STEPS) {
            if (System.currentTimeMillis() - started > TASK_MS) return Done("I ran out of time for this task.", false)
            val mode = when {
                alwaysVision || forceVision -> DeviceControl.Vision.ALWAYS
                routes.any { it.provider.vision } -> DeviceControl.Vision.AUTO
                else -> DeviceControl.Vision.NEVER
            }
            val t0 = SystemClock.uptimeMillis()
            val observation = withContext(Dispatchers.Default) { device.observe(mode) }
            val prompt = ChatPrompt(AgentProtocol.system(),
                AgentProtocol.userPrompt(task, observation, history.toList(), step, MAX_STEPS, note), observation.jpegBase64,
                imageMime = observation.imageMime, maxTokens = MAX_REPLY_TOKENS)
            note = null
            status("Thinking…")
            var plan: Plan? = null
            val t1 = SystemClock.uptimeMillis()
            val reply = withContext(Dispatchers.IO) {
                r.complete(prompt) { reply -> AgentProtocol.plan(reply, observation)?.also { plan = it } != null }
            }
            val t2 = SystemClock.uptimeMillis()
            val p = plan ?: AgentProtocol.plan(reply, observation) ?: continue
            Log.i("Cruze", "Step $step via ${reply.route?.name}: ${p.first.summary()} +${p.rest.size} planned " +
                "(nodes=${observation.elements.size} image=${observation.jpegBase64 != null} observe=${t1 - t0}ms llm=${t2 - t1}ms)")
            if (p.first is AgentAction.Finish) return Done(p.first.message, p.first.success)
            val signature = p.first.summary() + "@" + UiTreeParser.signature(observation.elements)
            repeats = if (signature == lastSignature) repeats + 1 else 0
            lastSignature = signature
            if (repeats >= 2) {
                note = "Your last actions repeated without changing the screen. Try a different approach."
                forceVision = true
            }
            if (repeats >= 5) return Done("I got stuck repeating the same step, so I stopped.", false)
            // Speculative execution: run the planned steps back to back, re-reading only the
            // node tree (no model call) to find each target. Anything unexpected → re-plan.
            var action: AgentAction = p.first
            var index = 0
            while (true) {
                status(action.summary())
                val since = SystemClock.uptimeMillis()
                val result = device.perform(action)
                val changed = if (action is AgentAction.Wait) true else screen.awaitSettle(since)
                history.addLast("${action.summary()} → $result" + if (!changed) " (screen unchanged)" else "")
                while (history.size > HISTORY) history.removeFirst()
                if (changed) forceVision = false
                Log.i("Cruze", "Acted ${action.summary()} in ${SystemClock.uptimeMillis() - since}ms")
                if (index >= p.rest.size || result.startsWith("refused") || result.startsWith("no ")) break
                val next = p.rest[index++]
                var resolved: AgentAction? = null
                // The next screen may still be loading (an app launch, a transition). Give it
                // two short settles before deciding the plan went off track.
                for (look in 0..2) {
                    if (look > 0) screen.awaitSettle(SystemClock.uptimeMillis(), firstEventMs = 500, maxMs = 1500)
                    val fresh = withContext(Dispatchers.Default) { device.observe(DeviceControl.Vision.NEVER) }
                    resolved = AgentProtocol.resolve(next, fresh)
                    if (resolved != null) break
                }
                if (resolved == null) {
                    note = "Planned step \"" + next.optString("action") + " " + next.optString("label") +
                        "\" didn't match this screen. Look again."
                    Log.i("Cruze", "Plan stopped at step ${index + 1}: target not on screen")
                    break
                }
                if (resolved is AgentAction.Finish) return Done(resolved.message, resolved.success)
                action = resolved
            }
        }
        return Done("I reached the step limit before finishing.", false)
    }

    private fun status(text: String, transient: Boolean = false) {
        scope.launch {
            current.value = text
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification(text))
            MainActivity.update(text)
            // Nothing is ever drawn over the user's screen except the touch cursor.
        }
    }

    private suspend fun finish(message: String, success: Boolean) {
        Log.i("Cruze", "Finished (success=$success): $message")
        withContext(NonCancellable + Dispatchers.Main) {
            lastResult.value = message
            MainActivity.update(message)
            say(message)
            delay(if (success) 1500 else 3000)
            endSession(message.take(60))
        }
    }

    private suspend fun endSession(message: String) = withContext(NonCancellable + Dispatchers.Main) {
        Log.i("Cruze", "Session ended: $message")
        val overlays = joy
        joy = null
        if (overlays != null) runCatching { overlays.close() }
        cleanup()
    }

    private fun stop(message: String) {
        router?.cancelled = true
        job?.cancel()
        tts?.stop()
        lastResult.value = message
        MainActivity.update(message)
        val overlays = joy
        joy = null
        if (overlays != null) runCatching { overlays.close() }
        cleanup()
    }

    private fun cleanup() {
        ScreenStream.current?.close()
        running.value = false
        current.value = null
        StartWidget.refresh(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ScreenStream.current?.close()
        router?.cancelled = true
        watcher?.stop()
        joy?.let { runCatching { it.close() } }
        joy = null
        tts?.let { t -> scope.launch(NonCancellable) { delay(8000); t.shutdown() } }
        running.value = false
        job?.cancel()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)!!
        if (manager.getNotificationChannel(CHANNEL) == null)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Tasks", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("Cruze is working")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        const val EXTRA_TASK = "task"
        const val EXTRA_VOICE = "voice"
        const val EXTRA_PROJECTION = "projection"
        const val ACTION_STOP = "inc.fun.cruze.agent.STOP"
        private const val CHANNEL = "agent"
        private const val NOTIFICATION = 7
        const val MAX_STEPS = 40
        private const val MAX_MS = 10 * 60_000L
        private const val TASK_MS = 5 * 60_000L
        private const val ANNOUNCE_MS = 6_500L
        private const val QUIET_TURNS = 2
        private const val REQUEST_TIMEOUT_MS = 25_000
        private const val HISTORY = 12
        /** A four-step JSON plan fits easily; the cap stops slow rambling replies. */
        private const val MAX_REPLY_TOKENS = 320
        /** Ask a second provider in parallel if the first hasn't answered by then. */
        private const val HEDGE_MS = 1_200L

        /** True when this task's foreground service may record audio (Live mic). */
        @Volatile var micForeground = false
        val running = MutableStateFlow(false)
        val current = MutableStateFlow<String?>(null)
        val lastResult = MutableStateFlow<String?>(null)
        val isRunning get() = running.value
        val session: StateFlow<Boolean> get() = running

        fun start(context: Context, task: String) {
            context.startForegroundService(Intent(context, AgentService::class.java).putExtra(EXTRA_TASK, task))
        }

        /** Hands-free session: listen, act, speak, repeat. */
        fun startVoice(context: Context, projection: Intent? = null) {
            context.startForegroundService(Intent(context, AgentService::class.java).putExtra(EXTRA_VOICE, true)
                .apply { if (projection != null) putExtra(EXTRA_PROJECTION, projection) })
        }

        fun stop(context: Context) {
            if (!running.value) return
            context.startService(Intent(context, AgentService::class.java).setAction(ACTION_STOP))
        }
    }
}
