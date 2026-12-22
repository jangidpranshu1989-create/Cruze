package inc.`fun`.cruze.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * Hands-free voice input for API mode, with no recognizer popup.
 *
 * 1. If a provider can transcribe (Groq or OpenAI Whisper, or Gemini audio), Cruze records
 *    the microphone itself, ends the turn when you stop talking, and sends the clip to that
 *    provider with your key. Each transcriber falls back to the next one on any error.
 * 2. Otherwise, or if every transcriber failed, Android's own speech service runs headless
 *    (on-device first when the phone has it).
 */
class VoiceInput(private val context: Context, private val store: ProviderStore,
                 private val level: (Float) -> Unit = {}) {

    sealed class Heard {
        data class Text(val text: String, val via: String) : Heard()
        data object Silence : Heard()
        data class Failed(val reason: String) : Heard()
    }

    /** One way to turn a recorded clip into text. */
    data class Transcriber(val name: String, val kind: Kind, val url: String, val key: String, val model: String) {
        enum class Kind { WHISPER, GEMINI_AUDIO }
    }

    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).build()

    suspend fun listen(): Heard {
        val transcribers = transcribers(store.load())
        if (transcribers.isNotEmpty()) {
            val clip = debugClip() ?: record()
            when (clip) {
                null -> Log.i("Cruze", "Voice: microphone unavailable, trying the phone's speech service")
                EMPTY -> return Heard.Silence
                else -> {
                    for (t in transcribers) {
                        try {
                            val text = withContext(Dispatchers.IO) { transcribe(t, clip) }.trim()
                            Log.i("Cruze", "Voice via ${t.name}: \"$text\"")
                            return if (text.isBlank() || isNoise(text)) Heard.Silence else Heard.Text(text, t.name)
                        } catch (e: CancellationException) { throw e
                        } catch (e: Exception) {
                            Log.i("Cruze", "Voice fallback: ${t.name} failed (${e.message})")
                        }
                    }
                }
            }
        }
        return systemRecognizer()
    }

    // ---- Recording -----------------------------------------------------------------------

    /** Returns WAV bytes, [EMPTY] when nobody spoke, or null when the microphone can't be used. */
    private suspend fun record(): ByteArray? = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return@withContext null
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return@withContext null
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME * 8))
        } catch (e: Exception) { return@withContext null }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@withContext null }
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return@withContext null
            val detector = Endpointer()
            val frame = ShortArray(FRAME)
            val pcm = ByteArrayOutputStream()
            val preRoll = ArrayDeque<ShortArray>()
            while (isActive) {
                val n = rec.read(frame, 0, FRAME)
                if (n <= 0) return@withContext null
                val chunk = frame.copyOf(n)
                val state = detector.feed(chunk)
                level(detector.lastLevel)
                if (!detector.started) {
                    preRoll.addLast(chunk); if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                } else {
                    while (preRoll.isNotEmpty()) pcm.writeShorts(preRoll.removeFirst())
                    pcm.writeShorts(chunk)
                }
                when (state) {
                    Endpointer.State.NO_SPEECH -> return@withContext EMPTY
                    Endpointer.State.DONE -> break
                    else -> {}
                }
            }
            level(0f)
            wav(pcm.toByteArray(), RATE)
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun ByteArrayOutputStream.writeShorts(s: ShortArray) {
        for (v in s) { write(v.toInt() and 0xff); write((v.toInt() shr 8) and 0xff) }
    }

    /** Energy-based turn detection: waits for speech, then stops after a short pause. */
    class Endpointer(private val frameMs: Int = FRAME * 1000 / RATE) {
        enum class State { WAITING, SPEAKING, DONE, NO_SPEECH }
        var started = false; private set
        var lastLevel = 0f; private set
        private var floor = -1.0
        private var elapsed = 0
        private var speech = 0
        private var quiet = 0

        fun feed(samples: ShortArray): State {
            var sum = 0.0
            for (s in samples) sum += s.toDouble() * s
            val rms = sqrt(sum / samples.size.coerceAtLeast(1))
            elapsed += frameMs
            if (floor < 0) floor = rms else if (!started) floor = floor * .95 + rms * .05
            val threshold = maxOf(floor * 2.6, MIN_RMS)
            lastLevel = (rms / 6000.0).toFloat().coerceIn(0f, 1f)
            val loud = rms > threshold
            if (!started) {
                speech = if (loud) speech + frameMs else 0
                if (speech >= START_MS) started = true
                else if (elapsed >= WAIT_MS) return State.NO_SPEECH
                return if (started) State.SPEAKING else State.WAITING
            }
            quiet = if (loud) 0 else quiet + frameMs
            return if (quiet >= END_SILENCE_MS || elapsed >= MAX_TURN_MS) State.DONE else State.SPEAKING
        }
    }

    // ---- Transcription -------------------------------------------------------------------

    private fun transcribe(t: Transcriber, wav: ByteArray): String {
        val request = when (t.kind) {
            Transcriber.Kind.WHISPER -> {
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("model", t.model)
                    .addFormDataPart("response_format", "json")
                    .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
                    .build()
                Request.Builder().url(t.url).header("Authorization", "Bearer " + t.key).post(body).build()
            }
            Transcriber.Kind.GEMINI_AUDIO -> {
                val content = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", GEMINI_PROMPT))
                    .put(JSONObject().put("type", "input_audio").put("input_audio",
                        JSONObject().put("data", Base64.encodeToString(wav, Base64.NO_WRAP)).put("format", "wav")))
                val json = JSONObject().put("model", t.model).put("temperature", 0)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                Request.Builder().url(t.url).header("Authorization", "Bearer " + t.key)
                    .post(json.toString().toRequestBody("application/json".toMediaType())).build()
            }
        }
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw LlmClient.classify(response.code, text,
                response.headers.associate { it.first.lowercase() to it.second }, Capabilities(false, false))
            val json = JSONObject(text)
            return when (t.kind) {
                Transcriber.Kind.WHISPER -> json.optString("text")
                Transcriber.Kind.GEMINI_AUDIO -> json.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty()
            }
        }
    }

    // ---- Android speech service, headless ------------------------------------------------

    private suspend fun systemRecognizer(): Heard = withContext(Dispatchers.Main) {
        val onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(context))
            return@withContext Heard.Failed("Voice needs a speech engine. Add a Groq, OpenAI or Gemini key, or install a speech service.")
        val first = recognizeOnce(onDevice)
        if (onDevice && first is Heard.Failed && SpeechRecognizer.isRecognitionAvailable(context)) recognizeOnce(false) else first
    }

    private suspend fun recognizeOnce(onDevice: Boolean): Heard {
        val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context)
        return try {
            withTimeoutOrNull<Heard>(WAIT_MS + MAX_TURN_MS + 4_000L) {
                suspendCancellableCoroutine<Heard> { cont ->
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onResults(results: Bundle) {
                            val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                            if (cont.isActive) cont.resume(if (text.isBlank()) Heard.Silence else Heard.Text(text, "phone speech"))
                        }
                        override fun onError(error: Int) {
                            Log.i("Cruze", "Phone speech error $error")
                            val heard = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Heard.Silence
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Heard.Failed("Allow microphone access for Cruze.")
                                else -> Heard.Failed("Speech recognition isn't available right now (error $error).")
                            }
                            if (cont.isActive) cont.resume(heard)
                        }
                        override fun onRmsChanged(rmsdB: Float) = level(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                    recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName))
                    cont.invokeOnCancellation { recognizer.cancel() }
                }
            } ?: Heard.Silence
        } finally {
            level(0f)
            recognizer.destroy()
        }
    }

    // ---- Debug hook ----------------------------------------------------------------------

    /** Debug builds can replay a WAV file instead of the microphone (the emulator has none). */
    private fun debugClip(): ByteArray? {
        val path = debugWav ?: return null
        if (debugWavOnce) debugWav = null
        return runCatching { File(path).readBytes() }.getOrNull()?.takeIf { it.size > 44 } ?: EMPTY
    }

    companion object {
        const val RATE = 16_000
        private const val FRAME = 480 // 30 ms
        private const val PRE_ROLL_FRAMES = 10
        private const val MIN_RMS = 350.0
        private const val START_MS = 120
        const val WAIT_MS = 8_000
        private const val END_SILENCE_MS = 650
        const val MAX_TURN_MS = 15_000
        private val EMPTY = ByteArray(0)
        private const val GEMINI_PROMPT = "Transcribe this voice command exactly as spoken, in the language spoken " +
            "(Hindi, English or Hinglish written in Latin letters). Reply with only the words. If there is no speech, reply with nothing."

        @Volatile var debugWav: String? = null
        @Volatile var debugWavOnce = true

        /** Whisper hallucinations on near-silent clips. */
        fun isNoise(text: String): Boolean {
            val t = text.trim().trimEnd('.', '!', '?').lowercase()
            return t.isEmpty() || t in setOf("you", "thank you", "thanks for watching", "bye", "uh", "um", "hmm", "[blank_audio]", "(silence)")
        }

        /** Providers that can turn speech into text, in the user's fallback order. */
        fun transcribers(providers: List<ProviderConfig>): List<Transcriber> = providers
            .filter { it.enabled && it.apiKeys.isNotEmpty() && it.baseUrl.startsWith("http") }
            .flatMap { p ->
                val base = p.baseUrl.trimEnd('/')
                when (p.preset) {
                    "groq" -> p.apiKeys.map { Transcriber("${p.label} Whisper", Transcriber.Kind.WHISPER,
                        "$base/audio/transcriptions", it, "whisper-large-v3-turbo") }
                    "openai" -> p.apiKeys.map { Transcriber("${p.label} transcribe", Transcriber.Kind.WHISPER,
                        "$base/audio/transcriptions", it, "gpt-4o-mini-transcribe") }
                    "gemini" -> p.apiKeys.flatMap { key -> p.models.take(1).map { m ->
                        Transcriber("${p.label} audio", Transcriber.Kind.GEMINI_AUDIO, "$base/chat/completions", key, m) } }
                    else -> emptyList()
                }
            }

        fun wav(pcm: ByteArray, rate: Int): ByteArray {
            val out = ByteArrayOutputStream(pcm.size + 44)
            fun int(v: Int) { for (i in 0..3) out.write((v shr (8 * i)) and 0xff) }
            fun short(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff) }
            out.write("RIFF".toByteArray()); int(36 + pcm.size); out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray()); int(16); short(1); short(1); int(rate); int(rate * 2); short(2); short(16)
            out.write("data".toByteArray()); int(pcm.size); out.write(pcm)
            return out.toByteArray()
        }
    }
}
