package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1380: several missed SIP calls from different callers must all be visible
 * from the missed-call notification, not just the newest one.
 *
 * Cause: SipForegroundService.showMissedCallNotification() posts every notice
 * with the single constant id MISSED_NOTIFICATION_ID (1003), so each new missed
 * call replaces the previous notice and the text holds one caller. #1158 fixed
 * the same collapse for messages by tagging the notification with the thread
 * key; missed calls were never given a per-caller identity.
 *
 * The coordinator needs Android services at runtime, so the wiring is pinned on
 * the source (precedent: BusyDeclinedCallWiringTest,
 * SipLineLabelSnapshotWiringTest). The pure slot decision itself is covered by
 * MissedCallNotificationIdentityTest once the identity exists.
 *
 * RED on current main: the fixed-id assertions fail.
 */
class MissedCallNotificationAggregationTest {
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    private val service = mainSource("service/SipForegroundService.kt")
    private val coordinator = mainSource("service/UnifiedCallCoordinator.kt")

    /** Exactly one function body: from its declaration to the next one at indent 8. */
    private fun function(source: String, name: String): String {
        val start = source.indexOf("fun $name(")
        assertTrue("missing function $name", start >= 0)
        val end = source.indexOf("\n        fun ", start)
        return if (end < 0) source.substring(start) else source.substring(start, end)
    }

    private val missedNotice: String = function(service, "showMissedCallNotification")

    /** The #1057 busy-decline path, as BusyDeclinedCallWiringTest extracts it. */
    private val busyRecord: String = coordinator
        .substringAfter("private fun recordBusyDeclinedCall(")
        .substringBefore("override fun onIncomingRejected(")

    /** The end-of-call path up to the next override, including its history write. */
    private val callEnded: String = coordinator
        .substringAfter("override fun onCallEnded(")
        .substringBefore("override fun onSipVideoUpgradeRejected(")

    /** The silenced-call hand-off (a ringing call the app no longer shows). */
    private val leaveQuiet: String = coordinator
        .substringAfter("private fun leaveQuietSipCall(")
        .substringBefore("val timestampMs = System.currentTimeMillis()")

    private fun count(haystack: String, needle: String): Int =
        Regex(Regex.escape(needle)).findAll(haystack).count()

    @Test
    fun missedCallNoticeIsPerCallerSoAllRemainVisible() {
        // The fix must stop collapsing every notice into one fixed slot.
        assertTrue(
            "showMissedCallNotification must not post to the fixed MISSED_NOTIFICATION_ID",
            !missedNotice.contains("MISSED_NOTIFICATION_ID")
        )
    }

    @Test
    fun threeCallersThreeNoticesNotOneSlot() {
        assertEquals(
            "showMissedCallNotification must not post to the shared fixed id",
            0, count(missedNotice, "notify(MISSED_NOTIFICATION_ID")
        )
        // The post must carry a per-caller identity instead.
        assertTrue(
            "showMissedCallNotification must post under a per-caller tag/id",
            missedNotice.contains("MissedCallNotificationIdentity.of(") &&
                missedNotice.contains("notify(identity.tag, identity.id, notif)")
        )
    }

    @Test
    fun everyMissedCallEntryPointPassesTheCallersNumberForItsOwnSlot() {
        // The slot is per caller, so the number must reach the identity at every
        // posting site; a display name alone would merge two callers who share
        // a name and would not survive a name change.
        val busy = busyRecord.substringAfter("showMissedCallNotification(")
        val end = callEnded.substringAfter("showMissedCallNotification(")
        assertTrue(
            "busy decline must pass the caller's number as the slot key",
            busy.contains("callerNumber = number")
        )
        assertTrue(
            "end path must pass the caller's number as the slot key",
            end.contains("callerNumber = info.remoteNumber")
        )
        val quiet = leaveQuiet.substringAfter("showMissedCallNotification(")
        assertTrue(
            "silenced-call path must pass the caller's number as the slot key",
            quiet.contains("callerNumber = quiet.remoteNumber")
        )
    }

