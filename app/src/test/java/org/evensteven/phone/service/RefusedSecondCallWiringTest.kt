package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1371: a SIP INVITE refused by liblinphone before the app is notified
 * (busy/duplicate-second-call path: no IncomingReceived callback) must still
 * leave a missed-call trace. The coordinator needs Android services, so the
 * contract is pinned on source (repo precedent: [BusyDeclinedCallWiringTest],
 * [org.evensteven.phone.sip.LinphoneIncomingPlaceholderTest]).
 *
 * Name note for the implement seat: this pins the contract as
 * `onIncomingCallRefusedBeforeNotify` on [org.evensteven.phone.sip.VoipEngineListener]
 * implemented by [UnifiedCallCoordinator]. If the implement seat picks a different
 * name, rename the literals here; keep the behavioural assertions identical.
 */
class RefusedSecondCallWiringTest {
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    private val coordinator = mainSource("service/UnifiedCallCoordinator.kt")
    private val listener = listOf(
        File("sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt"),
        File("../sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String {
        val s = coordinator.indexOf(start)
        assertTrue("missing section start: $start", s >= 0)
        val e = coordinator.indexOf(end, s + start.length)
        assertTrue("missing section end: $end (after $start)", e > s)
        return coordinator.substring(s, e)
    }

    // Lazy: new-contract section is absent on main (RED). Controls must not
    // fail to construct just because the hook is not implemented yet.
    private val refusedHook by lazy {
        section(
            "override fun onIncomingCallRefusedBeforeNotify(",
            "override fun onCallRinging("
        )
    }

    private val busyDecline = section(
        "Incoming SIP declined: busy (another call present)",
        "return"
    )

    // --- contract: listener declares the hook with a safe default ---

    @Test
    fun listenerDeclaresRefusedBeforeNotifyCallbackWithDefaultNoOp() {
        // A default no-op keeps existing fake/stub listeners source-compatible and
        // means engines that never fire it change no behaviour.
        assertTrue(
            "VoipEngineListener must declare onIncomingCallRefusedBeforeNotify (default no-op)",
            listener.contains("fun onIncomingCallRefusedBeforeNotify(")
        )
        // default no-op body: "= Unit" or empty default body attached to the declaration.
        val decl = listener.substringAfter("fun onIncomingCallRefusedBeforeNotify(")
            .substringBefore("fun onCallRinging(")
        assertTrue(
            "onIncomingCallRefusedBeforeNotify must have a default no-op",
            decl.contains("= Unit") || decl.contains("{ }") || decl.contains("{}")
        )
    }

    @Test
    fun listenerCallbackCarriesIdentityAndAccountBinding() {
        // The engine refuses before notify so there is no Call object at the
        // coordinator; the hook must carry enough to record an honest row.
        val decl = listener.substringAfter("fun onIncomingCallRefusedBeforeNotify(")
            .substringBefore(")")
        assertTrue(
            "must carry the dedupe key for dedupe",
            decl.contains("callKey") || decl.contains("callId")
        )
        assertTrue("must carry accountId for line binding", decl.contains("accountId"))
        assertTrue("must carry number", decl.contains("number"))
        assertTrue("must carry name", decl.contains("name"))
    }

    // --- coordinator: refused-before-notify is recorded as a missed call ---

    @Test
    fun coordinatorOverridesRefusedBeforeNotifyHook() {
        assertTrue(coordinator.contains("override fun onIncomingCallRefusedBeforeNotify("))
    }

    @Test
    fun refusedBeforeNotifyDedupesBeforeRecording() {
        // Same dedupe discipline as the app-declined busy path: the dedupe guard
        // (SIP Call-ID set, equivalent of the ended-key tombstone) runs before the
        // record call so a repeated delivery cannot log twice.
        val guard = refusedHook.indexOf("recordedBusyDeclinedCallIds")
        val record = refusedHook.indexOf("recordBusyDeclinedCall(")
        val recordInternal = refusedHook.indexOf("recordBusyDeclinedCallInternal(")
        val recordAt = if (recordInternal >= 0 && (record < 0 || recordInternal < record)) recordInternal else record
        assertTrue(
            "guard=$guard record=$recordAt",
            guard >= 0 && recordAt > guard
        )
    }

    @Test
    fun refusedBeforeNotifyReusesBusyDeclineDecisionMatrix() {
        // Reuse recordBusyDeclinedCall so screening (Reject/SilentReject -> BLOCKED
        // no notice; Apply silent -> silent reason row; WARN/TONE/fail-open -> missed
        // + notice) and account-off/no-notify rules stay identical to #1057.
        assertTrue(
            "refused-before-notify must reuse the busy-decline recording path",
            refusedHook.contains("recordBusyDeclinedCall(") ||
                refusedHook.contains("recordBusyDeclinedCallInternal(")
        )
        // It must not invent a parallel recording path that bypasses screening.
        assertFalse(
            "refused-before-notify must not write a call-log row directly (bypasses screening matrix)",
            refusedHook.contains("addSipCallRecord(")
        )
        assertFalse(
            "refused-before-notify must not post a notification directly (bypasses screening matrix)",
            refusedHook.contains("showMissedCallNotification(")
        )
    }

    @Test
    fun refusedBeforeNotifyIgnoresBlankKeyAndAlreadyTombstonedKey() {
        // Dedupe: a duplicate delivery for the same SIP Call-ID (or a key we already
        // ended/declined) must be a no-op. Mirrors the busy-decline/ended-key guards.
        assertTrue(
            "must ignore blank callKey",
            refusedHook.contains("callKey.isBlank()") ||
                refusedHook.contains("callKey.isEmpty()") ||
                refusedHook.contains("callId.isBlank()")
        )
        assertTrue(
            "must ignore already-tombstoned callKey (dedupe against late/duplicate delivery)",
            refusedHook.contains("endedSipCallKeys") || refusedHook.contains("recordedBusyDeclinedCallIds")
        )
    }

    @Test
    fun refusedBeforeNotifyDoesNotDeclineAgainOrPublishCall() {
        // The engine/SDK already refused the INVITE before notify; the coordinator
        // must only record. It must not decline a non-existent call and must not
        // publish/ring a UI call.
        assertFalse("must not decline (engine already refused)", refusedHook.contains("engine?.decline("))
        assertFalse("must not publish a ringing call", refusedHook.contains("_sipActiveCall.value ="))
        assertFalse("must not publish a ringing call", refusedHook.contains("publishIncomingSipCall("))
    }

    // --- control: existing app-declined busy path stays the same, recorded once ---

    @Test
    fun appDeclinedBusyPathStillTombstonesDeclinesThenRecordsOnce() {
        // Control (must keep working): different/second call the app itself declines
        // on IncomingReceived still follows tombstone -> decline(busy=true) -> record.
        val tombstone = busyDecline.indexOf("endedSipCallKeys.add(callKey)")
        val decline = busyDecline.indexOf("engine?.decline(callKey, busy = true)")
        val recorded = busyDecline.indexOf("recordBusyDeclinedCall(")
        assertTrue("tombstone=$tombstone decline=$decline record=$recorded", tombstone in 0 until decline)
        assertTrue("decline=$decline record=$recorded", decline in (tombstone + 1) until recorded)
        // Exactly one record in the app-declined busy branch (no double log).
        assertEquals("app-declined busy branch must record exactly once", 1,
            Regex("""recordBusyDeclinedCall\(""").findAll(busyDecline).count())
    }

    @Test
    fun appDeclinedBusyPathIsGuardedByIsBusyForIncoming() {
        // Refusal set is exactly SipCallGuards.isBusyForIncoming (busy while another
        // call up; SIM leg; silenced ringing does NOT make busy). The onIncomingCall
        // busy branch must remain gated by that predicate (not widened).
        val onIncoming = section("override fun onIncomingCall(", "override fun onIncomingRejected(")
        assertTrue(onIncoming.contains("SipCallGuards.isBusyForIncoming("))
        // The silenced-ringing exception must remain: a quiet SIP ringing call does
        // not count as busy.
        assertTrue(onIncoming.contains("ringsQuietly"))
    }

    // --- decision matrix (pinned on recordBusyDeclinedCall, reused by both paths) ---

    @Test
    fun recordBusyDeclinedCallStillAppliesScreeningDecisionMatrix() {
        val record = section(
            "private fun recordBusyDeclinedCall(",
            "override fun onIncomingRejected("
        )
        // Only true refusals record BLOCKED.
        assertTrue(record.contains("decision is ScreeningDecision.Reject"))
        assertTrue(record.contains("decision is ScreeningDecision.SilentReject"))
        // Silent Apply keeps a reason on an ordinary missed row; WARN/TONE/fail-open keep none.
        assertTrue(record.contains("decision.reason.takeIf { decision.action.isSilent }"))
        // Notice: SILENT_NOTIFY still notifies (duringCall), SILENT does not.
        assertTrue(record.contains("decision.action != CallAction.SILENT"))
        val notice = record.indexOf("showMissedCallNotification(")
        assertTrue("notify guarded by notifyMissed", record.indexOf("if (notifyMissed)") in 0 until notice)
        // Account off -> nothing recorded.
        assertTrue(record.indexOf("if (!usable) return") in 0 until record.indexOf("addSipCallRecord("))
        // During-call notice is silent.
        assertTrue(record.contains("duringCall = true"))
    }

    @Test
    fun recordBusyDeclinedCallBindsLineAndHonestIdentity() {
        val record = section(
            "private fun recordBusyDeclinedCall(",
            "override fun onIncomingRejected("
        )
        // Line label comes from the INVITE-time snapshot or the account, with a
        // neutral fallback - never crashes, never fabricates a line.
        assertTrue(record.contains("accountSnapshot?.lineLabel") || record.contains("lineLabel"))
        // Honest identity: display name preferred, else the number; blank number stays
        // blank (no fabricated number). Both hidden/unknown cases resolve to a value
        // the row can show without inventing a number.
        assertTrue(record.contains("name.ifBlank { number }"))
        assertTrue(record.contains("remoteNumber = number"))
    }
}
