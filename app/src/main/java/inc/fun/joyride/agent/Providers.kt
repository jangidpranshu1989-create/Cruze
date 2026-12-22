package inc.`fun`.joyride.agent

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * One OpenAI-compatible endpoint the user configured. Several keys and several
 * models may be listed (comma or newline separated). Each key × model pair
 * becomes its own [Route] so the fallback router can skip just the exhausted
 * key or the retired model and keep using the rest.
 */
data class ProviderConfig(
    val id: String,
    val preset: String,
    val label: String,
    val baseUrl: String,
    val apiKeys: List<String>,
    val models: List<String>,
    val enabled: Boolean = true,
    /** The model can read screenshots. Text-only models still work from the UI tree. */
    val vision: Boolean = true,
    /** Try OpenAI function calling first. JSON replies are always accepted as a fallback. */
    val tools: Boolean = true,
) {
    val chatUrl get() = baseUrl.trimEnd('/') + "/chat/completions"
    val modelsUrl get() = baseUrl.trimEnd('/') + "/models"
    val usable get() = enabled && baseUrl.isNotBlank() && models.isNotEmpty() &&
        (apiKeys.isNotEmpty() || ProviderPresets.find(preset)?.keyRequired == false)

    fun routes(): List<Route> {
        if (!usable) return emptyList()
        val keys = apiKeys.ifEmpty { listOf("") }
        return keys.flatMap { key -> models.map { model -> Route(this, key, model) } }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("preset", preset).put("label", label).put("baseUrl", baseUrl)
        .put("apiKeys", JSONArray(apiKeys)).put("models", JSONArray(models))
        .put("enabled", enabled).put("vision", vision).put("tools", tools)

    companion object {
        fun fromJson(o: JSONObject) = ProviderConfig(
            id = o.getString("id"),
            preset = o.optString("preset", "custom"),
            label = o.optString("label", "Provider"),
            baseUrl = o.optString("baseUrl"),
            apiKeys = o.optJSONArray("apiKeys").strings(),
            models = o.optJSONArray("models").strings(),
            enabled = o.optBoolean("enabled", true),
            vision = o.optBoolean("vision", true),
            tools = o.optBoolean("tools", true),
        )

        /** Split a text field into unique, trimmed entries. */
        fun split(text: String): List<String> =
            text.split(',', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { getString(it) }.filter { it.isNotBlank() }
    }
}

/** A concrete provider + key + model that can serve one request. */
data class Route(val provider: ProviderConfig, val apiKey: String, val model: String) {
    /** Never log or persist the key itself, only a short fingerprint. */
    val keyId: String = fingerprint(apiKey)
    val id: String = provider.id + "|" + keyId + "|" + model
    val accountId: String = provider.id + "|" + keyId
    val name: String get() = provider.label + " · " + model + (if (provider.apiKeys.size > 1) " · key " + keyId.take(4) else "")

    companion object {
        fun fingerprint(value: String): String {
            if (value.isEmpty()) return "nokey"
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}

data class ProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val models: List<String>,
    val keyUrl: String,
    val note: String,
    val keyRequired: Boolean = true,
    val vision: Boolean = true,
)

object ProviderPresets {
    // Model IDs change often. Users can tap "Load models" to pick from the live list.
    val all = listOf(
        ProviderPreset("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai",
            listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"), "https://aistudio.google.com/apikey",
            "Free tier with a Google account."),
        ProviderPreset("groq", "Groq", "https://api.groq.com/openai/v1",
            listOf("qwen/qwen3.8-27b"), "https://console.groq.com/keys",
            "Very fast. Free developer tier."),
        ProviderPreset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
            listOf("openrouter/free"), "https://openrouter.ai/keys",
            "openrouter/free picks a free model that supports images and tools."),
        ProviderPreset("nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1",
            listOf("nvidia/nemotron-3.5-super-vl-120b-a12b"), "https://build.nvidia.com/settings/api-keys",
            "Free endpoints with an NVIDIA developer account."),
        ProviderPreset("openai", "OpenAI", "https://api.openai.com/v1",
            listOf("gpt-6.1-terra"), "https://platform.openai.com/api-keys",
            "Pay-as-you-go API key. No ChatGPT subscription needed."),
        ProviderPreset("ollama", "Ollama (local)", "http://10.0.2.2:11434/v1",
            listOf("qwen3-vl"), "https://ollama.com",
            "Runs on your computer. 10.0.2.2 reaches the host from the Android emulator.", keyRequired = false),
        ProviderPreset("custom", "Custom (OpenAI-compatible)", "https://",
            emptyList(), "", "Any server that implements /v1/chat/completions.", keyRequired = false),
    )

    fun find(id: String) = all.firstOrNull { it.id == id }
}
