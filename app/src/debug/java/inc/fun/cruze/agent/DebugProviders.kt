package inc.`fun`.cruze.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray

/**
 * Debug-only test hook: `adb shell am broadcast -a inc.fun.cruze.debug.PROVIDERS --es json '[...]'`
 * replaces the provider list; `--ez live true` / `--ez vision true` toggle modes; `--es task "..."` starts a task; `--es voice_wav <path>` replays a WAV as the next spoken turn; `--ez voice true` starts a voice session. Guarded by the DUMP permission (adb shell only).
 */
class DebugProviders : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = ProviderStore(context)
        intent.getStringExtra("json")?.let { json ->
            val array = JSONArray(json)
            store.save((0 until array.length()).map { ProviderConfig.fromJson(array.getJSONObject(it)) })
            ProviderStore.health(context).reset()
            store.engine = "api"
            Log.i("Cruze", "Debug: saved ${array.length()} providers, ${store.routes().size} routes")
        }
        if (intent.hasExtra("live")) { store.liveMode = intent.getBooleanExtra("live", false); store.liveBlockedUntil = 0 }
        if (intent.hasExtra("vision")) store.alwaysVision = intent.getBooleanExtra("vision", false)
        intent.getStringExtra("liveModel")?.let { store.liveModel = it }
        Log.i("Cruze", "Debug: live=${store.liveMode} available=${store.liveAvailable} alwaysVision=${store.alwaysVision}")
        // Voice tests: the emulator has no real microphone, so a WAV file stands in for one turn.
        intent.getStringExtra("voice_wav")?.let { VoiceInput.debugWav = it; VoiceInput.debugWavOnce = true }
        intent.getStringExtra("task")?.let { AgentService.start(context, it) }
        if (intent.getBooleanExtra("voice", false)) AgentService.startVoice(context)
    }
}
