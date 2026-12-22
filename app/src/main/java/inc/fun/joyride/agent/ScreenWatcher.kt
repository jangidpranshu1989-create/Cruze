package inc.`fun`.joyride.agent

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Event-driven settle detection. Instead of sleeping a fixed time after every
 * action, the loop waits for TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED
 * and continues as soon as the screen has been quiet for [quietMs] (250 ms).
 *
 * Content-changed events are only subscribed while an agent task runs, so the
 * ChatGPT voice session and idle phone see no extra accessibility traffic.
 */
class ScreenWatcher(private val ax: AccessibilityService, private val clock: () -> Long = SystemClock::uptimeMillis) {
    /** Uptime of the latest relevant event. */
    private val lastEvent = MutableStateFlow(0L)
    @Volatile var events = 0L
        private set
    private var savedTypes = -1

    fun start() {
        SkydiveWindows.listener = ::onEvent
        runCatching {
            val info = ax.serviceInfo ?: return@runCatching
            savedTypes = info.eventTypes
            info.eventTypes = info.eventTypes or WATCHED
            ax.serviceInfo = info
        }
    }

    fun stop() {
        SkydiveWindows.listener = null
        if (savedTypes >= 0) runCatching {
            val info = ax.serviceInfo ?: return@runCatching
            info.eventTypes = savedTypes
            ax.serviceInfo = info
        }
        savedTypes = -1
    }

    fun onEvent(event: AccessibilityEvent) {
        if (event.eventType and WATCHED == 0) return
        // Our own status pill updates must not count as a screen change.
        if (event.packageName?.toString() == ax.packageName) return
        events++
        lastEvent.value = clock()
    }

    /** Time of the newest event, for callers that want to know whether anything happened. */
    val lastEventAt get() = lastEvent.value

    /**
     * Returns once the screen settled after [since]: the first event arrived and
     * no new one came for [quietMs]. Gives up waiting for a first event after
     * [firstEventMs] (the action changed nothing) and never blocks longer than
     * [maxMs] (animations, videos and spinners emit events forever).
     * Returns true when at least one change was seen.
     */
    suspend fun awaitSettle(since: Long = clock(), quietMs: Long = QUIET_MS, firstEventMs: Long = FIRST_EVENT_MS,
                            maxMs: Long = MAX_MS): Boolean {
        val deadline = since + maxMs
        val first = withTimeoutOrNull(firstEventMs) { lastEvent.first { it > since } } ?: return lastEvent.value > since
        var seen = first
        while (true) {
            val now = clock()
            val quietLeft = seen + quietMs - now
            if (quietLeft <= 0 || now >= deadline) return true
            delay(minOf(quietLeft, deadline - now))
            seen = lastEvent.value
        }
    }

    companion object {
        const val WATCHED = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        const val QUIET_MS = 250L
        const val FIRST_EVENT_MS = 1200L
        const val MAX_MS = 3000L
    }
}
