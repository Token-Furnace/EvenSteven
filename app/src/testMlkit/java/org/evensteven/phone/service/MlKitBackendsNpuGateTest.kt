package org.evensteven.phone.service

import android.content.ContextWrapper
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834 NPU gate: without a supported NPU the ML Kit catalog is empty. */
class MlKitBackendsNpuGateTest {

    private val sink = object : CaptionSink {
        override fun onPartial(key: CaptionKey, text: String) = Unit
        override fun onFinal(key: CaptionKey, text: String) = Unit
        override fun onGap(key: CaptionKey, category: String) = Unit
    }

    private val listener = object : TranscriptionListener {
        override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) = Unit
        override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) = Unit
        override fun onUnavailable(reason: UnavailableReason) = Unit
    }

    @Test
    fun unsupported_givesAnEmptyCatalog() {
        val backends = mlKitBackends(
            context = ContextWrapper(null),
            sink = sink,
            listener = listener,
            generation = { 0L },
            supported = { false },
        )
        assertTrue(backends.isEmpty())
    }
}
