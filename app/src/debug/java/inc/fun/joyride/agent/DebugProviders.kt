package inc.`fun`.joyride.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray

/**
 * Debug-only test hook: `adb shell am broadcast -a inc.fun.joyride.debug.PROVIDERS --es json '[...]'`
 * replaces the provider list; `--es task "..."` starts a task. Guarded by the DUMP permission (adb shell only).
 */
class DebugProviders : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = ProviderStore(context)
        intent.getStringExtra("json")?.let { json ->
            val array = JSONArray(json)
            store.save((0 until array.length()).map { ProviderConfig.fromJson(array.getJSONObject(it)) })
            ProviderStore.health(context).reset()
            store.engine = "api"
            Log.i("Joyride", "Debug: saved ${array.length()} providers, ${store.routes().size} routes")
        }
        intent.getStringExtra("task")?.let { AgentService.start(context, it) }
    }
}
