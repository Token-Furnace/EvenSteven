package org.evensteven.phone.telecom

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerIdentityLookupGuardTest {

    @Test
    fun beginMakesTokenCurrent() {
        val guard = CallerIdentityLookupGuard()

        val token = guard.begin("call-1", "+15550001")

        assertTrue(guard.isCurrent("call-1", "+15550001", token))
    }

    @Test
    fun rebeginWithDifferentNumberMakesOldTokenStale() {
        val guard = CallerIdentityLookupGuard()
        val oldToken = guard.begin("call-1", "+15550001")

        val newToken = guard.begin("call-1", "+15550002")

        assertFalse(guard.isCurrent("call-1", "+15550001", oldToken))
        assertTrue(guard.isCurrent("call-1", "+15550002", newToken))
    }

    @Test
    fun invalidateDropsToken() {
        val guard = CallerIdentityLookupGuard()
        val token = guard.begin("call-1", "+15550001")

        guard.invalidate("call-1")

        assertFalse(guard.isCurrent("call-1", "+15550001", token))
    }

    @Test
    fun invalidateAllDropsAllKeys() {
        val guard = CallerIdentityLookupGuard()
        val tokenA = guard.begin("call-a", "+15550001")
        val tokenB = guard.begin("call-b", "+15550002")

        guard.invalidateAll()

        assertFalse(guard.isCurrent("call-a", "+15550001", tokenA))
        assertFalse(guard.isCurrent("call-b", "+15550002", tokenB))
    }

    @Test
    fun independentKeysDoNotInterfere() {
        val guard = CallerIdentityLookupGuard()
        val tokenA = guard.begin("call-a", "+15550001")
        val tokenB = guard.begin("call-b", "+15550002")

        // Replacing B must not affect A.
        val tokenB2 = guard.begin("call-b", "+15550003")

        assertTrue(guard.isCurrent("call-a", "+15550001", tokenA))
        assertFalse(guard.isCurrent("call-b", "+15550002", tokenB))
        assertTrue(guard.isCurrent("call-b", "+15550003", tokenB2))
    }

    @Test
    fun reverseOrderCompletionDiscardsStaleToken() {
        val guard = CallerIdentityLookupGuard()
        val number = "+15550001"

        // Lookup A starts for the number.
        val tokenA = guard.begin("call-1", number)
        // Number/key is re-resolved before A completes: lookup B starts.
        val tokenB = guard.begin("call-1", number)

        // A completes late (reverse order) -> stale, must be discarded.
        val applyA = guard.isCurrent("call-1", number, tokenA)
        // B completes -> current, may apply.
        val applyB = guard.isCurrent("call-1", number, tokenB)

        assertFalse("late completion A must be discarded", applyA)
        assertTrue("current completion B must apply", applyB)
    }

    @Test
    fun applyGateAllowsOnlyWhenEveryConditionHolds() {
        assertTrue(
            shouldApplyLookupResult(
                isCurrent = true,
                hasPermission = true,
                allowsLookup = true,
                currentNumber = "+15550001",
                queriedNumber = "+15550001",
            )
        )
    }

    @Test
    fun applyGateDiscardsWhenAnySingleConditionFails() {
        val number = "+15550001"
        // Stale generation.
        assertFalse(shouldApplyLookupResult(false, true, true, number, number))
        // Contacts permission lost by completion time.
        assertFalse(shouldApplyLookupResult(true, false, true, number, number))
        // Presentation no longer allows a lookup (allowed->restricted).
        assertFalse(shouldApplyLookupResult(true, true, false, number, number))
        // Call now carries a different number than the one queried.
        assertFalse(shouldApplyLookupResult(true, true, true, "+15550002", number))
        // Blank current number never matches a queried completion.
        assertFalse(shouldApplyLookupResult(true, true, true, "", number))
    }

    @Test
    fun slowCompletionAfterTeardownStaysDiscardedWhenKeyIsReused() {
        val guard = CallerIdentityLookupGuard()
        val number = "+15550001"

        // Slow lookup starts, then the service is torn down mid-flight.
        val slowToken = guard.begin("call-1", number)
        guard.invalidateAll()
        assertFalse(guard.isCurrent("call-1", number, slowToken))

        // A later call reuses the same key/number: the pre-teardown token
        // must stay discarded; only the fresh generation may apply.
        val freshToken = guard.begin("call-1", number)
        assertFalse(guard.isCurrent("call-1", number, slowToken))
        assertTrue(guard.isCurrent("call-1", number, freshToken))
    }
}
