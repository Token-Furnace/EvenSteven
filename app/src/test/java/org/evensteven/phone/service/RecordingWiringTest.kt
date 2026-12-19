package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #60 gap-fix wiring pins. `UnifiedCallCoordinator` needs an Android
 * runtime, so (precedent: CrossTransportCoordinatorOrderingTest) the source is
 * checked for the required order while the decisions themselves are pure unit
 * tests in RecordingConsentTest.
 */
class RecordingWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    @Test
    fun remoteHoldStopsTheRecordingBeforeLeavingActive() {
        val remote = section("override fun onRemoteHoldChanged", "override fun onCallEncryptionChanged")
        assertTrue(remote.contains("if (onHold) stopRecordingForHold(callKey)"))
        assertBefore(remote, "stopRecordingForHold(callKey)", "SipCallTransitions.remoteHold", "remote hold")
        // A remote resume never restarts a recording.
        assertTrue(!remote.contains("startRecording"))
    }

    @Test
    fun bothHoldSourcesShareTheStopPath() {
        val local = section("override fun onSipLocalHoldChanged", "private fun publishConfirmedLocalHold")
        assertTrue(local.contains("if (signal.hold) stopRecordingForHold(callKey)"))
        val helper = section("private fun stopRecordingForHold", "private fun stopSipRecordingForCallEnd")
        assertTrue(helper.contains("holdStopsRecording(_sipRecordingActive.value, recordingCallId, callKey)"))
        assertTrue(helper.contains("stopSipRecording()"))
    }

    @Test
    fun recordingToggleRepostsTheOngoingNotification() {
        // Slice C follow-up: the notification marker is read at post time, so
        // a mid-call toggle must re-post through the existing snapshot path.
        // The collector exists exactly once and only reacts to StateFlow
        // changes (no service/loop of its own).
        assertTrue(source.contains("_sipRecordingActive.collect {"))
        assertTrue(source.contains("SipForegroundService.showOngoingCallNotification(appContext, call)"))
        // Init-order pin (delta-checker defect): the collector must be
        // declared AFTER the _sipRecordingActive property, because init
        // blocks run in source order and Dispatchers.Main.immediate would
        // execute the collect inline during construction.
        val flowDecl = source.indexOf("private val _sipRecordingActive")
        val collectorAt = source.indexOf("_sipRecordingActive.collect {")
        assertTrue("flow declaration missing", flowDecl >= 0)
        assertTrue("collector missing", collectorAt >= 0)
        assertTrue(
            "collector must be declared after _sipRecordingActive",
            collectorAt > flowDecl
        )
        assertTrue(
            "collector must not live in the init block",
            !source.substring(flowDecl + 1, collectorAt).contains("init {")
        )
    }

    @Test
    fun orphanCleanupRunsBeforeTheNewRecordingStarts() {
        val toggle = section("fun toggleSipRecording", "private fun publishRecordingFailed")
        // Only reachable with no active recording: the active branch returns first.
        assertBefore(
            toggle,
            "if (_sipRecordingActive.value) return stopSipRecording()",
            "deleteOrphanedRecordingPartials(dir)",
            "orphan cleanup gate"
        )
        assertBefore(toggle, "deleteOrphanedRecordingPartials(dir)", "eng.startRecording", "orphan cleanup")
        // Category and count only, never a file name.
        assertTrue(toggle.contains("sip_recording_orphans_cleaned count=\$orphans"))
    }
}
