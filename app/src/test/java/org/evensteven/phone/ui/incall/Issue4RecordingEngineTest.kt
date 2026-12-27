package org.evensteven.phone.ui.incall

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Issue4RecordingEngineTest {

    @Test
    fun unverifiedEngineReportDoesNotAdvertiseRecordingSupport() {
        assertFalse(
            engineRecordingSupported(
                reported = true,
                verifiedOnDevice = false
            )
        )
    }

    @Test
    fun verifiedEngineReportCanAdvertiseRecordingSupport() {
        assertTrue(
            engineRecordingSupported(
                reported = true,
                verifiedOnDevice = true
            )
        )
    }

    @Test
    fun engineReportingNoSupportCannotAdvertiseRecordingSupport() {
        assertFalse(
            engineRecordingSupported(
                reported = false,
                verifiedOnDevice = true
            )
        )
    }
}
