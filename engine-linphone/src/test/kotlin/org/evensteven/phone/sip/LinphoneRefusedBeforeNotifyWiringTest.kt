package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1371: when liblinphone refuses a second incoming INVITE before it ever
 * surfaces as IncomingReceived (core-level busy/duplicated-call reject: the app
 * never got a call-state callback), the engine must report the refusal through
 * the listener so the coordinator can record a missed-call trace.
 *
 * A liblinphone Core cannot be constructed in a host JVM unit test, so this pins
 * the engine source wiring (repo precedent: [LinphoneIncomingPlaceholderTest]).
 */
class LinphoneRefusedBeforeNotifyWiringTest {

    private val source: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    @Test
    fun engineDeclaresARefusedBeforeNotifyReportPath() {
        // The engine must have a dedicated path (method or clearly named hook) that
        // reports a core-refused incoming call to the listener. The implement seat
        // may name the private helper differently, but it must invoke the listener
        // callback.
        assertTrue(
            "engine must forward a refused-before-notify event to the listener",
            source.contains("onIncomingCallRefusedBeforeNotify(")
        )
    }

    @Test
    fun refusedBeforeNotifyForwardCarriesIdentityAndAccount() {
        val callSite = source.substringAfter("onIncomingCallRefusedBeforeNotify(").substringBefore(")")
        assertTrue("forward must carry callKey", callSite.contains("key") || callSite.contains("callKey") || callSite.contains("callId"))
        assertTrue("forward must carry accountId", callSite.contains("account"))
        assertTrue("forward must carry number", callSite.contains("number"))
        assertTrue("forward must carry name", callSite.contains("name"))
    }

    @Test
    fun engineHooksACoreLevelIncomingRefusalSignal() {
        // The bug: liblinphone declines at core level (no IncomingReceived). The fix
        // must hook a core-level signal, not only the per-call IncomingReceived path.
        // Accept either a CoreListener onCallReceived override that reports a refused
        // case, or a dedicated helper invoked from the core listener.
        val hasCoreHook =
            source.contains("override fun onCallReceived(") ||
            source.contains("fun onCallReceived(") ||
            source.contains("onIncomingCallReceived") ||
            source.contains("override fun onCallLogUpdated(")
        assertTrue(
            "engine must hook a core-level incoming-call signal (e.g. CoreListener.onCallReceived) " +
                "so a refusal that never reaches IncomingReceived is still reported",
            hasCoreHook
        )
    }

    @Test
    fun busyRefusalIsGatedToBusyForIncomingSet() {
        // The hook must not record calls outside the busy-for-incoming refusal set.
        // Pin that the engine consults the same busy predicate / active-call guard
        // before reporting (so a normal first incoming call is never reported).
        val start = source.indexOf("private fun handleCallLogUpdated(")
        val hookWindow = if (start < 0) "" else {
            val from = start + "private fun handleCallLogUpdated(".length
            val end = source.indexOf("\n    private fun ", from)
            source.substring(from, if (end < 0) source.length else end)
        }
        assertTrue(
            "engine must gate the refused-before-notify report on the busy/active-call condition",
            hookWindow.contains("isBusyForIncoming") ||
                hookWindow.contains("activeCall") ||
                hookWindow.contains("calls.isNotEmpty()") ||
                hookWindow.contains("calls.size") ||
                hookWindow.contains("Reason.Busy") ||
                hookWindow.contains("486")
        )
    }

    @Test
    fun appDeclinedIncomingReceivedPathStillDeclinesInPlace() {
        // Control: the existing onIncomingCall busy-decline inside the
        // IncomingReceived handler (app-side decline) must remain — the new hook is
        // additive for the core-refused case and must not replace this path.
        val incomingWindow = run {
            val start = source.indexOf("Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {")
            val end = source.indexOf("Call.State.OutgoingRinging ->", start)
            if (start >= 0 && end > start) source.substring(start, end) else source
        }
        // The IncomingReceived handler still routes real incoming calls to
        // listener.onIncomingCall (the coordinator decides busy/decline there).
        assertTrue(incomingWindow.contains("listener.onIncomingCall("))
    }
}
