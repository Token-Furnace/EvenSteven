package org.evensteven.remotecontrol

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure-JVM rate limiter for remote-control requests (issue #489 Slice B/B2).
 *
 * - Per-[keyId] token-bucket for accepted requests, with a bounded LRU table so random keyIds
 *   cannot grow memory without bound.
 * - Separate, tighter quota for sensitive actions ([RemoteControlAction.Sensitivity.SENSITIVE])
 *   such as dial/send_sms versus read-only actions.
 * - Per-source ([sourceId], e.g. peerId/keyId) auth-failure exponential lockout backoff.
 * - Thread-safe via [synchronized]. No platform imports, no third-party deps, no sleeps.
 * - [toString] redacts all key/source identifiers (zero PII).
 */
class RemoteControlRateLimiter(
    private val clockMs: () -> Long,
    private val burstCapacity: Double = 10.0,
    private val refillTokensPerSecond: Double = 2.0,
    private val sensitiveBurstCapacity: Double = 2.0,
    private val sensitiveRefillTokensPerSecond: Double = 0.2,
    private val maxKeys: Int = 256,
    private val maxConsecutiveFailures: Int = 5,
    private val baseLockoutMs: Long = 1_000L,
    private val maxLockoutMs: Long = 5 * 60_000L,
    private val maxAuthSources: Int = 256,
) {
    init {
        require(burstCapacity > 0.0) { "burstCapacity must be > 0" }
        require(refillTokensPerSecond > 0.0) { "refillTokensPerSecond must be > 0" }
        require(sensitiveBurstCapacity > 0.0) { "sensitiveBurstCapacity must be > 0" }
        require(sensitiveRefillTokensPerSecond > 0.0) { "sensitiveRefillTokensPerSecond must be > 0" }
        require(maxKeys > 0) { "maxKeys must be > 0" }
        require(maxConsecutiveFailures > 0) { "maxConsecutiveFailures must be > 0" }
        require(baseLockoutMs > 0) { "baseLockoutMs must be > 0" }
        require(maxLockoutMs >= baseLockoutMs) { "maxLockoutMs must be >= baseLockoutMs" }
        require(maxAuthSources > 0) { "maxAuthSources must be > 0" }
    }

    enum class RemoteControlAction(val sensitivity: Sensitivity) {
        SEEN_SNAPSHOT(Sensitivity.READ_ONLY),
        DIAL(Sensitivity.SENSITIVE),
        SEND_SMS(Sensitivity.SENSITIVE),
        ;

        enum class Sensitivity { READ_ONLY, SENSITIVE }
    }

    sealed interface Decision {
        data object Allowed : Decision
        data class Denied(val retryAfterMs: Long) : Decision {
            init {
                require(retryAfterMs >= 0) { "retryAfterMs must be >= 0" }
            }
        }
        data class LockedOut(val retryAfterMs: Long) : Decision {
            init {
                require(retryAfterMs >= 0) { "retryAfterMs must be >= 0" }
            }
        }
    }

    private data class BucketState(
        var tokens: Double,
        var lastRefillMs: Long,
    )

    private data class KeyState(
        val readOnly: BucketState,
        val sensitive: BucketState,
    )

    private data class AuthState(
        var consecutiveFailures: Int = 0,
        var lockedUntilMs: Long = 0L,
    )

    // Access-order LinkedHashMap for deterministic LRU eviction.
    private val keys: LinkedHashMap<String, KeyState> = object : LinkedHashMap<String, KeyState>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KeyState>?): Boolean = size > maxKeys
    }

    private val authSources: LinkedHashMap<String, AuthState> = object : LinkedHashMap<String, AuthState>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AuthState>?): Boolean = size > maxAuthSources
    }

    /**
     * Attempts to consume one token for [keyId] performing [action].
     *
     * Lockout is checked independently via [checkAuthLockout]/[recordAuthFailure]; this method
     * only enforces request quotas.
     */
    @Synchronized
    fun tryConsume(keyId: String, action: RemoteControlAction): Decision {
        val now = safeNow()
        val state = keys.getOrPut(keyId) {
            KeyState(
                readOnly = BucketState(tokens = burstCapacity, lastRefillMs = now),
                sensitive = BucketState(tokens = sensitiveBurstCapacity, lastRefillMs = now),
            )
        }
        // Touch already handled by access-order getOrPut/get; but when existing, get() touched it.
        val bucket = when (action.sensitivity) {
            RemoteControlAction.Sensitivity.READ_ONLY -> state.readOnly
            RemoteControlAction.Sensitivity.SENSITIVE -> state.sensitive
        }
        val capacity: Double
        val refillPerSecond: Double
        when (action.sensitivity) {
            RemoteControlAction.Sensitivity.READ_ONLY -> {
                capacity = burstCapacity
                refillPerSecond = refillTokensPerSecond
            }
            RemoteControlAction.Sensitivity.SENSITIVE -> {
                capacity = sensitiveBurstCapacity
                refillPerSecond = sensitiveRefillTokensPerSecond
            }
        }
        refill(bucket, now, capacity, refillPerSecond)
        return if (bucket.tokens >= 1.0) {
            bucket.tokens -= 1.0
            Decision.Allowed
        } else {
            val deficit = 1.0 - bucket.tokens
            val retryAfterMs = millisToRefill(deficit, refillPerSecond)
            Decision.Denied(retryAfterMs = retryAfterMs)
        }
    }

    /**
     * Records an authentication failure for [sourceId]. Returns [Decision.LockedOut] when the
     * source is now locked out (including the case where it was already locked out), otherwise
     * [Decision.Allowed] to indicate the failure was recorded but the source is not locked out.
     */
    @Synchronized
    fun recordAuthFailure(sourceId: String): Decision {
        val now = safeNow()
        val state = authSources.getOrPut(sourceId) { AuthState() }
        // If already locked out and lock hasn't expired, keep it locked (do not escalate).
        if (state.consecutiveFailures >= maxConsecutiveFailures && state.lockedUntilMs > now) {
            // touch done by get
            return Decision.LockedOut(retryAfterMs = state.lockedUntilMs - now)
        }
        // If lock expired, keep the failure counter so backoff escalates on the next failure.
        // Only recordAuthSuccess() resets the counter.
        state.consecutiveFailures += 1
        if (state.consecutiveFailures >= maxConsecutiveFailures) {
            val exponent = state.consecutiveFailures - maxConsecutiveFailures
            val lockoutMs = computeLockoutMs(exponent)
            state.lockedUntilMs = safeAdd(now, lockoutMs)
            return Decision.LockedOut(retryAfterMs = max(0L, state.lockedUntilMs - now))
        }
        return Decision.Allowed
    }

    /**
     * Records a successful authentication for [sourceId], resetting failure count and lockout.
     */
    @Synchronized
    fun recordAuthSuccess(sourceId: String) {
        val state = authSources.getOrPut(sourceId) { AuthState() }
        state.consecutiveFailures = 0
        state.lockedUntilMs = 0L
    }

    /**
     * Returns the current lockout decision for [sourceId] without mutating failure count.
     */
    @Synchronized
    fun checkAuthLockout(sourceId: String): Decision {
        val now = safeNow()
        val state = authSources[sourceId] ?: return Decision.Allowed
        // access-order touched by get
        if (state.consecutiveFailures >= maxConsecutiveFailures && state.lockedUntilMs > now) {
            return Decision.LockedOut(retryAfterMs = state.lockedUntilMs - now)
        }
        return Decision.Allowed
    }

    /** Visible for tests/diagnostics: number of tracked key quota entries. */
    @Synchronized
    fun trackedKeyCount(): Int = keys.size

    /** Visible for tests/diagnostics: number of tracked auth source entries. */
    @Synchronized
    fun trackedAuthSourceCount(): Int = authSources.size

    @Synchronized
    override fun toString(): String {
        return "RemoteControlRateLimiter(" +
            "maxKeys=$maxKeys," +
            "trackedKeys=${keys.size}," +
            "trackedAuthSources=${authSources.size}," +
            "burstCapacity=$burstCapacity," +
            "refillTokensPerSecond=$refillTokensPerSecond," +
            "sensitiveBurstCapacity=$sensitiveBurstCapacity," +
            "sensitiveRefillTokensPerSecond=$sensitiveRefillTokensPerSecond," +
            "maxConsecutiveFailures=$maxConsecutiveFailures," +
            "baseLockoutMs=$baseLockoutMs," +
            "maxLockoutMs=$maxLockoutMs" +
            ")"
    }

    private fun refill(bucket: BucketState, now: Long, capacity: Double, refillPerSecond: Double) {
        val elapsedMs = now - bucket.lastRefillMs
        if (elapsedMs <= 0L) {
            // Non-monotonic clock jump backwards (or same instant): do not advance, do not lose tokens.
            if (elapsedMs < 0L) {
                // Clamp lastRefillMs to now to avoid huge refill on future recovery.
                bucket.lastRefillMs = now
            }
            return
        }
        val gained = (elapsedMs.toDouble() / 1000.0) * refillPerSecond
        if (gained > 0.0) {
            bucket.tokens = min(capacity, bucket.tokens + gained)
            bucket.lastRefillMs = now
        }
    }

    private fun millisToRefill(deficit: Double, refillPerSecond: Double): Long {
        if (deficit <= 0.0) return 0L
        val seconds = deficit / refillPerSecond
        val ms = ceil(seconds * 1000.0).toLong()
        return max(0L, ms)
    }

    private fun computeLockoutMs(exponent: Int): Long {
        // baseLockoutMs * 2^exponent, capped at maxLockoutMs, overflow-safe.
        val exp = exponent.coerceAtLeast(0)
        val factor = 2.0.pow(exp.toDouble())
        val raw = baseLockoutMs.toDouble() * factor
        if (raw.isNaN() || raw.isInfinite() || raw >= maxLockoutMs.toDouble()) return maxLockoutMs
        val asLong = raw.toLong()
        return min(maxLockoutMs, max(baseLockoutMs, asLong))
    }

    private fun safeNow(): Long = clockMs()

    private fun safeAdd(a: Long, b: Long): Long {
        val r = a + b
        // overflow detection: if b positive and r wrapped negative
        return if (b > 0 && r < a) Long.MAX_VALUE else r
    }
}