    @Test
    fun missedCallNoticeStillNamesTheLineAndTheCaller() {
        // Preserve the existing content: the notice still shows the line and
        // the caller; only the slot/aggregation changes.
        val end = callEnded.substringAfter("if (ended.isMissed) {").substringBefore("// Issue #532")
        val notify = end.substringAfter("showMissedCallNotification(").substringBefore(")")
        assertTrue("end notice must show the line label", notify.contains("info.lineLabel"))
        assertTrue("end notice must show the caller", notify.contains("remoteName"))

        val busy = busyRecord.substringAfter("showMissedCallNotification(").substringBefore(")")
        assertTrue("busy notice must show the line label", busy.contains("lineLabel"))
        assertTrue("busy notice must show the caller", busy.contains("caller"))
    }

    @Test
    fun threeDifferentCallersLeaveThreeMissedRecordsAndNotices() {
        // Recorded rows: one per refused call, so three callers => three rows.
        assertTrue("busy path must record one row per call", busyRecord.contains("addSipCallRecord("))
        assertEquals(
            "recordBusyDeclinedCall records exactly one row",
            1, count(busyRecord, "addSipCallRecord(")
        )

        // End path: one row per ended call, and the missed notice sits inside
        // the missed block before the #532 redial discussion.
        val missedBlock = callEnded.substringAfter("if (ended.isMissed) {").substringBefore("// Issue #532")
        assertTrue("end path must post the missed notice", missedBlock.contains("showMissedCallNotification("))
        assertTrue(
            "end path must record the primary leg with the published snapshot label",
            callEnded.contains("accountLabel = info.lineLabel")
        )

        // Both entry points must use the aggregating form (busy and ordinary end).
        assertTrue("busy path posts the missed notice", busyRecord.contains("showMissedCallNotification("))
    }

    @Test
    fun missedCallNoticeIsNeverCancelledForAnotherCaller() {
        // The aggregate is per caller: the notice helper must never cancel a
        // slot that is not its own. The one allowed cancel is the retired
        // legacy untagged id (1003), which no new notice uses, so it cannot
        // remove another caller's notice. Recents-open removal stays a
        // placeholder (see FINDINGS); cancelling here would wipe earlier callers.
        val allowedCancel = "nm.cancel(null, MissedCallNotificationIdentity.legacyId())"
        assertTrue(
            "showMissedCallNotification must cancel only the retired legacy id",
            missedNotice.contains(allowedCancel)
        )
        assertFalse(
            "showMissedCallNotification must not cancel a per-caller slot",
            missedNotice.replace(allowedCancel, "").contains("cancel(")
        )
        assertFalse(
            "end path must not cancel a missed notice",
            callEnded.substringAfter("if (ended.isMissed) {").substringBefore("// Issue #532").contains("cancel(")
        )
        assertFalse(
            "busy path must not cancel a missed notice",
            busyRecord.substringAfter("if (notifyMissed) {").contains("cancel(")
        )
    }

    @Test
    fun busyNoticeStaysSilentDuringACall() {
        // Existing pin: the busy decline notices silently while a call is up.
        assertTrue(busyRecord.contains("duringCall = true"))
        assertTrue(service.contains(".setSilent(duringCall)"))
        val ordinary = coordinator.substringAfter("if (ended.isMissed) {").substringBefore("// Issue #532")
        assertFalse("ordinary missed notice must not be silent", ordinary.contains("duringCall"))
    }

    @Test
    fun accountWritesAreUntouchedByTheAggregation() {
        // The fix is notification-only: it must not add a history write.
        // SipLineLabelSnapshotWiringTest.everyHistoryWriteIsAccountedFor pins
        // the coordinator's addSipCallRecord call sites (count grows only for
        // intentional call-history rows, never for notification aggregation).
        assertEquals(9, count(coordinator, "addSipCallRecord("))
    }
}