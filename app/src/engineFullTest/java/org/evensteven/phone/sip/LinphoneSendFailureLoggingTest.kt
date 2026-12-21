package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pin for `LinphoneEngine.sendSipMessage`
 * (proposed test 15 in the lead hunt, suspect S6): every refusal on the
 * Linphone send path (empty body, invalid target, bad peer address, no
 * account identity, no chat room) previously returned a bare null with
 * no log, leaving the coordinator with only its generic offline error.
 * Each refusal must now log its category (never the target/body) via
 * the engine `log()` seam before returning null.
 *
 * Source pin (repo precedent: EngineSwitchSynchronizationTest) because
 * `LinphoneEngine` drives the native Linphone SDK and has no host-JVM
 * behavioural harness in this source set; the behavioural sibling for
 * the baresip adapter is
 * `BaresipSipEngineTest.sendSipMessageInvalidTargetIsLoggedBeforeNull`.
 */
class LinphoneSendFailureLoggingTest {

    private val source: String = listOf(
        // #22: LinphoneEngine lives in :engine-linphone now.
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun sendSipMessageWindow(): String {
        val start = source.indexOf("override fun sendSipMessage(")
        assertTrue("missing LinphoneEngine.sendSipMessage", start >= 0)
        // The next top-level (4-space indented) override after
        // sendSipMessage ends this window — the inner ChatMessage listener
        // overrides sit deeper; fall back to a bounded slice otherwise.
        val nextOverride = source.indexOf("\n    override fun ", start + 10)
        val from = start
        val to = if (nextOverride > start) nextOverride else minOf(source.length, from + 4000)
        return source.substring(from, to)
    }

    @Test
    fun engineSendRefusalIsLoggedBeforeNull() {
        val window = sendSipMessageWindow()
        for (category in listOf(
            "SIP MESSAGE blocked: empty body",
            "SIP MESSAGE blocked: invalid target",
            "SIP MESSAGE blocked: bad peer address",
            "SIP MESSAGE blocked: no account identity",
            "SIP MESSAGE blocked: no chat room",
        )) {
            assertTrue(
                "sendSipMessage refusal '$category' must be logged before returning null",
                window.contains(category)
            )
            val at = window.indexOf(category)
            assertTrue(
                "the '$category' refusal must be followed by a null return",
                window.substring(at).contains("return null")
            )
        }
        assertTrue(
            "no silent '?: return null' refusal may remain on the Linphone send path",
            !window.contains("?: return null")
        )
    }
}
