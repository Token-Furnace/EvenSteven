package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionEngine
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NPU-transcript spike: spike-build stubs are honestly unavailable with typed
 * reasons (no fake success, no TODO throws) and the fallback chain over them
 * reports every backend then AllBackends, staying inert.
 */
class TranscriptionStubTest {

    private fun verdict(t: Transcriber): BackendAvailability {
        val v = t.isAvailable()
        assertFalse("stub must be honestly unavailable", v.available)
        assertTrue("unavailable reason must be present, never silent", !v.reason.isNullOrBlank())
        return v
    }

    @Test
    fun liteRtStubIsHonestlyUnavailableWithDelegateReason() {
        val t = LiteRtTranscriber()
        assertEquals(TranscriptionBackendId.LITERT, t.id)
        assertEquals("delegate not bundled in spike build", verdict(t).reason)
    }

    @Test
    fun ortQnnStubIsHonestlyUnavailableWithDelegateReason() {
        val t = OrtQnnTranscriber()
        assertEquals(TranscriptionBackendId.ORT_QNN, t.id)
        assertEquals("delegate not bundled in spike build", verdict(t).reason)
    }

    @Test
    fun whisperCppStubIsHonestlyUnavailableWithRuntimeReason() {
        val t = WhisperCppTranscriber()
        assertEquals(TranscriptionBackendId.WHISPER_CPP, t.id)
        assertEquals("native runtime not bundled yet", verdict(t).reason)
    }

    @Test
    fun stubsImplementInterfaceGenuinelyWithoutThrowing() {
        listOf<Transcriber>(LiteRtTranscriber(), OrtQnnTranscriber(), WhisperCppTranscriber()).forEach { t ->
            t.start()
            t.stop()
            t.pushPcm(stubChunk(PcmTapDirection.NEAR, shortArrayOf(1, 2)))
            t.pushPcm(stubChunk(PcmTapDirection.FAR, shortArrayOf(3)))
        }
    }

    @Test
    fun stubChainReportsEveryBackendThenAllBackendsAndStaysInert() {
        val unavailable = mutableListOf<UnavailableReason>()
        val listener = object : TranscriptionListener {
            override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) {}
            override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) {}
            override fun onUnavailable(reason: UnavailableReason) { unavailable.add(reason) }
        }
        val engine = TranscriptionEngine(
            backends = listOf(LiteRtTranscriber(), OrtQnnTranscriber(), WhisperCppTranscriber()),
            listener = listener
        )

        engine.start()

        assertEquals(4, unavailable.size)
        assertTrue(unavailable[0] is UnavailableReason.Backend)
        assertTrue(unavailable[1] is UnavailableReason.Backend)
        assertTrue(unavailable[2] is UnavailableReason.Backend)
        assertEquals(UnavailableReason.AllBackends, unavailable[3])
        // inert: frames dropped, stop safe, no partials/finals surfaced
        engine.pushPcm(stubChunk(PcmTapDirection.NEAR, shortArrayOf(5)))
        engine.stop()
    }

    private fun stubChunk(direction: PcmTapDirection, samples: ShortArray): PcmChunk =
        PcmChunk(
            callKey = "call",
            direction = direction,
            generation = 1L,
            startSeq = 0L,
            samples = samples,
            capturedAtMs = 0L,
        )
}
