package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic2 failing-first pins: the reopen lever must REBUILD the capture stream
 * with the proven hold/resume pair — hold then resume within the same call, the
 * same pause()/resume() primitives the hold/resume path uses ([setHold] ->
 * Call.pause()/Call.resume()), exactly once per reopen. The round-1 device
 * switch-and-back did NOT rebuild on S25 (FAIL 3-of-3 then final 2-of-2 on head
 * eadf8e3c1: notice cleared wrongly, PBX 0 packets, nearEnq=0) while the owner's
 * proven lever Hold+Resume opened the mic (828 packets). RED on the old lever ->
 * GREEN with the rebuild.
 */
class MicReopenRebuildTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private val reopen: String
        get() = engine.substringAfter("override fun reopenMicCapture(key: String)")

    private val helper: String
        get() = engine.substringAfter("private fun rebuildCaptureByHoldResume")
            .substringBefore("\n    override fun canHold")

    @Test
    fun reopenLeverRunsTheRebuildHelper() {
        assertTrue("rebuild helper exists", engine.contains("private fun rebuildCaptureByHoldResume"))
        assertTrue(
            "the reopen lever must perform the rebuild sequence",
            reopen.contains("rebuildCaptureByHoldResume(call, key, st)")
        )
        assertTrue(
            "lever seam wiring drives the branches (luna-pipe)",
            reopen.contains("micReopenLever(")
        )
        assertTrue(
            "DEVICE_SWITCH/REINVITE branches route the switch-and-back helper",
            reopen.contains("switchInputDeviceAndBack(call, key)")
        )
        assertTrue(
            "the lever keeps the harmless notify precedents",
            reopen.contains("core.reloadSoundDevices()") && reopen.contains("core.audioRouteChanged()")
        )
    }

    @Test
    fun rebuildIssuesHoldThenResumeExactlyOnceEach() {
        val holds = Regex(Regex.escape("setHold(key, true)")).findAll(helper).count()
        val resumes = Regex(Regex.escape("setHold(key, false)")).findAll(helper).count()
        assertTrue("exactly one hold primitive per rebuild", holds == 1)
        assertTrue("exactly one resume primitive per rebuild", resumes == 2)
        val firstHold = helper.indexOf("setHold(key, true)")
        val firstResume = helper.indexOf("setHold(key, false)")
        assertTrue("hold precedes resume", firstHold >= 0 && firstResume > firstHold)
    }

    @Test
    fun rebuildRestoresAndFailsHonestlyWhenResumeRefused() {
        assertTrue(
            "never leave the call held: restore attempt on resume failure",
            helper.contains("setHold(key, false)")
        )
        assertTrue(
            "failure surfaces as a failed rebuild (honest, not Invoked)",
            helper.contains("return false")
        )
        assertTrue("hold failure logged", helper.contains("mic_reopen rebuild hold failed"))
        assertTrue("resume failure logged", helper.contains("mic_reopen rebuild resume failed"))
    }

    @Test
    fun rebuildSkipsLabAudioAndHeldStatesWithoutForcingMedia() {
        assertTrue("lab audio skips the pair", helper.contains("labAudioKey != null"))
        assertTrue(
            "held/mid-hold states skip the pair (unhold resume rebuilds)",
            helper.contains("st != Call.State.StreamsRunning")
        )
        val skipBranch = helper.substringAfter("st != Call.State.StreamsRunning").substringBefore("val holdAccepted")
        assertFalse("held branch issues no hold", skipBranch.contains("setHold(key, true)"))
        assertFalse("held branch issues no resume", skipBranch.contains("setHold(key, false)"))
    }

    @Test
    fun rebuildOnlyRunsWhileMediaStreamsUnheld() {
        val reopenBody = reopen.substringBefore("private fun rebuildCaptureByHoldResume")
        assertTrue(reopenBody.contains("Call.State.StreamsRunning"))
        assertTrue(
            "pre-stream states count as invoked-noop",
            reopenBody.contains("if (!streaming) return MicReopenResult.Invoked")
        )
    }

    @Test
    fun rebuildNeverLogsDeviceNamesOrIds() {
        assertFalse("device ids must not be logged (privacy)", helper.contains(".id}"))
        assertFalse("device names must not be logged (privacy)", helper.contains("deviceName"))
        assertTrue("exactly-once pair log present", helper.contains("pair issued once"))
    }

    @Test
    fun rebuildLeverPathSafeDownToApi30Android11() {
        // #1249mic2 Android-11 floor (API 30): the lever must not be
        // API-dependent — no SDK_INT gating that would skip or reshape the
        // rebuild below API 31, no framework surface gated above API 30 inside
        // the lever. RED if anyone re-gates the lever by Android version or
        // reintroduces an API-gated device-switch fallback here.
        assertFalse("lever must not gate itself by Build.VERSION", helper.contains("Build.VERSION"))
        assertFalse("lever must not gate itself by SDK_INT", helper.contains("SDK_INT"))
        assertFalse(
            "no foreground-service type gating inside the lever",
            helper.contains("foregroundServiceType")
        )
        assertTrue("the hold primitive is the SDK Java surface", helper.contains("setHold(key, true)"))
        assertTrue("the resume primitive is the SDK Java surface", helper.contains("setHold(key, false)"))
        assertFalse(
            "no device-switch fallback reintroduced (pre-API-31 surface)",
            helper.contains("inputAudioDevice")
        )
    }
}
