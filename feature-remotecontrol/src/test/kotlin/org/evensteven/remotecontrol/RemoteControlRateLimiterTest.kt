package org.evensteven.remotecontrol

import org.evensteven.remotecontrol.RemoteControlRateLimiter.Decision
import org.evensteven.remotecontrol.RemoteControlRateLimiter.RemoteControlAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlRateLimiterTest {

    private class FakeClock(var now: Long = 0L) {
        fun advance(ms: Long) { now += ms }
        fun set(ms: Long) { now = ms }
        fun supplier(): () -> Long = { now }
    }

    private fun limiter(
        clock: FakeClock,
        burstCapacity: Double = 3.0,
        refillTokensPerSecond: Double = 1.0,
        sensitiveBurstCapacity: Double = 1.0,
        sensitiveRefillTokensPerSecond: Double = 0.5,
        maxKeys: Int = 8,
        maxConsecutiveFailures: Int = 5,
        baseLockoutMs: Long = 1000L,
        maxLockoutMs: Long = 60_000L,
        maxAuthSources: Int = 8,
        // #689: when null, the monotonic clock tracks the same fake (legacy harness
        // behaviour for pre-existing lockout/refill tests). Jump tests pass a
        // separate monotonic FakeClock so wall jumps can be modelled independently.
        monoClock: FakeClock? = null,
    ): RemoteControlRateLimiter = RemoteControlRateLimiter(
        clockMs = clock.supplier(),
        elapsedMs = (monoClock ?: clock).supplier(),
        burstCapacity = burstCapacity,
        refillTokensPerSecond = refillTokensPerSecond,
        sensitiveBurstCapacity = sensitiveBurstCapacity,
        sensitiveRefillTokensPerSecond = sensitiveRefillTokensPerSecond,
        maxKeys = maxKeys,
        maxConsecutiveFailures = maxConsecutiveFailures,
        baseLockoutMs = baseLockoutMs,
        maxLockoutMs = maxLockoutMs,
        maxAuthSources = maxAuthSources,
    )

    @Test
    fun allowsBurstUpToCapacity() {
        val clock = FakeClock(0)
        val rl = limiter(clock, burstCapacity = 3.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun deniesWhenTokensExhaustedWithExactRetryAfter() {
        val clock = FakeClock(0)
        val rl = limiter(clock, burstCapacity = 2.0, refillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        // Empty now; need 1 token at 1 token/sec => 1000ms.
        val d = rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)
        assertEquals(Decision.Denied(retryAfterMs = 1000L), d)
    }

    @Test
    fun gradualRefillOverInjectableClock() {
        val clock = FakeClock(0)
        val rl = limiter(clock, burstCapacity = 2.0, refillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertTrue(rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
        // Half a second: only 0.5 token refilled, still denied.
        clock.advance(500)
        val d = rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)
        assertEquals(Decision.Denied(retryAfterMs = 500L), d)
        // Another 500ms => full token available.
        clock.advance(500)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun refillDoesNotExceedCapacity() {
        val clock = FakeClock(0)
        val rl = limiter(clock, burstCapacity = 2.0, refillTokensPerSecond = 10.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        clock.advance(60_000) // would refill way past capacity
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertTrue(rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
    }

    @Test
    fun separateQuotasForSensitiveAndReadOnly() {
        val clock = FakeClock(0)
        val rl = limiter(
            clock,
            burstCapacity = 5.0,
            refillTokensPerSecond = 5.0,
            sensitiveBurstCapacity = 1.0,
            sensitiveRefillTokensPerSecond = 0.1, // 10s per token
        )
        // Read-only has plenty of budget.
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        // Sensitive is tighter: 1 allowed, then denied.
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.DIAL))
        val denied = rl.tryConsume("k1", RemoteControlAction.SEND_SMS)
        assertEquals(Decision.Denied(retryAfterMs = 10_000L), denied)
        // Read-only still allowed (independent bucket).
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun dialAndSendSmsShareSensitiveBucket() {
        val clock = FakeClock(0)
        val rl = limiter(clock, sensitiveBurstCapacity = 2.0, sensitiveRefillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.DIAL))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEND_SMS))
        assertTrue(rl.tryConsume("k1", RemoteControlAction.DIAL) is Decision.Denied)
    }

    @Test
    fun independentQuotasPerKeyId() {
        val clock = FakeClock(0)
        val rl = limiter(clock, burstCapacity = 1.0, refillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertTrue(rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
        // Different key has its own bucket.
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun authFailureLockoutAfterThreshold() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 3, baseLockoutMs = 1000L, maxLockoutMs = 60_000L)
        assertEquals(Decision.Allowed, rl.recordAuthFailure("peerA"))
        assertEquals(Decision.Allowed, rl.recordAuthFailure("peerA"))
        val third = rl.recordAuthFailure("peerA")
        assertEquals(Decision.LockedOut(retryAfterMs = 1000L), third)
    }

    @Test
    fun lockedOutSourceReportsRetryAfterAndDeniesCheck() {
        val clock = FakeClock(100)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 500L)
        rl.recordAuthFailure("peerA")
        rl.recordAuthFailure("peerA")
        val check = rl.checkAuthLockout("peerA")
        assertEquals(Decision.LockedOut(retryAfterMs = 500L), check)
        // Advance partially.
        clock.advance(200)
        val check2 = rl.checkAuthLockout("peerA")
        assertEquals(Decision.LockedOut(retryAfterMs = 300L), check2)
    }

    @Test
    fun lockoutExpiresAfterRetryAfter() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 500L)
        rl.recordAuthFailure("peerA")
        rl.recordAuthFailure("peerA")
        assertTrue(rl.checkAuthLockout("peerA") is Decision.LockedOut)
        clock.advance(500)
        assertEquals(Decision.Allowed, rl.checkAuthLockout("peerA"))
    }

    @Test
    fun exponentialBackoffEscalatesAndCaps() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 100L, maxLockoutMs = 500L)
        // 1st & 2nd failures => lockout 100ms (exponent 0)
        rl.recordAuthFailure("p")
        val d2 = rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 100L), d2)

        // Expire lockout, fail again => exponent 1 => 200ms
        clock.advance(100)
        val d3 = rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 200L), d3)

        clock.advance(200)
        val d4 = rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 400L), d4)

        clock.advance(400)
        val d5 = rl.recordAuthFailure("p")
        // would be 800ms but capped at 500ms
        assertEquals(Decision.LockedOut(retryAfterMs = 500L), d5)

        clock.advance(500)
        val d6 = rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 500L), d6)
    }

    @Test
    fun authSuccessResetsFailureCounterAndLockout() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 1000L)
        rl.recordAuthFailure("peerA")
        rl.recordAuthFailure("peerA")
        assertTrue(rl.checkAuthLockout("peerA") is Decision.LockedOut)
        rl.recordAuthSuccess("peerA")
        assertEquals(Decision.Allowed, rl.checkAuthLockout("peerA"))
        // Counter reset: one failure should not lock out.
        assertEquals(Decision.Allowed, rl.recordAuthFailure("peerA"))
        assertEquals(Decision.Allowed, rl.checkAuthLockout("peerA"))
    }

    @Test
    fun authFailureWhileLockedOutReturnsRemainingLockout() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 1000L)
        rl.recordAuthFailure("p")
        rl.recordAuthFailure("p")
        clock.advance(300)
        val again = rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 700L), again)
    }

    @Test
    fun boundedKeyTableEvictsLruUnderManyRandomKeys() {
        val clock = FakeClock(0)
        val maxKeys = 32
        val rl = limiter(clock, maxKeys = maxKeys, burstCapacity = 5.0)
        // Insert 1000 distinct keys.
        for (i in 0 until 1000) {
            val key = "key-$i-${i * 31 % 997}"
            val d = rl.tryConsume(key, RemoteControlAction.SEEN_SNAPSHOT)
            assertTrue("decision should be Allowed or Denied but not null", d is Decision.Allowed || d is Decision.Denied)
        }
        assertTrue("tracked keys should be bounded", rl.trackedKeyCount() <= maxKeys)
        assertEquals(maxKeys, rl.trackedKeyCount())
    }

    @Test
    fun lruEvictsLeastRecentlyUsedNotMostRecent() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxKeys = 2, burstCapacity = 5.0)
        rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)
        rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT)
        // Touch k1 so k2 becomes LRU.
        rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)
        // Add k3, should evict k2.
        rl.tryConsume("k3", RemoteControlAction.SEEN_SNAPSHOT)
        assertEquals(2, rl.trackedKeyCount())
        // k2 was evicted; consuming it creates a fresh bucket (full burst available).
        // k1 should still have its depleted state (started at 5, consumed twice = 3 left).
        // We can observe k1 depletion: consume remaining 3 then see denial.
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)) // 2 left
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)) // 1 left
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)) // 0 left
        assertTrue(rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
        // k2 was evicted so it should be fresh: 5 allowed.
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertTrue(rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
    }

    @Test
    fun boundedAuthSourceTableEvictsLru() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxAuthSources = 4, maxConsecutiveFailures = 10)
        for (i in 0 until 100) {
            rl.recordAuthFailure("src-$i")
        }
        assertTrue(rl.trackedAuthSourceCount() <= 4)
        assertEquals(4, rl.trackedAuthSourceCount())
    }

    @Test
    fun nonMonotonicClockJumpBackwardsDoesNotGrantExtraTokens() {
        val clock = FakeClock(1000)
        val rl = limiter(clock, burstCapacity = 2.0, refillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        assertTrue(rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) is Decision.Denied)
        // Jump backwards.
        clock.set(500)
        // Should still be denied (no refill, no negative elapsed shenanigans).
        val d = rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT)
        assertTrue(d is Decision.Denied)
        // Later clock recovers past original time.
        clock.set(2500)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun nonMonotonicClockJumpBackwardsDoesNotUnlockAuth() {
        // #689 (updated): the wall clock (token refill) jumping backwards must not
        // move the lockout at all — the monotonic clock is the sole lockout domain.
        // Old behaviour asserted retryAfterMs=6000 here (1000+5000 at wall=0), i.e. a
        // backward jump EXTENDED the lockout; that encoding is superseded.
        val clock = FakeClock(1000)
        val mono = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 5000L, monoClock = mono)
        rl.recordAuthFailure("p")
        rl.recordAuthFailure("p")
        assertTrue(rl.checkAuthLockout("p") is Decision.LockedOut)
        // Jump the wall clock backwards before the lockout started; monotonic unmoved.
        clock.set(0)
        val d = rl.checkAuthLockout("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 5000L), d)
        // Real (monotonic) time expiring the lockout unlocks it regardless of wall.
        mono.advance(5000)
        assertEquals(Decision.Allowed, rl.checkAuthLockout("p"))
    }

    @Test
    fun toStringDoesNotLeakKeyIdsOrSourceIds() {
        val clock = FakeClock(0)
        val rl = limiter(clock)
        rl.tryConsume("secret-key-abc123", RemoteControlAction.SEEN_SNAPSHOT)
        rl.recordAuthFailure("peer-secret-999")
        val s = rl.toString()
        assertFalse("toString must not contain keyId", s.contains("secret-key-abc123"))
        assertFalse("toString must not contain sourceId", s.contains("peer-secret-999"))
        assertTrue(s.contains("RemoteControlRateLimiter("))
        assertTrue(s.contains("trackedKeys=1"))
        assertTrue(s.contains("trackedAuthSources=1"))
    }

    @Test
    fun toStringRedactsEvenWithMultipleEntries() {
        val clock = FakeClock(0)
        val rl = limiter(clock)
        rl.tryConsume("alice-key", RemoteControlAction.DIAL)
        rl.tryConsume("bob-key", RemoteControlAction.SEND_SMS)
        rl.recordAuthFailure("peer-alice")
        rl.recordAuthSuccess("peer-bob")
        val s = rl.toString()
        assertFalse(s.contains("alice"))
        assertFalse(s.contains("bob"))
        assertFalse(s.contains("peer-"))
    }

    @Test
    fun zeroSizeEdgeNotPossibleButMinSizesWork() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxKeys = 1, maxAuthSources = 1, burstCapacity = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        // Adding a second key evicts k1.
        assertEquals(Decision.Allowed, rl.tryConsume("k2", RemoteControlAction.SEEN_SNAPSHOT))
        assertEquals(1, rl.trackedKeyCount())
        // k1 evicted so fresh.
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun deniedRetryAfterIsZeroWhenTokenExactlyReachesOne() {
        val clock = FakeClock(0)
        // 1 token/sec, capacity 1.
        val rl = limiter(clock, burstCapacity = 1.0, refillTokensPerSecond = 1.0)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
        // exactly 0 tokens left; need 1000ms for 1 token.
        val d = rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT) as Decision.Denied
        assertEquals(1000L, d.retryAfterMs)
        // Advance exactly 1000ms.
        clock.advance(1000)
        assertEquals(Decision.Allowed, rl.tryConsume("k1", RemoteControlAction.SEEN_SNAPSHOT))
    }

    @Test
    fun differentKeysIndependentAuthLockout() {
        val clock = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 1000L)
        rl.recordAuthFailure("a")
        rl.recordAuthFailure("a")
        assertTrue(rl.checkAuthLockout("a") is Decision.LockedOut)
        // b is unaffected.
        assertEquals(Decision.Allowed, rl.checkAuthLockout("b"))
        assertEquals(Decision.Allowed, rl.recordAuthFailure("b"))
    }

    // #689: wall jumps must not move the monotonic lockout in either direction;
    // retryAfterMs is the monotonic remaining time, never a wall difference.

    @Test
    fun forwardWallJumpDoesNotEndLockoutEarly() {
        val clock = FakeClock(1_000_000)
        val mono = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 5000L, monoClock = mono)
        rl.recordAuthFailure("p")
        assertEquals(Decision.LockedOut(retryAfterMs = 5000L), rl.recordAuthFailure("p"))

        // Forward wall jump (+1h) with only 100ms of real (monotonic) elapsed time.
        clock.advance(3_600_000)
        mono.advance(100)
        // Still locked, retryAfter from monotonic remaining only (4900, sane).
        assertEquals(Decision.LockedOut(retryAfterMs = 4900L), rl.checkAuthLockout("p"))
        // A further failure while locked reports the same remaining, no escalation.
        assertEquals(Decision.LockedOut(retryAfterMs = 4900L), rl.recordAuthFailure("p"))

        // Lockout expires at the real monotonic deadline despite the jumped wall.
        mono.advance(4900)
        assertEquals(Decision.Allowed, rl.checkAuthLockout("p"))
    }

    @Test
    fun backwardWallJumpDoesNotExtendLockoutBeyondRealLockout() {
        val clock = FakeClock(1_000_000)
        val mono = FakeClock(0)
        val rl = limiter(clock, maxConsecutiveFailures = 2, baseLockoutMs = 5000L, monoClock = mono)
        rl.recordAuthFailure("p")
        rl.recordAuthFailure("p")

        // Backward wall jump (-1h) with 1000ms of real elapsed time.
        clock.set(clock.now - 3_600_000)
        mono.advance(1000)
        // Still locked, but retryAfter is lockoutMs minus REAL elapsed (4000),
        // not extended by the wall gap.
        assertEquals(Decision.LockedOut(retryAfterMs = 4000L), rl.checkAuthLockout("p"))

        // Expires after exactly lockoutMs of real time, however far wall jumped back.
        mono.advance(4000)
        assertEquals(Decision.Allowed, rl.checkAuthLockout("p"))
    }
}
