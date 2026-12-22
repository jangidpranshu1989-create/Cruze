package inc.`fun`.joyride.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.skydive.SkydiveWindows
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
    private var overlay: TextView? = null
    private var tts: TextToSpeech? = null
    private var router: FallbackRouter? = null
    private var watcher: ScreenWatcher? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stop("Stopped."); return START_NOT_STICKY }
        val task = intent?.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
        startForegroundSafely()
        if (task.isEmpty() || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        running.value = true
        StartWidget.refresh(this)
        job = scope.launch { run(task) }
        return START_NOT_STICKY
    }

    /** Adds the microphone type only when Live mic streaming is on and allowed; never fails the task over it. */
    private fun startForegroundSafely() {
        val store = ProviderStore(this)
        val wantMic = store.liveMode && store.liveMic &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        micForeground = false
        if (wantMic) try {
            startForeground(NOTIFICATION, notification("Starting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            micForeground = true
            return
        } catch (e: Exception) { Log.i("Joyride", "Microphone unavailable in background: ${e.javaClass.simpleName}") }
        startForeground(NOTIFICATION, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private suspend fun run(task: String) {
        val ax = SkydiveWindows.instance
        if (ax == null) return finish("Turn on Joyride controls in Accessibility settings first.", false)
        val store = ProviderStore(this)
        val routes = store.routes()
        val live = store.liveMode && store.liveAvailable && store.liveBlockedUntil < System.currentTimeMillis()
        if (routes.isEmpty() && !live) return finish("Add at least one AI provider with an API key first.", false)
        val speak = store.speakResults
        if (speak) tts = TextToSpeech(this) {}
        showOverlay(ax)
        val device = DeviceControl(ax) { hidden -> withContext(Dispatchers.Main) { overlay?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE } }
        val screen = ScreenWatcher(ax).also { it.start(); watcher = it }
        val started = System.currentTimeMillis()
        try {
            var since = SystemClock.uptimeMillis()
            ax.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            screen.awaitSettle(since)
            var history = emptyList<String>()
            if (live) {
                Log.i("Joyride", "Mode 2: Gemini Live")
                when (val outcome = LiveAgent(this, store, device, screen) { status(it, transient = true) }
                    .run(task, MAX_STEPS, started + MAX_MS)) {
                    is LiveAgent.Outcome.Finished -> return finish(outcome.message, outcome.success)
                    is LiveAgent.Outcome.Fallback -> {
                        history = outcome.history
                        if (routes.isEmpty()) return finish(outcome.reason + ". Add a Groq, NVIDIA or OpenRouter key for automatic fallback.", false)
                        Log.i("Joyride", "Fallback: Gemini Live → fast loop (${outcome.reason})")
                        status("Gemini Live: ${outcome.reason} → switching to fast mode", transient = true)
                    }
                }
            }
            fastLoop(task, store, routes, device, screen, history, started)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FallbackRouter.AllProvidersFailed) {
            finish(e.summary, false)
        } catch (e: DeviceControl.Blocked) {
            finish(e.message ?: "Paused.", false)
        } catch (e: Exception) {
            Log.w("Joyride", "Agent failed", e)
            finish("Something went wrong: " + e.javaClass.simpleName, false)
        } finally {
            screen.stop()
        }
    }

    /**
     * Mode 1: observe → one small JSON request → act → wait for the screen to settle.
     * Text-first: the compact node tree is sent; a 512 px screenshot only when the tree
     * is empty, after the agent got stuck, or when Always Vision is on.
     */
    private suspend fun fastLoop(task: String, store: ProviderStore, routes: List<Route>, device: DeviceControl,
                                 screen: ScreenWatcher, previous: List<String>, started: Long) {
        Log.i("Joyride", "Mode 1: fast loop over ${routes.size} route(s)")
        val r = FallbackRouter(routes, LlmClient(timeoutMs = REQUEST_TIMEOUT_MS), ProviderStore.health(this),
            events = { Log.i("Joyride", "Fallback: $it"); status(it, transient = true) })
        router = r
        val history = ArrayDeque(previous.takeLast(HISTORY))
        val alwaysVision = store.alwaysVision
        var note: String? = null
        var lastSignature = ""
        var repeats = 0
        var forceVision = false
        for (step in 1..MAX_STEPS) {
            if (System.currentTimeMillis() - started > MAX_MS) return finish("I ran out of time for this task.", false)
            val mode = when {
                alwaysVision || forceVision -> DeviceControl.Vision.ALWAYS
                routes.any { it.provider.vision } -> DeviceControl.Vision.AUTO
                else -> DeviceControl.Vision.NEVER
            }
            val t0 = SystemClock.uptimeMillis()
            val observation = withContext(Dispatchers.Default) { device.observe(mode) }
            val prompt = ChatPrompt(AgentProtocol.system(),
                AgentProtocol.userPrompt(task, observation, history.toList(), step, MAX_STEPS, note), observation.jpegBase64)
            note = null
            status("Thinking…")
            var decision: Decision? = null
            val t1 = SystemClock.uptimeMillis()
            val reply = withContext(Dispatchers.IO) {
                r.complete(prompt) { reply -> AgentProtocol.decide(reply, observation)?.also { decision = it } != null }
            }
            val t2 = SystemClock.uptimeMillis()
            val d = decision ?: AgentProtocol.decide(reply, observation) ?: continue
            Log.i("Joyride", "Step $step via ${reply.route?.name}: ${d.action.summary()} " +
                "(nodes=${observation.elements.size} image=${observation.jpegBase64 != null} observe=${t1 - t0}ms llm=${t2 - t1}ms)")
            if (d.action is AgentAction.Finish) return finish(d.action.message, d.action.success)
            status(d.thought.ifBlank { d.action.summary() })
            val signature = d.action.summary() + "@" + UiTreeParser.signature(observation.elements)
            repeats = if (signature == lastSignature) repeats + 1 else 0
            lastSignature = signature
            if (repeats >= 2) {
                note = "Your last actions repeated without changing the screen. Try a different approach."
                forceVision = true
            }
            if (repeats >= 5) return finish("I got stuck repeating the same step, so I stopped.", false)
            val since = SystemClock.uptimeMillis()
            val result = device.perform(d.action)
            // Continue the moment the screen is quiet for 250 ms instead of sleeping a fixed time.
            val changed = if (d.action is AgentAction.Wait) true else screen.awaitSettle(since)
            history.addLast("${d.action.summary()} → $result" + if (!changed) " (screen unchanged)" else "")
            while (history.size > HISTORY) history.removeFirst()
            if (changed) forceVision = false
        }
        finish("I reached the step limit before finishing.", false)
    }

    private fun status(text: String, transient: Boolean = false) {
        scope.launch {
            overlay?.text = text
            current.value = text
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification(text))
            MainActivity.update(text)
        }
    }

    private suspend fun finish(message: String, success: Boolean) {
        Log.i("Joyride", "Finished (success=$success): $message")
        withContext(NonCancellable + Dispatchers.Main) {
            lastResult.value = message
            MainActivity.update(message)
            overlay?.text = message
            tts?.let { if (message.length < 600) it.speak(message, TextToSpeech.QUEUE_FLUSH, null, "result") }
            delay(if (success) 2500 else 4000)
            cleanup()
        }
    }

    private fun stop(message: String) {
        router?.cancelled = true
        job?.cancel()
        lastResult.value = message
        MainActivity.update(message)
        cleanup()
    }

    private fun cleanup() {
        removeOverlay()
        running.value = false
        current.value = null
        StartWidget.refresh(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun showOverlay(ax: SkydiveWindows) {
        if (overlay != null) return
        val density = resources.displayMetrics.density
        val view = TextView(ax).apply {
            setTextColor(0xffffffff.toInt())
            textSize = 13f
            maxLines = 3
            typeface = Typeface.create(Typeface.DEFAULT, 500, false)
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            background = GradientDrawable().apply { cornerRadius = 40 * density; setColor(0xe0202024.toInt()) }
            text = "Joyride is working… tap to stop"
            setOnClickListener { stop("Stopped.") }
            contentDescription = "Joyride status. Double-tap to stop."
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (96 * density).toInt()
            width = (resources.displayMetrics.widthPixels * 0.8f).toInt().coerceAtMost((420 * density).toInt())
        }
        view.gravity = Gravity.CENTER
        try {
            ax.getSystemService(WindowManager::class.java)!!.addView(view, params)
            overlay = view
        } catch (e: Exception) { Log.w("Joyride", "Overlay unavailable", e) }
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        overlay = null
        runCatching { (view.context.getSystemService(WindowManager::class.java))!!.removeViewImmediate(view) }
    }

    override fun onDestroy() {
        router?.cancelled = true
        watcher?.stop()
        removeOverlay()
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
            .setContentTitle("Joyride is working")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        const val EXTRA_TASK = "task"
        const val ACTION_STOP = "inc.fun.joyride.agent.STOP"
        private const val CHANNEL = "agent"
        private const val NOTIFICATION = 7
        const val MAX_STEPS = 40
        private const val MAX_MS = 10 * 60_000L
        private const val REQUEST_TIMEOUT_MS = 25_000
        private const val HISTORY = 12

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

        fun stop(context: Context) {
            if (!running.value) return
            context.startService(Intent(context, AgentService::class.java).setAction(ACTION_STOP))
        }
    }
}
