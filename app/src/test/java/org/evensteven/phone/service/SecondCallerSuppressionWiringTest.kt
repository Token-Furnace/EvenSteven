package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1371: a second incoming call from an endpoint that already has a live call
 * must not be dropped silently before `onIncomingCall`. The engine reports it
 * through `onIncomingCallSuppressed` and the coordinator routes it through the
 * same busy-decline recorder (one Recents row + per-caller missed notice).
 *
 * The coordinator needs Android services at runtime, so the wiring is pinned on
 * the source (precedent: BusyDeclinedCallWiringTest). The pure ownership
 * decision itself is covered by CallOwnershipTest#sameObjectIsSameCall,
 * #reusedPointerWithBlankCallIdIsSecondCall, #differentCallIdWithReusedPointerIsSecondCall
 * and #sameCallIdButDifferentEndpointIsSecondCall.
 *
 * RED on base: `incomingCallOwnership`, `onIncomingCallSuppressed` and the
 * engine branch do not exist, so the source assertions fail.
 */
class SecondCallerSuppressionWiringTest {
    private fun firstExisting(vararg files: File): String =
        files.first { it.exists() }.readText()

    private fun mainSource(relative: String): String = firstExisting(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative"),
        File("repo/app/src/main/java/org/evensteven/phone/$relative")
    )

    private val engine = firstExisting(
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("repo/engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
    )
    private val coordinator = mainSource("service/UnifiedCallCoordinator.kt")
    private val api: String = firstExisting(
        File("sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt"),
        File("../sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt"),
        File("repo/sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt"),
        File("../../sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt")
    )

    private fun incomingBranch(): String =
        engine.substringAfter("Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {")
            .substringBefore("Call.State.OutgoingRinging ->")

    @Test
    fun engineClassifiesOwnershipAndReportsSecondCallInsteadOfSilentReturn() {
        val branch = incomingBranch()
        assertTrue(
            "IncomingReceived must run the ownership classifier",
            branch.contains("incomingCallOwnership(")
        )
        assertTrue(
            "non-same calls must be reported as suppressed",
            branch.contains("onIncomingCallSuppressed(")
        )
        val sameCheck = branch.indexOf("IncomingCallOwnership.SAME_CALL")
        val suppressed = branch.indexOf("onIncomingCallSuppressed(")
        assertTrue(
            "the SAME_CALL check must precede the suppressed report " +
                "(sameCheck=$sameCheck suppressed=$suppressed)",
            sameCheck in 0 until suppressed
        )
        // The non-same path must not return before reporting: after the
        // suppressed call there is no bare early return for that path.
        val afterReport = branch.substring(suppressed)
        assertTrue(
            "the suppressed path must decline and return after reporting",
            afterReport.contains("call.decline(Reason.Busy)") &&
                afterReport.indexOf("call.decline(Reason.Busy)") < afterReport.indexOf("return")
        )
    }

    @Test
    fun coordinatorRoutesSuppressedRefusalThroughTheBusyDeclineRecorder() {
        val handler = coordinator.substringAfter("override fun onIncomingCallSuppressed(")
            .substringBefore("override fun onCallRinging(")
        assertEquals(
            "suppressed refusal must be recorded exactly once",
            1, Regex("recordBusyDeclinedCall\\(").findAll(handler).count()
        )
        assertTrue("suppressed refusal must log", handler.contains("onSipLog("))
    }

    @Test
    fun busyRecorderProducesOneRowAndOneConditionalNotice() {
        val recorder = coordinator.substringAfter("private fun recordBusyDeclinedCall(")
            .substringBefore("override fun onIncomingRejected(")
        assertEquals(
            "recordBusyDeclinedCall records exactly one row",
            1, Regex("addSipCallRecord\\(").findAll(recorder).count()
        )
        val record = recorder.indexOf("addSipCallRecord(")
        val notice = recorder.indexOf("showMissedCallNotification(")
        assertTrue("row before notice", record in 0 until notice)
        assertTrue("notice gated by notifyMissed", recorder.contains("if (notifyMissed)"))
    }

    @Test
    fun listenerDeclaresTheSuppressedCallbackWithANoOpDefault() {
        assertTrue("sip-api SipEngine.kt not found", api.isNotBlank())
        val fn = api.substringAfter("fun onIncomingCallSuppressed(")
            .substringBefore("fun onCallRinging(")
        assertTrue("callback must default to a no-op", fn.contains(") = Unit"))
        assertTrue(
            "callback must carry the refused caller identity",
            fn.contains("accountId: String") && fn.contains("number: String") &&
                fn.contains("name: String") && fn.contains("reason: String")
        )
    }
}