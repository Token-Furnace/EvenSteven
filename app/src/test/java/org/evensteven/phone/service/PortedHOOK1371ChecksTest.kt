package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1371 ported unique behavior checks (merge 13:40Z guidance, HOOK1371 seam +
 * SipLineLabelSnapshot-relevant assertions), adapted to this head's hook name
 * [onIncomingCallRefusedBeforeNotify]. Only relevant assertions that the
 * existing pins do not already cover; no duplicate or conflicting pins, and no
 * throwaway probe (HOOK1371) may remain anywhere.
 */
class PortedHOOK1371ChecksTest {
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative"),
        File("../app/src/main/java/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    private fun moduleSource(module: String, relative: String): String = listOf(
        File("../$module/src/main/kotlin/org/evensteven/phone/$relative"),
        File("$module/src/main/kotlin/org/evensteven/phone/$relative"),
        File("$module/src/main/kotlin/org/evensteven/phone/$relative"),
        File("../../$module/src/main/kotlin/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    private val engineSource: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    @Test
    fun hookSeamListenerCarriesDisplayNameFlag() {
        val sip = moduleSource("sip-api", "sip/SipEngine.kt")
        val decl = sip.substringAfter("fun onIncomingCallRefusedBeforeNotify(")
            .substringBefore("fun onSipMessageReceived(")
        assertTrue("hook declares hasDisplayName", decl.contains("hasDisplayName: Boolean"))
    }

    @Test
    fun hookSeamEngineHoldsLiveCallGateForWidenedRefusals() {
        assertTrue("engine gates widened refusals on a live call", engineSource.contains("core.calls.isNotEmpty()"))
        assertFalse("no throwaway probe left behind in the engine", engineSource.contains("HOOK1371"))
    }

    @Test
    fun hookSeamNoThrowawayProbeAnywhere() {
        val coord = mainSource("service/UnifiedCallCoordinator.kt")
        assertFalse("no throwaway probe in the coordinator", coord.contains("HOOK1371"))
        val sip = moduleSource("sip-api", "sip/SipEngine.kt")
        assertFalse("no throwaway probe in sip-api", sip.contains("HOOK1371"))
        val binding = moduleSource("sip-api", "sip/EngineBinding.kt")
        assertFalse("no throwaway probe in EngineBinding", binding.contains("HOOK1371"))
    }

    @Test
    fun sipLineLabelSnapshotRelevantEarlyRefusedRowStaysLineNeutral() {
        val coord = mainSource("service/UnifiedCallCoordinator.kt")
        val hook = coord.substringAfter("override fun onIncomingCallRefusedBeforeNotify(")
            .substringBefore("override fun onCallRinging(")
        // The unbindable early-refused row keeps a neutral SIP line and no
        // account key; the shared row helper carries the snapshot-label rules.
        assertTrue("unbindable row routes neutral SIP line", hook.contains("lineLabel = \"SIP\""))
        assertTrue("unbindable row keeps no account key", hook.contains("accountKey = null"))
        assertTrue("unbindable row dedupes by callId before recording", hook.contains("recordedBusyDeclinedCallIds.add(callId)"))
    }
}
