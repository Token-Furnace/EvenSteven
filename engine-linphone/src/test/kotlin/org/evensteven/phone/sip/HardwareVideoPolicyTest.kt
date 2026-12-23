package org.evensteven.phone.sip

import org.evensteven.phone.sip.HardwareVideoPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HardwareVideoPolicyTest {
    private val hevc = "video/hevc"
    private val avc = "video/avc"

    private fun pair(name: String, mime: String, hardware: Boolean) = listOf(true, false).map { encoder ->
        VideoComponent("$name.${if (encoder) "encoder" else "decoder"}", mime, encoder, hardware)
    }

    private val phone = pair("c2.android.hevc", hevc, false) + pair("c2.qti.hevc", hevc, true) +
        pair("c2.android.avc", avc, false) + pair("c2.qti.avc", avc, true)
    private val emulator = pair("c2.android.hevc", hevc, false) + pair("c2.android.avc", avc, false)

    @Test
    fun softwareComponentsAreRecognised() {
        fun hw(name: String, accelerated: Boolean? = null, software: Boolean? = null) =
            HardwareVideoPolicy.isHardware(name, name, accelerated, software)
        assertTrue(hw("OMX.qcom.video.decoder.avc"))
        assertTrue(hw("c2.exynos.hevc.encoder", accelerated = true, software = false))
        assertFalse(hw("OMX.google.h264.decoder"))
        assertFalse(hw("OMX.SEC.avc.sw.dec"))
        assertFalse(hw("c2.vendor.avc", accelerated = false, software = false))
        // Unknown vendor: in doubt, so no, whatever its flags claim.
        assertFalse(hw("c2.vendor.avc", accelerated = true, software = false))
        assertFalse(hw("OMX.Intel.sw_vd.h264", accelerated = true, software = false))
        assertFalse(hw("c2.vendor.avc", accelerated = true, software = true))
        // A vendor flag must not overrule Android's own software names.
        assertFalse(hw("c2.android.avc.decoder", accelerated = true, software = false))
        // An alias hides nothing: the canonical name counts too.
        assertFalse(HardwareVideoPolicy.isHardware("vendor.avc", "c2.android.avc.decoder", true, false))
    }

    @Test
    fun beforeAndroid10OnlyKnownVendorNamesCount() {
        fun hw(name: String) = HardwareVideoPolicy.isHardware(name, name, null, null)
        assertTrue(hw("OMX.Exynos.AVC.Encoder"))
        assertFalse(hw("OMX.unknown.video.avc"))
        assertFalse(hw("OMX.qcom.video.decoder.hevcswvdec"))
        assertFalse(hw("OMX.SEC.AVC.sw.dec"))
        assertFalse(hw("OMX.ffmpeg.h264.decoder"))
    }

    @Test
    fun hardwareIsPickedAlsoWhenSoftwareIsListedFirst() {
        assertEquals("c2.qti.hevc.encoder", HardwareVideoPolicy.pick(phone, hevc, true, emptySet()))
        assertEquals("c2.qti.avc.decoder", HardwareVideoPolicy.pick(phone, avc, false, setOf("H264")))
        assertNull(HardwareVideoPolicy.pick(emulator, avc, true, emptySet()))
        assertNull(HardwareVideoPolicy.pick(emulator, avc, true, setOf("H265")))
        assertEquals("c2.android.avc.encoder", HardwareVideoPolicy.pick(emulator, avc, true, setOf("H264")))
    }

    @Test
    fun offerIsHardwareH264OnlyAndNeedsBothDirections() {
        assertEquals(listOf("H264"), HardwareVideoPolicy.offer(phone, emptySet()))
        for (encoder in listOf(true, false)) {
            val oneWay = phone.filterNot { it.mime == avc && it.hardware && it.encoder == encoder }
            assertEquals(emptyList<String>(), HardwareVideoPolicy.offer(oneWay, emptySet()))
        }
        assertEquals(emptyList<String>(), HardwareVideoPolicy.offer(emulator, emptySet()))
        assertEquals(listOf("H264"), HardwareVideoPolicy.offer(emulator, setOf("H264", "VP8")))
    }

    @Test
    fun verdictFailsOnSoftwareBrokenOrUnseenCodecs() {
        val good = OpenedVideoCodec("c2.qti.avc.encoder", true)
        val soft = OpenedVideoCodec("c2.android.avc.decoder", false)
        val broken = OpenedVideoCodec("c2.qti.avc.encoder", true, failedAtMs = 1_000)
        fun verdict(e: OpenedVideoCodec?, d: OpenedVideoCodec?, running: Long = 0, now: Long = 0, sw: Boolean = false) =
            HardwareVideoPolicy.verdict("H264", e, d, running, now, sw)
        // Each direction in use must have been seen.
        assertEquals(Verdict.FAILED, verdict(good, null, running = 60_000))
        assertEquals(Verdict.FAILED, verdict(null, good, running = 60_000))
        assertEquals(Verdict.OK, HardwareVideoPolicy.verdict("H264", good, null, 60_000, 0, false, receives = false))
        assertEquals(Verdict.OK, HardwareVideoPolicy.verdict("H264", null, good, 60_000, 0, false, sends = false))
        // Another codec on the wire is never right, not even on the emulator.
        for (other in listOf("VP8", "H265")) {
            assertEquals(Verdict.FAILED, HardwareVideoPolicy.verdict(other, good, good, 0, 0, true))
        }
        assertEquals(Verdict.FAILED, verdict(good, soft))
        assertEquals(Verdict.OK, verdict(good, soft, sw = true))
        assertEquals(Verdict.OK, verdict(broken, good, now = 3_999))
        assertEquals(Verdict.FAILED, verdict(broken, good, now = 4_000))
        assertEquals(Verdict.FAILED, verdict(broken, good, now = 4_000, sw = true))
        assertEquals(Verdict.OK, verdict(null, null, running = 9_999))
        assertEquals(Verdict.FAILED, verdict(null, null, running = 10_000))
    }

    /** The guard only works when it is loaded before the Factory loads the SDK. */
    @Test
    fun lostCodecIsOnlyTrustedAgainAfterOutput() {
        fun OpenedVideoCodec.on(event: VideoCodecEvent, now: Long) = HardwareVideoPolicy.after(this, event, now)
        val running = OpenedVideoCodec("c2.qti.hevc.decoder", true)

        // The SDK restarts a lost decoder at once; that start proves nothing.
        val restarted = running.on(VideoCodecEvent.LOST, 100).on(VideoCodecEvent.STARTED, 110)
        assertEquals(100L, restarted.failedAtMs)
        assertEquals(100L, restarted.on(VideoCodecEvent.LOST, 200).failedAtMs)
        assertEquals(running, restarted.on(VideoCodecEvent.PRODUCED, 300))

        // Refused with low latency, accepted without: works, also before a frame came.
        assertEquals(running, running.on(VideoCodecEvent.FAILED, 100).on(VideoCodecEvent.STARTED, 110))
    }

    @Test
    fun guardIsInstalledBeforeTheSdkIsLoaded() {
        val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val guard = engine.indexOf("= VideoCodecGuard(")
        assertTrue(guard in 0 until engine.indexOf("Factory.instance()"))
    }
}
