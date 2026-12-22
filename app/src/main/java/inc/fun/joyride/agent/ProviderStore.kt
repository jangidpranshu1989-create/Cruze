package inc.`fun`.joyride.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Provider list in priority order. The whole list, including API keys, is
 * encrypted with an AES-GCM key that never leaves the Android Keystore.
 * Backups are disabled for the app, so keys stay on this device.
 */
class ProviderStore(context: Context) {
    private val app = context.applicationContext
    private val prefs: SharedPreferences = app.getSharedPreferences("providers", Context.MODE_PRIVATE)

    fun load(): List<ProviderConfig> {
        val data = prefs.getString("list", null) ?: return emptyList()
        return try {
            val array = JSONArray(decrypt(data))
            (0 until array.length()).map { ProviderConfig.fromJson(array.getJSONObject(it)) }
        } catch (e: Exception) {
            Log.w("Joyride", "Provider list unreadable", e)
            emptyList()
        }
    }

    fun save(list: List<ProviderConfig>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        prefs.edit().putString("list", encrypt(array.toString())).apply()
        changed?.invoke()
    }

    fun upsert(config: ProviderConfig) {
        val list = load().toMutableList()
        val index = list.indexOfFirst { it.id == config.id }
        if (index >= 0) {
            // Edited keys/models get a fresh start.
            health(app).forget(list[index])
            list[index] = config
        } else list.add(config)
        save(list)
    }

    fun remove(id: String) {
        val list = load()
        list.firstOrNull { it.id == id }?.let { health(app).forget(it) }
        save(list.filterNot { it.id == id })
    }

    fun move(id: String, delta: Int) {
        val list = load().toMutableList()
        val i = list.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in list.indices) return
        list.add(j, list.removeAt(i))
        save(list)
    }

    fun routes(): List<Route> = load().flatMap { it.routes() }
    val configured get() = routes().isNotEmpty()

    var speakResults: Boolean
        get() = prefs.getBoolean("speak", true)
        set(value) { prefs.edit().putBoolean("speak", value).apply() }

    /** Attach a screenshot on every step, not only when the node tree is empty. */
    var alwaysVision: Boolean
        get() = prefs.getBoolean("alwaysVision", false)
        set(value) { prefs.edit().putBoolean("alwaysVision", value).apply() }

    /** Mode 2: run tasks over the Gemini Live WebSocket when a Gemini key is set. */
    var liveMode: Boolean
        get() = prefs.getBoolean("liveMode", false)
        set(value) { prefs.edit().putBoolean("liveMode", value).apply() }

    /** Stream the microphone to Gemini Live so the user can talk while it works. */
    var liveMic: Boolean
        get() = prefs.getBoolean("liveMic", false)
        set(value) { prefs.edit().putBoolean("liveMic", value).apply() }

    var liveModel: String
        get() = prefs.getString("liveModel", null)?.ifBlank { null } ?: GeminiLive.DEFAULT_MODEL
        set(value) { prefs.edit().putString("liveModel", value.trim()).apply() }

    /** After a Live quota or rate limit, tasks go straight to the fast loop until this time. */
    var liveBlockedUntil: Long
        get() = prefs.getLong("liveBlockedUntil", 0)
        set(value) { prefs.edit().putLong("liveBlockedUntil", value).apply() }

    /** Enabled Gemini providers with a key, in priority order. Live mode needs one. */
    fun geminiProviders(): List<ProviderConfig> = load().filter { it.enabled && it.preset == "gemini" && it.apiKeys.isNotEmpty() }
    val liveAvailable get() = geminiProviders().isNotEmpty()

    var engine: String
        get() = prefs.getString("engine", "api") ?: "api"
        set(value) { prefs.edit().putString("engine", value).apply() }

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(data: String): String {
        val bytes = Base64.decode(data, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOf(12)))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }

    /** Cooldowns survive restarts, so a provider that ran out of daily quota isn't retried every session. */
    class PersistentHealth(context: Context) : FallbackRouter.HealthStore.Memory() {
        private val prefs = context.applicationContext.getSharedPreferences("provider_health", Context.MODE_PRIVATE)

        init {
            val now = System.currentTimeMillis()
            runCatching {
                val json = JSONObject(prefs.getString("until", "{}")!!)
                json.keys().forEach { k -> json.optLong(k).takeIf { it > now }?.let { until[k] = it } }
            }
        }

        @Synchronized override fun changed() {
            val json = JSONObject()
            val now = System.currentTimeMillis()
            // Short rate-limit cooldowns aren't worth persisting.
            until.filterValues { it > now + 60_000 }.forEach { (k, v) -> json.put(k, v) }
            prefs.edit().putString("until", json.toString()).apply()
        }

        @Synchronized fun forget(config: ProviderConfig) {
            until.keys.removeAll { it.startsWith(config.id + "|") }
            streak.keys.removeAll { it.startsWith(config.id + "|") }
            errors.keys.removeAll { it.startsWith(config.id + "|") }
            changed()
        }

        @Synchronized fun reset() { until.clear(); streak.clear(); errors.clear(); changed() }

        @Synchronized fun status(config: ProviderConfig, now: Long = System.currentTimeMillis()): String? {
            val waits = config.routes().map { blockedUntil(it, now) }.filter { it > now }
            if (waits.isEmpty() || waits.size < config.routes().size) return null
            return "Cooling down · retry in " + FallbackRouter.human(waits.min() - now)
        }
    }

    companion object {
        private const val ALIAS = "joyride.providers"
        var changed: (() -> Unit)? = null
        @Volatile private var shared: PersistentHealth? = null
        fun health(context: Context): PersistentHealth =
            shared ?: synchronized(this) { shared ?: PersistentHealth(context).also { shared = it } }
        fun newId(): String = UUID.randomUUID().toString().take(8)
    }
}
