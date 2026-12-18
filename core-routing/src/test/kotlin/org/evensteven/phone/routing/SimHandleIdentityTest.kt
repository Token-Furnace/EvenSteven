package org.evensteven.phone.routing

import org.evensteven.phone.model.CallLineId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Pure explicit-SIM matcher tests (#14), moved with [matchExplicit] from
 * app `SimHandleKeyTest`. No Android or SIP SDK types.
 */
class SimHandleIdentityTest {

    private fun sim(
        packageName: String = "com.android.phone",
        className: String = "com.android.phone.TelephonyConnectionService",
        handleId: String = "sim_sub_1",
        userId: Int = 0
    ) = CallLineId.Sim(
        packageName = packageName,
        componentClassName = className,
        handleId = handleId,
        userId = userId
    )

    @Test
    fun explicitExactProceedsAndIsOrderInvariant() {
        val explicit = sim()
        val other = sim(packageName = "com.other.phone", handleId = "other")
        val candidates = listOf(other, explicit)
        assertEquals(ExplicitSimMatch.Exact(explicit), matchExplicit(explicit, candidates))
        assertEquals(ExplicitSimMatch.Exact(explicit), matchExplicit(explicit, candidates.reversed()))
    }

    @Test
    fun explicitSameClassAndIdDifferentPackageIsWrongProfile() {
        val explicit = sim()
        val wrongPackage = sim(packageName = "com.other.phone")
        val unrelated = sim(packageName = "com.example", className = "com.example.Other", handleId = "other")
        assertEquals(
            ExplicitSimMatch.WrongProfile,
            matchExplicit(explicit, listOf(wrongPackage, unrelated))
        )
        assertEquals(
            ExplicitSimMatch.WrongProfile,
            matchExplicit(explicit, listOf(unrelated, wrongPackage))
        )
    }

    @Test
    fun explicitSameClassAndIdDifferentUserIsWrongProfile() {
        val explicit = sim(userId = 0)
        val wrongUser = sim(userId = 10)
        assertEquals(ExplicitSimMatch.WrongProfile, matchExplicit(explicit, listOf(wrongUser)))
        assertEquals(ExplicitSimMatch.WrongProfile, matchExplicit(explicit, listOf(wrongUser, sim(handleId = "zzz"))))
    }

    @Test
    fun explicitAmbiguousExactMatchesAreRejected() {
        val explicit = sim()
        val candidates = listOf(explicit, explicit.copy())
        assertEquals(ExplicitSimMatch.Ambiguous, matchExplicit(explicit, candidates))
        assertEquals(ExplicitSimMatch.Ambiguous, matchExplicit(explicit, candidates.reversed()))
    }

    @Test
    fun explicitMissingWhenNoClassAndIdCollision() {
        val explicit = sim()
        assertEquals(ExplicitSimMatch.Missing, matchExplicit(explicit, emptyList()))
        assertEquals(
            ExplicitSimMatch.Missing,
            matchExplicit(explicit, listOf(sim(handleId = "sim_sub_9"), sim(className = "com.example.Other")))
        )
        // False results must never look like a proceedable exact match.
        assertFalse(matchExplicit(explicit, emptyList()) is ExplicitSimMatch.Exact)
    }
}
