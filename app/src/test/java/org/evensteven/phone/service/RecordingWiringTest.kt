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
    fun savedOnStartupMakesZeroEngineFileAttempts() {
        val toggle = section("fun toggleSipRecording", "private fun publishRecordingFailed")
        // 1.2.0 no-record-capability (REC-OFF27-BLOCKER4): the persisted opt-in
        // saved ON can never start recording. The refusal precedes any engine
        // or file work, so startup and every tap make zero engine/file attempts.
        assertTrue(toggle.contains("sip_recording_start_refused"))
        assertTrue(!toggle.contains("eng.startRecording"))
        assertTrue(!toggle.contains("recordingFileName("))
        assertTrue(!toggle.contains("File(dir, partialName)"))
        // Orphan safety preserved: leftover .partial.wav can never be published
        // (publish only on an engine-confirmed stop, unreachable when nothing
        // ever starts) and the data-level cleanup stays exported.
        val dataSource: String = listOf(
            File("../data/src/main/kotlin/org/evensteven/phone/data/RecordingConsent.kt"),
            File("data/src/main/kotlin/org/evensteven/phone/data/RecordingConsent.kt"),
            File("app/data/src/main/kotlin/org/evensteven/phone/data/RecordingConsent.kt")
        ).first { it.exists() }.readText()
        assertTrue(dataSource.contains("fun deleteOrphanedRecordingPartials"))
        assertTrue(!toggle.contains("publishRecording(dir,"))
    }

    @Test
    fun bothEnginesAndRemoteConfirmRefuseBeforeAnySdkOrFileWork() {
        // Linphone engine: the refusal precedes createCallParams, the recordFile
        // re-INVITE, settleStreamsRunning and Call.startRecording.
        val engineSource: String = listOf(
            File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
            File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
            File("app/engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        ).first { it.exists() }.readText()
        val lin = engineSource.substringAfter("override fun startRecording(key: String, path: String): Boolean {")
            .substringBefore("override fun stopRecording(key: String): Boolean {")
        assertTrue(lin.contains("Recording start refused"))
        assertTrue(!lin.contains("core.createCallParams"))
        assertTrue(!lin.contains("call.update(params)"))
        assertTrue(!lin.contains("call.startRecording()"))
        assertTrue(!lin.contains("settleStreamsRunning(call)"))
        // Lab RECORD_FILE step refuses: the far-end recorder is never opened.
        assertTrue(engineSource.contains("lab_audio_record_refused"))
        assertTrue(!engineSource.contains("core.setRecordFile(path)"))
        // Remote-control consent confirm still flows into the refusing toggle.
        val confirmSource: String = listOf(
            File("../app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
            File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
        ).first { it.exists() }.readText()
        val confirm = confirmSource.substringAfter("RECORDING_CONSENT_START")
            .substringBefore("incall_recording_consent_cancel")
        assertTrue(confirm.contains("toggleSipRecording("))
    }
}
