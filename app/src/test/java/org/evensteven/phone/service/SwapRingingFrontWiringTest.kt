package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1050 wiring pins (source-order style of BluetoothPreselectWiringTest):
 * with both legs ringing, Swap must flip the front call ONLY — it must
 * never issue a hold/resume (resuming a ringing SIP leg answers it).
 * The flip branch records the secondary leg as the ringing front; the
 * composer honors it only while both legs still ring.
 */
class SwapRingingFrontWiringTest {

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
    fun flipBranch_recordsFrontWithoutHoldOrResume() {
        val swapFn = body(
            coordinator,
            "fun swapCalls() {",
            "\n    /**\n     * Issue #59 participant control:"
        )
        val flipBranch = swapFn
            .substringAfter("SwapAction.FLIP_RINGING_FRONT ->")
            .substringBefore("SwapAction.NONE ->")
        assertTrue(
            "flip branch must record the secondary leg as ringing front",
            flipBranch.contains("ringingFrontCallId.value = secondary.callId")
        )
        assertFalse(
            "flip branch must never hold/resume (that would answer a ringing leg)",
            flipBranch.contains("setSipHold(")
        )
        assertFalse(
            "flip branch must never toggle cellular hold",
            flipBranch.contains("toggleHold()")
        )
    }

    @Test
    fun combine_feedsRingingFrontIntoComposer() {
        assertTrue(
            "callState combine must include the ringing-front flow",
            coordinator.contains("ringingFrontCallId\n    ) { cellSnap, sipCall, sipSecondary, ringingFront ->") ||
                coordinator.contains("ringingFrontCallId = ringingFront")
        )
        assertTrue(
            "composer must receive the ringing front id",
            coordinator.contains("ringingFrontCallId = ringingFront")
        )
    }
}
