package org.evensteven.phone.service

import org.evensteven.phone.service.npu.NpuCaptionsCheck.Reason
import org.evensteven.phone.service.npu.NpuCaptionsCheck.Result
import org.junit.Assert.assertEquals
import org.junit.Test

/** Only UNSUPPORTED switches the user's stored captions choice off (#834). */
class NpuHardwareVerdictTest {

    @Test
    fun `a phone without a supported chip is a clear no`() =
        assertEquals(LiveCaptionsSupport.State.UNSUPPORTED, captionsState(Result.Unsupported(Reason.NO_COMPILED_MODEL_FOR_CHIP)))

    @Test
    fun `a failure seen again after another app start is a clear no`() =
        assertEquals(LiveCaptionsSupport.State.UNSUPPORTED, captionsState(Result.Unsupported(Reason.BACKEND_OPEN_FAILED)))

    @Test
    fun `one failed check proves nothing`() =
        assertEquals(
            LiveCaptionsSupport.State.UNKNOWN,
            captionsState(Result.Unsupported(Reason.BACKEND_OPEN_FAILED).copy(confirmed = false)),
        )

    @Test
    fun `no answer proves nothing`() =
        assertEquals(LiveCaptionsSupport.State.UNKNOWN, captionsState(Result.Unsupported(Reason.PROBE_TIMEOUT)))
}
