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
        val register = src.indexOf("fun registerObserverOnce()", start)
        assertTrue(
            "registration must be gated and deferred until the role is held",
            gate > start && observer > start && register > observer &&
                src.indexOf("registerObserverOnce()", gate) > gate,
        )
        val recheck = src.indexOf("if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return", start)
        val fire = src.indexOf("onChange()", recheck)
        assertTrue(
            "a change after role loss must be dropped before it reads the provider",
            recheck > observer && fire > recheck,
        )
    }

    @Test
    fun lostRoleAtStartWatchesForRegainInsteadOfDeadNoOp() {
        val src = readSource("ProofCarrierSmsHistorySupport.kt")
        val start = src.indexOf("fun startObserving(")
        val body = src.substring(start, src.indexOf("override fun mmsAccessHeld", start))
        assertTrue(
            "regain must be watched via the role-changed broadcast",
            body.contains("ACTION_DEFAULT_SMS_PACKAGE_CHANGED"),
        )
        assertTrue(
            "the watcher registers the observer when the role returns",
            body.contains("ContextCompat.registerReceiver") && body.contains("registerObserverOnce()"),
        )
        assertTrue(
            "closing unregisters both watcher and observer",
            body.contains("unregisterReceiver") && body.contains("unregisterContentObserver"),
        )
    }
}
