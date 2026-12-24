package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1160 wiring pin: the user-picked-route flag is set ONLY on the
 * coordinator's public selectAudioRoute entry (tile/chooser), never on
 * the internal selectSipAudioRoute dispatch path (video upgrade,
 * preselect, auto moves) — otherwise the video-upgrade dispatch itself
 * would mark the call user-chosen and suppress later upgrades.
 * Source-order style of BluetoothPreselectWiringTest (the coordinator
 * has no runnable unit harness).
 */
class AudioRouteChosenByUserWiringTest {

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
    fun publicSelectAudioRoute_setsUserPickedFlagOnSipBranch() {
        val selectFn = body(
            coordinator,
            "fun selectAudioRoute(route: AudioRoute) {",
            "\n    /**\n     * Issue #749:"
        )
        val sipBranchAt = selectFn.indexOf("CallTransportType.SIP ->")
        val flagAt = selectFn.indexOf("audioRouteChosenByUser = true")
        val dispatchAt = selectFn.indexOf("selectSipAudioRoute(route)")
        assertTrue("SIP branch missing in public selectAudioRoute", sipBranchAt >= 0)
        assertTrue("user-picked flag set missing in public selectAudioRoute", flagAt >= 0)
        assertTrue("internal dispatch missing in public selectAudioRoute", dispatchAt >= 0)
        assertTrue(
            "flag must be set inside the SIP branch, before the dispatch",
            sipBranchAt < flagAt && flagAt < dispatchAt
        )
    }

    @Test
    fun internalDispatch_neverSetsUserPickedFlag() {
        val dispatchFn = body(
            coordinator,
            "private fun selectSipAudioRoute(route: AudioRoute) {",
            "\n    private fun applySipAudioRoute(route: AudioRoute) {"
        )
        assertTrue(
            "internal dispatch must not mark user-picked (upgrade/preselect/auto moves)",
            !dispatchFn.contains("audioRouteChosenByUser = true")
        )
    }
}
