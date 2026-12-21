package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755 ccpump defect 1 (PR #758): the app supplies one shared
 * [SipDiagnostics] through [SipEngineFactoryContext], but neither production
 * factory forwarded it to the engine it constructs, so every engine-side
 * record was silently dropped in a real build while direct-construction
 * tests stayed green. This source-contract pin (precedent:
 * ConferenceCapabilityContractTest) fails if either factory stops forwarding
 * `context.diagnostics` to its engine.
 */
class DiagnosticsFactoryForwardingContractTest {

    private fun source(relative: String): String =
        listOf(File(relative), File("app/$relative"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error("source not found: $relative")

    @Test
    fun bothProductionFactoriesForwardTheSharedRecorder() {
        val linphone = source(
            "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt",
        )
        assertTrue(
            "Linphone factory must forward context.diagnostics",
            linphone.contains("diagnostics = context.diagnostics"),
        )

        val baresip = source(
            "src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt",
        )
        assertTrue(
            "Baresip factory must forward context.diagnostics",
            baresip.contains("diagnostics = context.diagnostics"),
        )
    }
}
