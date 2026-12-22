package inc.`fun`.cruze.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Mode 2: runs a task over one Gemini Live WebSocket session. Screen frames are
 * streamed at up to [MAX_FPS] whenever the screen changes, UI actions are exposed
 * as function-calling tools, and the model drives the phone in real time.
 *
 * Any quota, rate-limit, auth or connection problem ends the session with
 * [Outcome.Fallback] so the caller continues the same task in the fast loop.
 */
class LiveAgent(
    private val context: Context,
    private val store: ProviderStore,
    private val device: DeviceControl,
    private val watcher: ScreenWatcher,
    private val status: (String) -> Unit,
) {
    sealed class Outcome {
        data class Finished(val message: String, val success: Boolean) : Outcome()
        data class Fallback(val reason: String, val failure: LlmFailure?, val history: List<String>) : Outcome()
    }

    private val history = mutableListOf<String>()
    private val deviceLock = Mutex()

    suspend fun run(task: String, maxSteps: Int, deadline: Long): Outcome {
        val keys = store.geminiProviders().flatMap { p -> p.apiKeys.map { p to it } }
        if (keys.isEmpty()) return Outcome.Fallback("No Gemini key for Live mode", null, history)
        var last: LlmFailure? = null
        for ((provider, key) in keys) {
            val outcome = session(provider, key, task, maxSteps, deadline)
            if (outcome is Outcome.Finished) return outcome
            outcome as Outcome.Fallback
            last = outcome.failure
            // Another key only helps for per-key problems, and only before anything was done on the phone.
            val perKey = last?.kind in setOf(FailureKind.AUTH, FailureKind.QUOTA, FailureKind.RATE_LIMIT)
            if (!perKey || history.isNotEmpty()) return outcome
            if (keys.size > 1) status("Gemini Live key ${Route.fingerprint(key).take(4)} limited, trying next key")
        }
        return Outcome.Fallback(last?.message ?: "Gemini Live unavailable", last, history)
    }

    private suspend fun session(provider: ProviderConfig, key: String, task: String, maxSteps: Int, deadline: Long): Outcome = coroutineScope {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val closed = CompletableDeferred<LlmFailure>()
        val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(10, TimeUnit.SECONDS).build()
        val url = GeminiLive.endpoint(provider.baseUrl, key)
        val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { incoming.trySend(text) }
            // The Live API often sends JSON in binary frames.
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { incoming.trySend(bytes.utf8()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i("Cruze", "Live closing $code $reason")
                closed.complete(GeminiLive.classify(code, reason)); webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(GeminiLive.classify(code, reason)) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = runCatching { response?.body?.string() }.getOrNull().orEmpty()
                Log.i("Cruze", "Live failure ${response?.code} ${t.javaClass.simpleName} ${body.take(200)}")
                closed.complete(GeminiLive.classify(response?.code ?: 1006, body.ifBlank { t.message ?: "" }))
            }
        })
        val mic = if (store.liveMic && micAllowed()) Mic(ws) else null
        val speaker = if (mic != null) Speaker() else null
        val jobs = mutableListOf<Job>()
        fun send(json: JSONObject) = ws.send(json.toString())

        suspend fun next(timeoutMs: Long): GeminiLive.Event? = withTimeoutOrNull(timeoutMs) { select2(incoming, closed) }

        fun fallback(reason: String, failure: LlmFailure?): Outcome {
            if (failure != null && failure.kind in setOf(FailureKind.QUOTA, FailureKind.RATE_LIMIT)) {
                val cool = if (failure.kind == FailureKind.QUOTA) 3_600_000L else 60_000L
                store.liveBlockedUntil = System.currentTimeMillis() + cool
            }
            return Outcome.Fallback(reason, failure, history.toList())
        }

        try {
            status("Connecting to Gemini Live…")
            send(GeminiLive.setup(store.liveModel, withAudioReply = mic != null))
            // Wait for setupComplete. Errors before it mean the key, model or quota is the problem.
            while (true) {
                when (val e = next(15_000)) {
                    null -> return@coroutineScope fallback("Gemini Live didn't answer", LlmFailure(FailureKind.NETWORK, detail = "setup timeout"))
                    is GeminiLive.Event.SetupComplete -> break
                    is GeminiLive.Event.Error -> return@coroutineScope fallback(e.failure.message ?: "Live error", e.failure)
                    else -> Unit
                }
            }
            Log.i("Cruze", "Live session ready on ${store.liveModel}")
            status("Gemini Live connected")
            var obs = deviceLock.withLock { device.observe(DeviceControl.Vision.ALWAYS, jpeg = true) }
            obs.jpegBase64?.let { send(GeminiLive.frame(it)) }
            send(GeminiLive.text(GeminiLive.taskPrompt(task, obs, history)))
            var lastFrame = SystemClock.uptimeMillis()
            // Frame streamer: on screen change, at most MAX_FPS, plus a keep-alive frame so the
            // server's 120 s inactivity timeout never fires during long waits.
            jobs += launch(Dispatchers.Default) {
                var sentAt = watcher.lastEventAt
                while (isActive) {
                    delay(1000L / MAX_FPS)
                    val changed = watcher.lastEventAt > sentAt
                    val idle = SystemClock.uptimeMillis() - lastFrame > KEEPALIVE_MS
                    if (!changed && !idle) continue
                    sentAt = watcher.lastEventAt
                    val o = runCatching { deviceLock.withLock { device.observe(DeviceControl.Vision.ALWAYS, jpeg = true) } }.getOrNull() ?: continue
                    o.jpegBase64?.let { send(GeminiLive.frame(it)); lastFrame = SystemClock.uptimeMillis() }
                }
            }
            mic?.let { m -> jobs += launch(Dispatchers.IO) { m.stream(this) } }
            var steps = 0
            var idleTurns = 0
            var actedThisTurn = false
            val transcript = StringBuilder()
            while (true) {
                if (System.currentTimeMillis() > deadline) return@coroutineScope Outcome.Finished("I ran out of time for this task.", false)
                when (val e = next(STALL_MS)) {
                    null -> return@coroutineScope fallback("Gemini Live stalled", LlmFailure(FailureKind.SERVER, detail = "no reply"))
                    is GeminiLive.Event.Error -> return@coroutineScope fallback(e.failure.message ?: "Live closed", e.failure)
                    is GeminiLive.Event.GoAway -> return@coroutineScope fallback("Gemini Live session ending", null)
                    is GeminiLive.Event.ToolCall -> {
                        actedThisTurn = true; idleTurns = 0
                        val responses = mutableListOf<Triple<String, String, JSONObject>>()
                        for (call in e.calls) {
                            if (call.name == "done") {
                                val msg = call.args.optString("text").ifBlank { transcript.toString().trim().ifBlank { "Done." } }
                                return@coroutineScope Outcome.Finished(msg, call.args.optBoolean("success", true))
                            }
                            if (++steps > maxSteps) return@coroutineScope Outcome.Finished("I reached the step limit before finishing.", false)
                            val decision = AgentProtocol.decide(LlmReply(call.name, call.args, null), obs)
                            val result = if (decision == null) "error: invalid arguments for ${call.name}" else {
                                status(call.args.optString("thought").ifBlank { decision.action.summary() })
                                Log.i("Cruze", "Live step $steps: ${decision.action.summary()}")
                                val since = SystemClock.uptimeMillis()
                                val r = deviceLock.withLock { device.perform(decision.action) }
                                watcher.awaitSettle(since)
                                history += "${decision.action.summary()} → $r"
                                r
                            }
                            obs = deviceLock.withLock { device.observe(DeviceControl.Vision.NEVER) }
                            responses += Triple(call.id, call.name, JSONObject().put("result", result)
                                .put("app", obs.appLabel).put("screen", obs.tree))
                        }
                        if (responses.isNotEmpty()) send(GeminiLive.toolResponse(responses))
                    }
                    is GeminiLive.Event.Content -> {
                        e.transcript?.let { transcript.append(it) }
                        if (e.interrupted) speaker?.flush()
                        e.audioBase64.forEach { speaker?.play(it) }
                        if (e.turnComplete) {
                            if (!actedThisTurn) {
                                // The model spoke instead of acting. Nudge it; a spoken answer to a question ends the task.
                                if (++idleTurns >= MAX_IDLE_TURNS) return@coroutineScope Outcome.Finished(
                                    transcript.toString().trim().ifBlank { "Done." }, true)
                                obs = deviceLock.withLock { device.observe(DeviceControl.Vision.NEVER) }
                                send(GeminiLive.text("Screen now (${obs.appLabel}):\n${obs.tree}\nContinue the task by calling a function. Call done when finished."))
                            } else transcript.setLength(0)
                            actedThisTurn = false
                        }
                    }
                    else -> Unit
                }
            }
            @Suppress("UNREACHABLE_CODE") Outcome.Finished("Done.", true)
        } finally {
            jobs.forEach { it.cancel() }
            mic?.release(); speaker?.release()
            ws.close(1000, null)
            client.dispatcher.executorService.shutdown()
        }
    }

    /** Waits for the next server message, or turns a close into an error event. */
    private suspend fun select2(incoming: Channel<String>, closed: CompletableDeferred<LlmFailure>): GeminiLive.Event {
        // Drain buffered messages first so an error sent just before the close is not lost.
        incoming.tryReceive().getOrNull()?.let { return GeminiLive.parse(it) }
        if (closed.isCompleted) return GeminiLive.Event.Error(closed.await())
        val msg = kotlinx.coroutines.selects.select<String?> {
            incoming.onReceive { it }
            closed.onAwait { null }
        } ?: return GeminiLive.Event.Error(closed.await())
        return GeminiLive.parse(msg)
    }

    private fun micAllowed() = AgentService.micForeground &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 16 kHz mono PCM16 from the microphone, sent as realtimeInput.audio in 100 ms chunks. */
    private inner class Mic(private val ws: WebSocket) {
        private var record: AudioRecord? = null

        @android.annotation.SuppressLint("MissingPermission")
        suspend fun stream(scope: CoroutineScope) {
            val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = runCatching { AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400)) }.getOrNull() ?: return
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return }
            record = r
            r.startRecording()
            val buf = ByteArray(3200)
            while (scope.isActive) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) ws.send(GeminiLive.audio(Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)).toString())
                else delay(20)
            }
        }

        fun release() { record?.let { runCatching { it.stop() }; it.release() }; record = null }
    }

    /** Plays Gemini's 24 kHz PCM voice replies while the mic conversation is on. */
    private class Speaker {
        private val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24_000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(48_000).build().also { it.play() }

        fun play(base64: String) { val pcm = Base64.decode(base64, Base64.NO_WRAP); track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING) }
        fun flush() { runCatching { track.pause(); track.flush(); track.play() } }
        fun release() { runCatching { track.stop() }; track.release() }
    }

    companion object {
        const val MAX_FPS = 2
        private const val KEEPALIVE_MS = 30_000L
        private const val STALL_MS = 60_000L
        private const val MAX_IDLE_TURNS = 3
    }
}
