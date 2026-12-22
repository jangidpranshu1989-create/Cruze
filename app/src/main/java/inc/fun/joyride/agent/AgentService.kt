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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stop("Stopped."); return START_NOT_STICKY }
        val task = intent?.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
        startForeground(NOTIFICATION, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (task.isEmpty() || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        running.value = true
        StartWidget.refresh(this)
        job = scope.launch { run(task) }
        return START_NOT_STICKY
    }

    private suspend fun run(task: String) {
        val ax = SkydiveWindows.instance
        if (ax == null) return finish("Turn on Joyride controls in Accessibility settings first.", false)
        val store = ProviderStore(this)
        val routes = store.routes()
        if (routes.isEmpty()) return finish("Add at least one AI provider with an API key first.", false)
        val speak = store.speakResults
        if (speak) tts = TextToSpeech(this) {}
        showOverlay(ax)
        val r = FallbackRouter(routes, LlmClient(), ProviderStore.health(this), events = { Log.i("Joyride", "Fallback: $it"); status(it, transient = true) })
        router = r
        val device = DeviceControl(ax) { hidden -> withContext(Dispatchers.Main) { overlay?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE } }
        val history = ArrayDeque<String>()
        var note: String? = null
        var lastSignature = ""
        var repeats = 0
        val started = System.currentTimeMillis()
        try {
            ax.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            delay(700)
            for (step in 1..MAX_STEPS) {
                if (System.currentTimeMillis() - started > MAX_MS) return finish("I ran out of time for this task.", false)
                status("Looking at the screen…")
                val wantImage = routes.any { it.provider.vision }
                val observation = withContext(Dispatchers.Default) { device.observe(wantImage) }
                val prompt = ChatPrompt(AgentProtocol.system(),
                    AgentProtocol.userPrompt(task, observation, history.toList(), step, MAX_STEPS, note),
                    observation.jpegBase64, AgentProtocol.tools)
                note = null
                status("Thinking…")
                var decision: Decision? = null
                val reply = withContext(Dispatchers.IO) {
                    r.complete(prompt) { reply -> AgentProtocol.decide(reply, observation)?.also { decision = it } != null }
                }
                val d = decision ?: AgentProtocol.decide(reply, observation) ?: continue
                Log.i("Joyride", "Step $step via ${reply.route?.name}: ${d.action.summary()}")
                if (d.action is AgentAction.Finish) return finish(d.action.message, d.action.success)
                status(d.thought.ifBlank { d.action.summary() })
                val signature = d.action.summary() + "@" + observation.elements.hashCode()
                repeats = if (signature == lastSignature) repeats + 1 else 0
                lastSignature = signature
                if (repeats >= 2) note = "Your last actions repeated without changing the screen. Try a different approach."
                if (repeats >= 5) return finish("I got stuck repeating the same step, so I stopped.", false)
                val result = device.perform(d.action)
                history.addLast("${d.action.summary()} → $result")
                while (history.size > HISTORY) history.removeFirst()
                delay(SETTLE_MS)
            }
            finish("I reached the step limit before finishing.", false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FallbackRouter.AllProvidersFailed) {
            finish(e.summary, false)
        } catch (e: DeviceControl.Blocked) {
            finish(e.message ?: "Paused.", false)
        } catch (e: Exception) {
            Log.w("Joyride", "Agent failed", e)
            finish("Something went wrong: " + e.javaClass.simpleName, false)
        }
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
        private const val SETTLE_MS = 800L
        private const val HISTORY = 12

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
