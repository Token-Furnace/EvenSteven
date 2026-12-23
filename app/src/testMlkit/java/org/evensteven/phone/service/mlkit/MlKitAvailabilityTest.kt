package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.TranscriptionBackendId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: availability mapping for ML Kit Basic/Advanced. */
class MlKitAvailabilityTest {

    @Test
    fun availableIsTheOnlyAvailableStatus() {
        for (mode in MlKitMode.entries) {
            assertTrue(
                MlKitAvailability.verdict(mode, MlKitFeatureStatus.AVAILABLE, false).available,
            )
            for (status in
                listOf(
                    MlKitFeatureStatus.UNAVAILABLE,
                    MlKitFeatureStatus.DOWNLOADABLE,
                    MlKitFeatureStatus.DOWNLOADING,
                    MlKitFeatureStatus.UNKNOWN,
                )) {
                val verdict = MlKitAvailability.verdict(mode, status, false)
                assertFalse("$mode $status", verdict.available)
                assertTrue("$mode $status needs a reason", !verdict.reason.isNullOrBlank())
            }
        }
    }

    @Test
    fun basicAvailableHasNoModeCaveat() {
        val verdict = MlKitAvailability.verdict(
            MlKitMode.BASIC, MlKitFeatureStatus.AVAILABLE, downloadRequested = false,
        )
        assertEquals(TranscriptionBackendId.MLKIT_BASIC, verdict.backend)
        assertNull(verdict.reason)
    }

    @Test
    fun advancedAvailableNeverClaimsActualMode() {
        val verdict = MlKitAvailability.verdict(
            MlKitMode.ADVANCED, MlKitFeatureStatus.AVAILABLE, downloadRequested = false,
        )
        assertEquals(TranscriptionBackendId.MLKIT_ADVANCED, verdict.backend)
        assertTrue(verdict.available)
        val reason = verdict.reason.orEmpty()
        assertTrue(reason, reason.contains("requested=ADVANCED"))
        assertTrue(reason, reason.contains("actual=unknown"))
    }

    @Test
    fun downloadableSaysWhetherProvisioningWasRequested() {
        val notRequested = MlKitAvailability.verdict(
            MlKitMode.BASIC, MlKitFeatureStatus.DOWNLOADABLE, downloadRequested = false,
        )
        assertTrue(notRequested.reason.orEmpty().contains("download not requested"))
        val requested = MlKitAvailability.verdict(
            MlKitMode.BASIC, MlKitFeatureStatus.DOWNLOADABLE, downloadRequested = true,
        )
        assertTrue(requested.reason.orEmpty().contains("download requested"))
        assertFalse(requested.available)
    }

    @Test
    fun sdkStatusValuesMirrorTheSdk() {
        assertEquals(MlKitFeatureStatus.UNAVAILABLE, MlKitFeatureStatus.fromSdk(0))
        assertEquals(MlKitFeatureStatus.DOWNLOADABLE, MlKitFeatureStatus.fromSdk(1))
        assertEquals(MlKitFeatureStatus.DOWNLOADING, MlKitFeatureStatus.fromSdk(2))
        assertEquals(MlKitFeatureStatus.AVAILABLE, MlKitFeatureStatus.fromSdk(3))
        assertEquals(MlKitFeatureStatus.UNKNOWN, MlKitFeatureStatus.fromSdk(42))
    }

    @Test
    fun backoffIsBoundedAndHonoursSdkDelay() {
        val policy = MlKitBackoffPolicy(maxRetries = 5, baseDelayMs = 100, maxDelayMs = 1_000)
        assertEquals(100, policy.delayFor(1, 0))
        assertEquals(200, policy.delayFor(2, 0))
        assertEquals(900, policy.delayFor(2, 900))
        assertEquals(1_000, policy.delayFor(5, 60_000))
    }

    @Test
    fun errorRecordIsSingleLineJsonWithoutTranscriptText() {
        val line = MlKitErrorRecord(
            tsMs = 5,
            leg = "NEAR",
            mode = MlKitMode.ADVANCED,
            checkStatus = MlKitFeatureStatus.AVAILABLE,
            errorType = "BUSY",
            errorCode = "3",
            message = "quota \"busy\"\nretry",
            retryDelayMs = 250,
            aicoreVersion = "1.2",
        ).toJsonLine()
        assertFalse(line.contains("\n"))
        assertTrue(line, line.startsWith("{\"ts_ms\":5"))
        assertTrue(line, line.contains("\"message\":\"quota \\\"busy\\\"\\nretry\""))
        assertTrue(line, line.contains("\"gemini_nano_version\":null"))
    }
}
