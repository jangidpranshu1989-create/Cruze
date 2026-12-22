package inc.`fun`.cruze.agent

/**
 * Smart fallback across every configured provider, key and model.
 *
 * Routes are tried in the user's priority order. A failing route is put on a
 * cooldown that matches the failure (seconds for a rate limit, an hour for an
 * exhausted quota, until-edited for a bad key). The router always returns to
 * the highest-priority route once its cooldown expires, so a temporary limit on
 * the favourite provider doesn't stick for the whole session.
 *
 * Every agent step is an independent request, so switching providers in the
 * middle of a task is invisible to the task.
 */
class FallbackRouter(
    routes: List<Route>,
    private val client: LlmClient,
    private val health: HealthStore = HealthStore.Memory(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val maxWaitMs: Long = 45_000,
    private val events: (String) -> Unit = {},
    /**
     * If the first route hasn't answered after this long, the next ready route is asked
     * in parallel and whichever valid reply lands first wins. 0 turns hedging off.
     */
    private val hedgeMs: Long = 0,
) {
    private val routes = routes.distinctBy { it.id }
    /** Capability downgrades learnt this session (route id → caps). */
    private val learned = java.util.concurrent.ConcurrentHashMap<String, Capabilities>()
    private var lastRoute: String? = null
    @Volatile var cancelled = false

    val size get() = routes.size

    class AllProvidersFailed(val summary: String) : Exception(summary)

    fun complete(prompt: ChatPrompt, validate: (LlmReply) -> Boolean = { true }): LlmReply {
        if (routes.isEmpty()) throw AllProvidersFailed("No AI provider is set up. Add an API key in AI providers.")
        val errors = linkedMapOf<String, String>()
        var waited = 0L
        while (!cancelled) {
            val now = clock()
            val ready = routes.filter { health.blockedUntil(it, now) <= now }
            if (ready.isEmpty()) {
                val next = routes.minOf { health.blockedUntil(it, now) }
                val wait = next - now
                if (wait > maxWaitMs || waited + wait > maxWaitMs * 2) throw AllProvidersFailed(summary(errors))
                events("All providers are busy. Waiting ${(wait + 999) / 1000}s…")
                sleeper(wait.coerceAtLeast(250))
                waited += wait
                continue
            }
            var index = 0
            while (index < ready.size) {
                val route = ready[index++]
                if (cancelled) break
                if (health.blockedUntil(route, clock()) > clock()) continue
                val backup = if (hedgeMs > 0) ready.drop(index).firstOrNull { health.blockedUntil(it, clock()) <= clock() } else null
                val result = if (backup == null) attempt(route, prompt, validate) else {
                    val (reply, launched) = hedged(route, backup, prompt, validate)
                    if (launched && reply == null) { index = ready.indexOf(backup) + 1; errors[backup.name] = health.lastError(backup) ?: "failed" }
                    reply
                }
                if (result != null) {
                    val winner = result.route ?: route
                    if (lastRoute != null && lastRoute != winner.id) events("Using " + winner.name)
                    lastRoute = winner.id
                    health.success(winner)
                    return result
                }
                errors[route.name] = health.lastError(route) ?: "failed"
            }
        }
        throw AllProvidersFailed("Stopped")
    }

    /** Runs [first]; if it is slow, races [second] against it. Returns the reply and whether [second] ran. */
    private fun hedged(first: Route, second: Route, prompt: ChatPrompt, validate: (LlmReply) -> Boolean): Pair<LlmReply?, Boolean> {
        val results = java.util.concurrent.LinkedBlockingQueue<Pair<Route, LlmReply?>>()
        fun launch(route: Route) = pool.execute {
            val reply = try { attempt(route, prompt, validate) } catch (e: Exception) { null }
            results.put(route to reply?.let { if (it.route == null) it.copy(route = route) else it })
        }
        launch(first)
        val early = results.poll(hedgeMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (early != null) return early.second to false
        if (cancelled) return null to false
        events(first.provider.label + " is slow, asking " + second.provider.label + " too")
        launch(second)
        repeat(2) {
            val (_, reply) = results.take()
            if (reply != null) return reply to true
        }
        return null to true
    }

    /** Tries one route, downgrading capabilities when the route rejects them. Returns null to move on. */
    private fun attempt(route: Route, prompt: ChatPrompt, validate: (LlmReply) -> Boolean): LlmReply? {
        val base = learned[route.id] ?: Capabilities(route.provider.vision, route.provider.tools, json = true)
        // Each request gets only what it needs: no image if none was captured, and either tools or JSON mode.
        var caps = base.copy(vision = base.vision && prompt.imageJpegBase64 != null,
            tools = base.tools && !prompt.jsonOnly, json = base.json && prompt.jsonOnly)
        var invalid = 0
        repeat(4) {
            if (cancelled) return null
            try {
                val reply = client.complete(route, prompt, caps)
                if (validate(reply)) {
                    learn(route, caps, prompt)
                    return reply
                }
                throw LlmFailure(FailureKind.INVALID_OUTPUT, detail = "unusable action")
            } catch (failure: LlmFailure) {
                when (failure.kind) {
                    FailureKind.NO_VISION -> if (caps.vision) {
                        caps = caps.copy(vision = false); learn(route, caps, prompt)
                        events(route.name + " can't read images, using screen text")
                        return@repeat
                    }
                    FailureKind.NO_TOOLS -> if (caps.tools) {
                        caps = caps.copy(tools = false); learn(route, caps, prompt)
                        return@repeat
                    } else if (caps.json) {
                        // Endpoint rejected response_format; the prompt still asks for JSON.
                        caps = caps.copy(json = false); learn(route, caps, prompt)
                        return@repeat
                    }
                    FailureKind.CONTEXT -> if (caps.vision) {
                        caps = caps.copy(vision = false)
                        return@repeat
                    }
                    FailureKind.INVALID_OUTPUT -> if (invalid++ == 0) {
                        // A second chance in JSON mode often fixes models with flaky tool calls.
                        if (caps.tools) caps = caps.copy(tools = false)
                        return@repeat
                    }
                    else -> Unit
                }
                penalise(route, failure)
                return null
            }
        }
        penalise(route, LlmFailure(FailureKind.BAD_REQUEST, detail = "gave up"))
        return null
    }

    /** Remembers downgrades only, never upgrades a feature this prompt didn't use. */
    private fun learn(route: Route, caps: Capabilities, prompt: ChatPrompt) {
        val prev = learned[route.id] ?: Capabilities(route.provider.vision, route.provider.tools, json = true)
        learned[route.id] = Capabilities(
            vision = if (prompt.imageJpegBase64 != null) caps.vision else prev.vision,
            tools = if (!prompt.jsonOnly) caps.tools else prev.tools,
            json = if (prompt.jsonOnly) caps.json else prev.json)
    }

    private fun penalise(route: Route, failure: LlmFailure) {
        val now = clock()
        val streak = health.failures(route) + 1
        val (until, scope) = when (failure.kind) {
            FailureKind.AUTH -> now + 365L * 24 * 3_600_000 to Scope.ACCOUNT
            FailureKind.QUOTA -> now + (failure.retryAfterMs?.coerceIn(60_000, 24 * 3_600_000) ?: 3_600_000) to Scope.ACCOUNT
            FailureKind.RATE_LIMIT -> now + (failure.retryAfterMs?.coerceIn(1_000, 3_600_000)
                ?: (20_000L shl (streak - 1).coerceAtMost(5)).coerceAtMost(600_000)) to Scope.ROUTE
            FailureKind.MODEL -> now + 6L * 3_600_000 to Scope.ROUTE
            FailureKind.SERVER -> now + (failure.retryAfterMs?.coerceIn(1_000, 600_000) ?: 15_000L * streak.coerceAtMost(8)) to Scope.ROUTE
            FailureKind.NETWORK -> now + 10_000L * streak.coerceAtMost(6) to Scope.ACCOUNT
            else -> now + 120_000L * streak.coerceAtMost(5) to Scope.ROUTE
        }
        val message = failure.message ?: failure.kind.name
        health.fail(route, until, scope, message)
        val label = when (failure.kind) {
            FailureKind.AUTH -> "key rejected"
            FailureKind.QUOTA -> "quota used up"
            FailureKind.RATE_LIMIT -> "rate limited"
            FailureKind.MODEL -> "model unavailable"
            FailureKind.NETWORK -> "unreachable"
            FailureKind.SERVER -> "server busy"
            else -> "failed"
        }
        val next = routes.firstOrNull { it.id != route.id && health.blockedUntil(it, now) <= now }
        events(route.provider.label + " " + label + if (next != null) " → switching to " + next.provider.label else "")
    }

    private fun summary(errors: Map<String, String>): String {
        val now = clock()
        val lines = routes.map { r ->
            val until = health.blockedUntil(r, now)
            val wait = if (until > now) " (retry in " + human(until - now) + ")" else ""
            "• " + r.name + ": " + (errors[r.name] ?: health.lastError(r) ?: "busy") + wait
        }
        return "All AI providers failed or are out of quota.\n" + lines.joinToString("\n") +
            "\nAdd another provider or key in AI providers for automatic fallback."
    }

    enum class Scope { ROUTE, ACCOUNT }

    /** Cooldown bookkeeping. Account scope blocks every model behind the same key. */
    interface HealthStore {
        fun blockedUntil(route: Route, now: Long): Long
        fun fail(route: Route, until: Long, scope: Scope, message: String)
        fun success(route: Route)
        fun failures(route: Route): Int
        fun lastError(route: Route): String?

        open class Memory : HealthStore {
            protected val until = mutableMapOf<String, Long>()
            protected val streak = mutableMapOf<String, Int>()
            protected val errors = mutableMapOf<String, String>()

            @Synchronized override fun blockedUntil(route: Route, now: Long) =
                maxOf(until[route.id] ?: 0L, until[route.accountId] ?: 0L)
            @Synchronized override fun fail(route: Route, until: Long, scope: Scope, message: String) {
                val key = if (scope == Scope.ACCOUNT) route.accountId else route.id
                this.until[key] = maxOf(this.until[key] ?: 0L, until)
                streak[route.id] = (streak[route.id] ?: 0) + 1
                errors[route.id] = message
                changed()
            }
            @Synchronized override fun success(route: Route) {
                val a = until.remove(route.id) != null
                val b = until.remove(route.accountId) != null
                val c = streak.remove(route.id) != null
                if (a || b || c) changed()
                errors.remove(route.id)
            }
            @Synchronized override fun failures(route: Route) = streak[route.id] ?: 0
            @Synchronized override fun lastError(route: Route) = errors[route.id]
            protected open fun changed() {}
        }
    }

    companion object {
        private val pool = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "Cruze request").apply { isDaemon = true }
        }

        fun human(ms: Long): String = when {
            ms < 60_000 -> "${(ms + 999) / 1000}s"
            ms < 3_600_000 -> "${(ms + 59_999) / 60_000}m"
            ms < 48L * 3_600_000 -> "${(ms + 3_599_999) / 3_600_000}h"
            else -> "after you edit the key"
        }
    }
}
