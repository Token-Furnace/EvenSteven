package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.data.SipHistoryLineLabel
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #49 leg-a: the coordinator-level line-label chain.
 *
 * INVITE-time engine snapshot carries `lineLabel` ("Lab6013") -> the account is
 * renamed in the repository mid-ring ("EDITEDTEST") -> answer/connect -> end ->
 * `addSipCallRecord(accountLabel = ...)` must write the snapshot label, never a
 * live repository re-read.
 *
 * What is already pinned elsewhere: engine snapshot construction
 * (LinphoneIncomingSnapshotTest, BaresipSipEngineTest), snapshot forwarding to a
 * fake listener (EngineBindingTest), and the stored-first read resolve
 * (SipHistoryLineLabelTest). What is NOT covered anywhere is the coordinator
 * wiring itself.
 *
 * A JVM source regression is used for the coordinator half because
 * `UnifiedCallCoordinator` needs an Android runtime and this module only ships
 * JUnit for host tests; no host harness can construct it (precedent:
 * CrossTransportCoordinatorOrderingTest, EngineSwitchSynchronizationTest).
 * Unlike a re-typed pure composition, these assertions fail when the production
 * wiring changes (mutation check: swapping the publication operands or replacing
 * the end-path label with a repository read turns them red).
 *
 * Known residual, deliberately not locked in: `UnifiedCallCoordinator.kt`
 * publishes `accountSnapshot?.lineLabel ?: ...` with a null-check, not a
 * blank-check. A blank snapshot label would store blank and the read-side
 * `SipHistoryLineLabel.resolve` legacy fallback would then show the current
 * (renamed) account label. `SipAccount.effectiveLabel` is blank only when
 * displayName, domain AND username are all blank, so "Lab6013" is unaffected.
 */
class SipLineLabelSnapshotWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing section end: $end after $start", to > from)
        return source.substring(from, to)
    }

    private fun publication(): String =
        section("override fun onIncomingCall(", "private fun recordBusyDeclinedCall(")

    private fun busyDeclined(): String =
        section("private fun recordBusyDeclinedCall(", "override fun onIncomingRejected(")

    private fun rejectedIncoming(): String =
        section("override fun onIncomingRejected(", "override fun onCallRinging(")

    private fun callEnded(): String =
        section("override fun onCallEnded(", "override fun onSipVideoUpgradeRejected(")

    @Test
    fun busyDeclinedCallPinsSnapshotLabelBeforeRepositoryFallback() {
        val busy = busyDeclined()
        val readLine = busy.lines().single { it.contains("sipAccountRepository.getAccount") }
        assertTrue(readLine.contains("if (accountSnapshot == null)"))
        assertTrue(busy.contains("val lineLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel"))
        assertTrue(busy.contains("accountLabel = lineLabel,"))
    }

    @Test
    fun incomingPublicationPinsSnapshotLabelBeforeRepositoryFallback() {
        val pub = publication()
        // The repository is read ONLY on the legacy no-snapshot path...
        val repoReads = Regex("sipAccountRepository\\.getAccount").findAll(pub).toList()
        assertEquals("exactly one gated repository read", 1, repoReads.size)
        val readLine = pub.lines().single { it.contains("sipAccountRepository.getAccount") }
        assertTrue(
            "repository read must stay gated on a missing snapshot: $readLine",
            readLine.contains("if (accountSnapshot == null)")
        )
        // ...and the published label prefers the snapshot over the live account.
        val labelLine = pub.lines().single { it.trimStart().startsWith("lineLabel =") }
        val snapshotAt = labelLine.indexOf("accountSnapshot?.lineLabel")
        val liveAt = labelLine.indexOf("account?.effectiveLabel")
        assertTrue("snapshot label must be present: $labelLine", snapshotAt >= 0)
        assertTrue("live label must be the fallback only: $labelLine", liveAt > snapshotAt)
        assertFalse(
            "published label line must not read the repository: $labelLine",
            labelLine.contains("sipAccountRepository")
        )
        // The label is fixed before the snapshot is published to the call state.
        assertTrue(
            "label must be set before _sipActiveCall is published",
            pub.indexOf(labelLine) < pub.indexOf("_sipActiveCall.value = callInfo")
        )
    }

    @Test
    fun callEndHistoryWritesUsePublishedSnapshotOnly() {
        val end = callEnded()
        // Any future repository re-read (or live label re-derivation) in the end
        // path fails here, whether or not it reaches the record.
        assertFalse("end path must not read the SIP account repository", end.contains("sipAccountRepository"))
        assertFalse("end path must not re-derive a live account label", end.contains("effectiveLabel"))
        assertTrue("primary-leg history write must use the snapshot", end.contains("accountLabel = info.lineLabel"))
        assertTrue(
            "secondary-leg history write must use the snapshot",
            end.contains("accountLabel = secondaryInfo.lineLabel")
        )
        val missed = end.substringAfter("showMissedCallNotification(").substringBefore(")")
        assertTrue(
            "missed-call notification must show the same snapshot label",
            missed.contains("info.lineLabel")
        )
    }

    @Test
    fun everyHistoryWriteIsAccountedFor() {
        // One deliberate exception exists (rejected incoming: no account was
        // chosen, so a constant is the only possible label). Screening (#957)
        // adds writes for blocked (in onIncomingCall, snapshot label) and
        // silenced calls, stored with their line label. The refused-line
        // write (#833) is a dial refused because the line is not registered:
        // no call and no INVITE snapshot exist, so the label the router
        // refused with is stored. The busy write (#1057) is labelled the
        // same way. Primary and secondary end-path writes use the published
        // snapshot. The deferred-end row (#1227) is the eighth write, and
        // #1371's early-aborted write is the ninth.
        assertEquals(9, Regex("addSipCallRecord\\(").findAll(source).count())
        val refused = section("private fun recordLineNotOnline(", "private fun executeDecision(")
        assertTrue(refused.contains("accountLabel = error.accountLabel"))
        assertFalse(refused.contains("sipAccountRepository"))
        val rejected = rejectedIncoming()
        assertTrue(rejected.contains("accountId = \"\""))
        assertTrue(rejected.contains("accountLabel = \"SIP\""))
        // #1227 eighth write: the deferred-end row uses the ending call's snapshot label.
        val deferred = section("private fun writeDeferredEndHistoryRow(", "private fun requestSipEnd(")
        assertTrue(deferred.contains("accountLabel = snap.lineLabel"))
        // #1371 ninth write: the early-aborted incoming (refused duplicate
        // / max calls) chose no account, so accountId is empty and
        // accountLabel is the "SIP" constant, exactly like the rejected
        // incoming exception.
        val earlyAborted = section("override fun onIncomingEarlyAborted(", "override fun onCallRinging(")
        assertTrue(earlyAborted.contains("accountId = \"\""))
        assertTrue(earlyAborted.contains("accountLabel = \"SIP\""))
        assertFalse(earlyAborted.contains("sipAccountRepository"))
    }

    @Test
    fun answeredAndConnectedTransitionsPreserveThePublishedLabel() {
        val info = UnifiedCallInfo(
            callId = "call-1",
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip("acc-1"),
            lineLabel = "Lab6013",
            remoteNumber = "+15550001",
            remoteName = "Lab",
            isIncoming = true,
            phase = CallPhase.INCOMING
        )
        assertEquals(
            "answer() must carry the published label",
            "Lab6013",
            SipCallTransitions.answer(info, "call-1", canVideo = false)?.lineLabel
        )
        assertEquals(
            "connected() must carry the published label",
            "Lab6013",
            SipCallTransitions.connected(
                current = info,
                callKey = "call-1",
                codecName = "opus",
                nowMs = 1_000L,
                audioRoute = AudioRoute.EARPIECE,
                availableRoutes = setOf(AudioRoute.EARPIECE)
            )?.lineLabel
        )
    }

    @Test
    fun storedSnapshotWinsOverEditedAccountAtReadTime() {
        var liveLookups = 0
        val shown = SipHistoryLineLabel.resolve("Lab6013") {
            liveLookups++
            "EDITEDTEST"
        }
        assertEquals("Lab6013", shown)
        assertEquals("read-time fallback must not run for a stored snapshot", 0, liveLookups)
    }
}
