package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #599 wiring pins (source-order style of BluetoothPreselectWiringTest):
 * a Telecom unmute on a SIP-only call must be decided by the artefact
 * window verdict, every artefact-causing event must stamp the window,
 * and the mute origin must track Telecom-vs-app so the window path can
 * trust a Telecom-originated mute. Pins fail loudly if the stamp sites,
 * the verdict call, or the origin bookkeeping regress.
 */
class TelecomUnmuteWindowWiringTest {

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
    fun artefactEvents_stampTheWindow() {
        // Stamp helper definition + call sites: cellular-answer funnel,
        // dial, second-call accept, SIP answer, hold/resume entry, route
        // dispatch = 6 call sites (plus the declaration).
        val stamps = coordinator.split("markTelecomMuteArtefactEvent()").size - 1
        assertTrue("expected >= 6 artefact stamp call sites, found $stamps", stamps >= 6)
        assertTrue(
            "route dispatch must stamp before dispatching to the engine",
            coordinator.contains("markTelecomMuteArtefactEvent()\n        engine?.setAudioRoute(info.callId, current)")
        )
    }

    @Test
    fun telecomMuteUpdate_usesWindowVerdictAndTracksOrigin() {
        val handler = body(
            coordinator,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean) {",
            "\n    fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {"
        )
        assertTrue(
            "unmute direction must go through the window verdict",
            handler.contains("SipCallTransitions.shouldApplyTelecomUnmute(")
        )
        assertTrue(
            "applied Telecom mute must record Telecom origin",
            handler.contains("sipMuteOriginTelecom = muted")
        )
        val toggle = body(
            coordinator,
            "private fun toggleSipMute() {",
            "\n    /**\n     * Applies an explicit SIP mute state (#599)."
        )
        assertTrue(
            "app toggle must record app origin",
            toggle.contains("sipMuteOriginTelecom = false")
        )
    }
}
