package com.omacom.omawrite.sync

/**
 * Android 15 `dataSync` foreground-service quota backoff (pure logic).
 *
 * After a quota timeout, `Worker` restart attempts back off exponentially
 * (30 min, 1 h, 2 h, 4 h, capped at 6 h) so a background worker cannot
 * repeatedly burn a newly-exhausted quota. State is reset once a sync pass
 * succeeds while the FGS is healthy.
 */
object DataSyncQuota {
    const val BASE_RESTART_DELAY_MS = 30L * 60 * 1000
    const val MAX_RESTART_DELAY_MS = 6L * 60 * 60 * 1000

    /** Delay before the next FGS restart attempt after [consecutiveTimeouts] timeouts (>= 1). */
    fun nextRestartDelayMs(consecutiveTimeouts: Int): Long {
        val exponent = (consecutiveTimeouts - 1).coerceIn(0, 5)
        return (BASE_RESTART_DELAY_MS shl exponent).coerceAtMost(MAX_RESTART_DELAY_MS)
    }

    fun nextRestartAtMs(nowMs: Long, consecutiveTimeouts: Int): Long =
        nowMs + nextRestartDelayMs(consecutiveTimeouts.coerceAtLeast(1))

    fun canRestartFgs(nowMs: Long, nextRestartAtMs: Long): Boolean = nowMs >= nextRestartAtMs
}
