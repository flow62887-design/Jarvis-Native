package com.jarvisvoice.app.live

/**
 * Token-usage tracking for a Live session (no Android imports, JVM-testable).
 *
 * Defect 19 fix: 4.21.7 ignored `usageMetadata` from the server entirely
 * (`if (has("usageMetadata")) return;`), so there was no token count, no cost
 * visibility, and no usage cap. [UsageTracker] accumulates the prompt/response
 * token counts parsed out of `usageMetadata` and enforces a per-session cap:
 * it warns once at 80% of the cap and reports the cap as reached at 100%,
 * at which point [LiveSession] stops the session with a clear Arabic message.
 *
 * Note on counting: each `usageMetadata` payload received from the server is
 * added to the running totals, i.e. the server is treated as reporting
 * per-turn deltas. If a future server ever reports cumulative session totals
 * instead, the totals here would over-count (fail-safe direction: the session
 * stops early rather than running up an unbounded bill).
 */
data class UsageStats(
    var promptTokens: Long = 0,
    var responseTokens: Long = 0,
    var sessions: Int = 0,
)

class UsageTracker(val sessionTokenCap: Long = DEFAULT_SESSION_TOKEN_CAP) {

    enum class UsageStatus {
        /** Under 80% of the cap. */
        OK,

        /** Crossed 80% of the cap (reported only once per session). */
        WARN,

        /** At or over the cap — the session must stop. */
        CAP,
    }

    companion object {
        /** Default per-session token budget (prompt + response tokens). */
        const val DEFAULT_SESSION_TOKEN_CAP: Long = 100_000L

        /** Fraction of the cap at which the user is warned once. */
        const val WARN_FRACTION: Double = 0.8
    }

    val stats = UsageStats()

    private var warned = false

    val totalTokens: Long
        get() = stats.promptTokens + stats.responseTokens

    /**
     * Starts a new session: resets the token counters, counts the session,
     * and clears the 80% warning so it can fire again for the new session.
     */
    @Synchronized
    fun startNewSession() {
        stats.promptTokens = 0
        stats.responseTokens = 0
        stats.sessions++
        warned = false
    }

    /** Adds one `usageMetadata` report to the running totals. */
    @Synchronized
    fun add(promptTokens: Long, responseTokens: Long) {
        if (promptTokens > 0) stats.promptTokens += promptTokens
        if (responseTokens > 0) stats.responseTokens += responseTokens
    }

    /**
     * Current cap status. Returns [UsageStatus.WARN] only the first time the
     * 80% threshold is crossed in this session; later calls return
     * [UsageStatus.OK] again until [UsageStatus.CAP].
     */
    @Synchronized
    fun pollStatus(): UsageStatus {
        if (totalTokens >= sessionTokenCap) return UsageStatus.CAP
        if (totalTokens >= (sessionTokenCap * WARN_FRACTION).toLong()) {
            if (!warned) {
                warned = true
                return UsageStatus.WARN
            }
        }
        return UsageStatus.OK
    }
}
