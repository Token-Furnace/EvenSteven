package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUDIT Q7: provider observation stops when the SMS role is lost.
 * Plain wiring pins (no Robolectric in this repo; precedent
 * [SmsRefusedNoticeWiringTest]): no observer is registered without the
 * role, and an already-registered observer drops a change at once when
 * the role is gone instead of reading the provider.
 */
class SmsRoleGateAccessTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun observingIsRoleGatedAtStartAndOnChange() {
        val src = readSource("ProofCarrierSmsHistorySupport.kt")
        val start = src.indexOf("fun startObserving(")
        assertTrue("startObserving must exist", start >= 0)
        val gate = src.indexOf("val heldAtStart = runCatching { AndroidSmsRoleGate(context).isSmsRoleHeld() }", start)
        val observer = src.indexOf("val observer = object", start)
        val registerSites = src.split("\n").count { it.contains("state.registerObservers(observer)") }
        assertTrue(
            "registration must be gated by role-held and deferred until held (sites=$registerSites)",
            observer > start && gate > observer && registerSites >= 2,
        )
        val recheck = src.indexOf("if (!AndroidSmsRoleGate(context).isSmsRoleHeld())", start)
        val fire = src.indexOf("onChange()", recheck)
        assertTrue(
            "role loss detaches the observer before it reads the provider",
            recheck > observer && fire > recheck,
        )
    }

    @Test
    fun lostRoleAtStartWatchesForRegainInsteadOfDeadNoOp() {
        val state = readSource("ProofObservingState.kt")
        assertTrue(
            "regain must be watched via the role-changed broadcast",
            state.contains("ACTION_DEFAULT_SMS_PACKAGE_CHANGED"),
        )
        assertTrue(
            "the watcher registers the observer when the role returns",
            state.contains("ContextCompat.registerReceiver") && state.contains("registerObservers"),
        )
        assertTrue(
            "role loss detaches and closing unregisters both",
            state.contains("detachObserver") && state.contains("unregisterContentObserver"),
        )
    }
}
