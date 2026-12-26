package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249 corrective seam-wiring pins against the REAL engine lever: an API31+
 * alternate-device grant must keep the proven PAUSE_RESUME rebuild. The round-1
 * device switch-and-back did NOT rebuild on device (S25 FAIL 3-of-3 then final
 * 2-of-2 on head eadf8e3c1: notice cleared wrongly, PBX 0 packets, nearEnq=0;
 * Android-11 0 packets 2-of-2), so no lever may select it for API31+ when an
 * alternate record-capable capture device exists. RED on the seam-cherry-pick
 * tree (regression reproduced) -> GREEN on the PAUSE_RESUME-universal tree
 * (passing behavior). Pins target the actual lever wiring
 * (LinphoneEngine.reopenMicCapture), not the assertion helper.
 */
class MicReopenSeamReconTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private val reopen: String
        get() {
            val from = engine.substringAfter("override fun reopenMicCapture(key: String)")
            val cut = Regex("\\n    (override|private) fun ").find(from)
            return cut?.let { from.substring(0, it.range.first) } ?: from
        }

    @Test
    fun api31PlusAlternateGrantStillRebuildsByTheProvenPairNotTheFailSwitch() {
        assertTrue(
            "the proven rebuild pair runs inside the lever",
            reopen.contains("rebuildCaptureByHoldResume(call, key, st)")
        )
        assertFalse(
            "no DEVICE_SWITCH branch may select the fail switch lever",
            reopen.contains("MicReopenLever.DEVICE_SWITCH")
        )
        assertFalse(
            "no REINVITE branch may select the re-INVITE fallback",
            reopen.contains("MicReopenLever.REINVITE")
        )
        assertFalse(
            "the fail switch helper must not be invoked by the lever",
            reopen.contains("switchInputDeviceAndBack(call, key)")
        )
        assertFalse(
            "the fail switch helper must not be reintroduced",
            engine.contains("private fun switchInputDeviceAndBack")
        )
        assertFalse(
            "the lever must not gate itself by Build.VERSION / SDK_INT",
            reopen.contains("Build.VERSION.SDK_INT")
        )
        assertFalse(
            "the lever must not branch on an alternate-device probe",
            reopen.contains("hasAlternateCaptureDevice")
        )
    }
}
