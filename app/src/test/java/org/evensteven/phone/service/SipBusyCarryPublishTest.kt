package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 G2c repair: busy carry seam pins.
 *
 * Behavioral contract (verified by the seam's shape, not by a full UCC drive,
 * since UnifiedCallCoordinator requires an Android Context):
 *  - registered-conn busy end -> conn.markDisconnected(...) runs once, publishing
 *    a chain with sipStatus=486, telecomLabel="SIP 486", telecomCode=REMOTE(3),
 *    endedAtMs>0.
 *  - conn==null never-registered busy end -> carry publishes the same chain
 *    exactly once via reportCallFailure(CauseChain(...)).
 *  - late duplicate end for an already-cleared key -> no second publish, gated
 *    by endedSipCallKeys captured before the tombstone add.
 *
 * These pins are source-inspection (per the existing *WiringTest style) because
 * UCC cannot be instantiated on the JVM host without Android context.
 */
class SipBusyCarryPublishTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    @Test
    fun tombstone_capturesAlreadyEndedBeforeAdd() {
        assertTrue(
            "must capture alreadyEnded before the tombstone add",
            coordinator.contains("val alreadyEnded = endedSipCallKeys.contains(callKey)")
        )
        val idxAlready = coordinator.indexOf("val alreadyEnded = endedSipCallKeys.contains(callKey)")
        val idxAdd = coordinator.indexOf("if (callKey.isNotBlank()) endedSipCallKeys.add(callKey)")
        assertTrue("alreadyEnded capture must precede the add", idxAlready in 0 until idxAdd)
    }

    @Test
    fun carry_gatedByAlreadyEndedAndPendingEndNull() {
        assertTrue(
            "carry branch must be gated on pendingEnd == null, !alreadyEnded and a tracked call",
            coordinator.contains("else if (pendingEnd == null && !alreadyEnded && endedInfo != null)")
        )
    }

    @Test
    fun carry_publishesBusyChainWithSipStatusFinalOnly() {
        // Only the carry branch, without comments: the same text occurs
        // elsewhere in the file and must not satisfy these pins.
        val carry = body(
            coordinator,
            "else if (pendingEnd == null && !alreadyEnded && endedInfo != null)",
            "val secondaryInfo = _sipSecondaryLeg.value"
        ).lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertTrue(
            "carry must publish via reportCallFailure(CauseChain(...))",
            carry.contains("reportCallFailure(") && carry.contains("CauseChain(")
        )
        assertTrue(
            "carry sipStatus must be endReason.code.takeIf { endReason.isFinalResponse } (E3)",
            carry.contains("sipStatus = endReason.code.takeIf { endReason.isFinalResponse }")
        )
        assertTrue(
            "carry telecomLabel must forward telecomText.label (\"SIP 486\")",
            carry.contains("telecomLabel = telecomText.label")
        )
        assertTrue(
            "carry telecomCode must forward cause (REMOTE)",
            carry.contains("telecomCode = cause")
        )
        assertTrue(
            "carry must stamp endedAtMs",
            carry.contains("endedAtMs = System.currentTimeMillis()")
        )
    }

    @Test
    fun registeredConnPath_keepsMarkDisconnected() {
        val block = body(
            coordinator,
            "val conn = sipConnections.remove(callKey)",
            "val secondaryInfo = _sipSecondaryLeg.value"
        )
        assertTrue("registered-conn path must call markDisconnected", block.contains("conn.markDisconnected("))
        assertTrue(
            "markDisconnected must keep label/description/reason from telecomText",
            block.contains("label = telecomText.label") &&
                block.contains("description = telecomText.description") &&
                block.contains("reason = telecomText.reason")
        )
    }

    @Test
    fun carry_comment_statesRealTriggerNotRace() {
        assertTrue("comment must mention conn==null never-registered paths", coordinator.contains("conn==null paths"))
        assertTrue("comment must mention remove-null trigger", coordinator.contains("remove(callKey) is null forever"))
        // E1: drop race wording
        assertTrue(
            "comment must state onCreated fires synchronously (no race)",
            coordinator.contains("invoke onCreated synchronously inside makeCall")
        )
    }
}