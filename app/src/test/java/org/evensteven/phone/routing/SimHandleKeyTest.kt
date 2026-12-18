package org.evensteven.phone.routing

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.resolveLegacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #28: versioned full-identity SIM keys (`sim2:` length-prefixed),
 * distinct legacy (`sim:`) parsing with unique-only resolution, and the
 * pure explicit-handle matcher. Plain JUnit, no Android types.
 */
class SimHandleKeyTest {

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

    // ------------------------------------------------------------------ v2 keys

    @Test
    fun v2RoundTripsAdversarialValues() {
        val adversarialIds = listOf(
            "a|b",
            "sim2:x",
            "sim2:3:abc2:de1:f1:0",
            "a:b/c",
            "line\nbreak",
            "tab\there",
            "unicode-☃-é-𝄞",
            " ",
            "0",
            "3:abc",
            ":leadingcolon",
            "trailing:",
            "sim:|fake",
            ""
        )
        for (id in adversarialIds) {
            val value = sim(handleId = id)
            assertTrue(value.storageKey.startsWith("sim2:"))
            assertEquals("round-trip failed for id <$id>", value, CallLineId.fromStorageKey(value.storageKey))
        }
        // Adversarial package/class values round-trip too (length-prefixed, not split).
        val wild = sim(packageName = "pkg|evil\n", className = "Cls:Something/Else", handleId = "h|1", userId = 7)
        assertEquals(wild, CallLineId.fromStorageKey(wild.storageKey))
        // Canonical example: Sim("abc", "de", "f", 0).
        assertEquals("sim2:3:abc2:de1:f1:0", sim("abc", "de", "f", 0).storageKey)
    }

    @Test
    fun v2KeysDifferByEveryComponent() {
        val base = sim()
        assertNotEquals(base.storageKey, sim(packageName = "com.other.phone").storageKey)
        assertNotEquals(base.storageKey, sim(className = "com.android.phone.OtherService").storageKey)
        assertNotEquals(base.storageKey, sim(handleId = "sim_sub_2").storageKey)
        assertNotEquals(base.storageKey, sim(userId = 10).storageKey)
        assertNotEquals(base, sim(packageName = "com.other.phone"))
        assertNotEquals(base, sim(userId = 10))
    }

    @Test
    fun v2StrictParseRejectsMalformed() {
        val valid = sim("abc", "de", "f", 0).storageKey
        val malformed = listOf(
            "sim2:",
            valid.dropLast(1),
            valid + "x",
            valid + "0:",
            "sim2:x:abc2:de1:f1:0",
            "sim2:-1:a2:de1:f1:0",
            "sim2:03:abc2:de1:f1:0",
            "sim2:999999999999999999999:abc2:de1:f1:0",
            "sim2:99:abc2:de1:f1:0",
            "sim2:3abc2:de1:f1:0",
            "sim2:3:abc2:de1:f1:x",
            "sim2:3:abc2:de1:f2:-1",
            "sim2:3:abc2:de1:f2:00",
            "sim2:3:abc2:de1:f"
        )
        for (raw in malformed) {
            assertNull("expected null for <$raw>", CallLineId.fromStorageKey(raw))
        }
    }

    // ------------------------------------------------------------- legacy keys

    @Test
    fun legacyParsesDistinctAndIsNeverUpgraded() {
        val raw = "sim:com.android.phone.TelephonyConnectionService|sim_sub_1"
        val parsed = CallLineId.fromStorageKey(raw)
        assertTrue(parsed is CallLineId.LegacySim)
        val legacy = parsed as CallLineId.LegacySim
        assertEquals(raw, legacy.storageKey)
        assertEquals(
            legacy,
            CallLineId.fromStorageKey(CallLineId.LegacySim(
                "com.android.phone.TelephonyConnectionService", "sim_sub_1"
            ).storageKey)
        )
        // Same class+id as a full v2 identity is a different value with a different key.
        val full = sim()
        assertNotEquals(full, legacy)
        assertNotEquals(full.storageKey, legacy.storageKey)
        assertTrue(full.storageKey.startsWith("sim2:"))
        // Legacy malformed forms are still rejected.
        assertNull(CallLineId.fromStorageKey("sim:"))
        assertNull(CallLineId.fromStorageKey("sim:|id"))
        assertNull(CallLineId.fromStorageKey("sim:comp|"))
    }

    @Test
    fun sipKeysAreUntouched() {
        assertEquals("sip:acc-1", CallLineId.Sip("acc-1").storageKey)
        assertEquals(CallLineId.Sip("acc-1"), CallLineId.fromStorageKey("sip:acc-1"))
        assertNull(CallLineId.fromStorageKey("sip:"))
    }

    // ------------------------------------------------------- legacy resolution

    @Test
    fun legacyResolvesOnlyWhenUnique() {
        val only = sim(packageName = "com.other.phone", userId = 3)
        val unrelated = sim(packageName = "com.example", className = "com.example.Other", handleId = "other")
        val candidates = listOf(only, unrelated)
        assertEquals(only, resolveLegacy(only.componentClassName, only.handleId, candidates))
        assertEquals(
            only,
            resolveLegacy(
                CallLineId.LegacySim(only.componentClassName, only.handleId),
                candidates
            )
        )
        assertEquals(only, resolveLegacy(only.componentClassName, only.handleId, candidates.reversed()))
    }

    @Test
    fun legacyTwoMatchesResolveNullInEitherOrder() {
        val a = sim(packageName = "com.one.phone")
        val b = sim(packageName = "com.two.phone", userId = 10)
        val candidates = listOf(a, b)
        assertNull(resolveLegacy(a.componentClassName, a.handleId, candidates))
        assertNull(resolveLegacy(a.componentClassName, a.handleId, candidates.reversed()))
        assertNull(
            resolveLegacy(
                CallLineId.LegacySim(a.componentClassName, a.handleId),
                candidates.reversed()
            )
        )
    }

    @Test
    fun legacyZeroMatchesResolveNull() {
        val candidates = listOf(sim(handleId = "present"))
        assertNull(resolveLegacy("com.android.phone.TelephonyConnectionService", "absent", candidates))
        assertNull(resolveLegacy("com.android.phone.TelephonyConnectionService", "absent", emptyList()))
    }

    // -------------------------------------------------------- explicit matcher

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
    @Test
    fun userIdParsesHandleToStringForms() {
        assertEquals(0, userIdFromHandleString("UserHandle{0}"))
        assertEquals(10, userIdFromHandleString("UserHandle{10}"))
        assertEquals(3, userIdFromHandleString("  UserHandle{3}  "))
    }

    @Test
    fun userIdUnparseableYieldsMinusOne() {
        assertEquals(-1, userIdFromHandleString(""))
        assertEquals(-1, userIdFromHandleString("garbage"))
        assertEquals(-1, userIdFromHandleString("UserHandle{}"))
        assertEquals(-1, userIdFromHandleString("UserHandle{0}extra"))
        assertEquals(-1, userIdFromHandleString("UserHandle{-1}"))
    }

    // ------------------------------------------------ RoutingSnapshot.findSim legacy resolution (#28)

    private fun routingLine(id: CallLineId.Sim) =
        SimRoutingLine(storageKey = id.storageKey, handleId = id.handleId)

    @Test
    fun findSimExactV2KeyStillMatches() {
        val current = sim()
        val snapshot = RoutingSnapshot(sims = listOf(routingLine(current)), sips = emptyList())
        assertEquals(current.storageKey, snapshot.findSim(current.storageKey)?.storageKey)
    }

    @Test
    fun findSimLegacyKeyResolvesOnlyWhenUnique() {
        val current = sim()
        val other = sim(packageName = "com.example.carrier")
        val legacyKey = CallLineId.LegacySim(current.componentClassName, current.handleId).storageKey
        val unique = RoutingSnapshot(sims = listOf(routingLine(current)), sips = emptyList())
        assertEquals(current.storageKey, unique.findSim(legacyKey)?.storageKey)

        val ambiguous = RoutingSnapshot(
            sims = listOf(routingLine(current), routingLine(other)),
            sips = emptyList()
        )
        assertNull(ambiguous.findSim(legacyKey))

        // Absent means no candidate shares the legacy class+handleId. A line
        // differing only by package DOES resolve (legacy keys carry no package,
        // so class+id uniqueness is the whole rule) — pinned above by `unique`
        // vs `ambiguous`; here the handle differs, so nothing matches.
        val absent = RoutingSnapshot(
            sims = listOf(routingLine(sim(handleId = "sim_sub_9"))),
            sips = emptyList()
        )
        assertNull(absent.findSim(legacyKey))
    }

    @Test
    fun availableLinesFindSimDuplicateExactIdResolvesNull() {
        val current = sim()
        val first = SimLineDescriptor(id = current, slotIndex = 0, systemLabel = "SIM 1")
        val duplicate = SimLineDescriptor(id = current, slotIndex = 1, systemLabel = "SIM 2")
        val ambiguous = AvailableLinesSnapshot(sims = listOf(first, duplicate), sips = emptyList())
        assertNull(ambiguous.findSim(current))

        val unique = AvailableLinesSnapshot(sims = listOf(first), sips = emptyList())
        assertEquals(first, unique.findSim(current))
        assertNull(unique.findSim(sim(handleId = "absent")))
    }

    @Test
    fun findSimDuplicateExactKeysStillResolveToNull() {
        val current = sim()
        val snapshot = RoutingSnapshot(
            sims = listOf(routingLine(current), routingLine(current)),
            sips = emptyList()
        )
        assertNull(snapshot.findSim(current.storageKey))
    }

}
