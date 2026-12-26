package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecordingConsentTest {

    @Test fun consentMatrixRequiresBothPersistedOptInAndTap() {
        assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = false))
        assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = true))
        assertFalse(recordingConsentGiven(persistedConsent = true, explicitTapConsent = false))
        assertTrue(recordingConsentGiven(persistedConsent = true, explicitTapConsent = true))
    }

    @Test fun absentPersistedKeyDefaultsToOff() {
        // AppSettings defaults the setting off, and SettingsRepository reads the
        // absent boolean key with the same false default.
        assertFalse(AppSettings().recordingConsentEnabled)
        // #834 captions constructor defaults mirror the persisted absent keys.
        assertFalse(AppSettings().captionsEnabled)
        val persistedConsentFromAbsentKey = false
        assertFalse(recordingConsentGiven(persistedConsentFromAbsentKey, explicitTapConsent = false))
        assertFalse(recordingConsentGiven(persistedConsentFromAbsentKey, explicitTapConsent = true))
    }

    // Issue #60 storage helpers: names stay inside the private recordings dir.

    @Test fun recordingFileNameSanitizesCallId() {
        assertEquals("rec-sip_1-42.wav", recordingFileName("sip:1", 42L))
        assertEquals("rec-abc-1.wav", recordingFileName("abc", 1L))
        assertEquals("rec-call-7.wav", recordingFileName("///", 7L))
        assertEquals("rec-call-7.wav", recordingFileName("", 7L))
        // Bounded length: stem capped at 40 chars.
        assertEquals("rec-" + "a".repeat(40) + "-9.wav", recordingFileName("a".repeat(80), 9L))
    }

    @Test fun recordingDeleteTargetConfinesToDirectory() {
        val dir = File("/tmp/es-recordings-test")
        assertNotNull(recordingDeleteTarget(dir, "rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "../rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "sub/rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, "..\\rec-a-1.wav"))
        assertNull(recordingDeleteTarget(dir, ".."))
        assertNull(recordingDeleteTarget(dir, ""))
        assertNull(recordingDeleteTarget(dir, "   "))
    }

    // Issue #60 atomic publish: partial staging, publish-on-nonempty, discard.

    @Test fun partialNameRoundTrips() {
        val partial = recordingPartialName("rec-a-1.wav")
        assertEquals("rec-a-1.partial.wav", partial)
        assertEquals("rec-a-1.wav", recordingFinalName(partial))
        assertNull(recordingFinalName("rec-a-1.wav"))
        assertEquals("rec-a-1.mp3.partial", recordingPartialName("rec-a-1.mp3"))
    }

    /** Builds a minimal valid PCM WAV (16-bit mono, 8kHz) with [samples] zero samples. */
    private fun wavBytes(samples: Int = 8, dataSizeOverride: Int? = null, riffSizeOverride: Int? = null): ByteArray {
        val dataSize = samples * 2
        val total = 44 + dataSize
        val out = ByteArray(total)
        fun putAscii(off: Int, s: String) { s.toByteArray(Charsets.US_ASCII).copyInto(out, off) }
        fun putInt(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte(); out[off+1] = ((v ushr 8) and 0xFF).toByte()
            out[off+2] = ((v ushr 16) and 0xFF).toByte(); out[off+3] = ((v ushr 24) and 0xFF).toByte()
        }
        fun putShort(off: Int, v: Int) { out[off] = (v and 0xFF).toByte(); out[off+1] = ((v ushr 8) and 0xFF).toByte() }
        putAscii(0, "RIFF"); putInt(4, riffSizeOverride ?: (36 + dataSize)); putAscii(8, "WAVE")
        putAscii(12, "fmt "); putInt(16, 16); putShort(20, 1); putShort(22, 1)
        putInt(24, 8000); putInt(28, 16000); putShort(32, 2); putShort(34, 16)
        putAscii(36, "data"); putInt(40, dataSizeOverride ?: dataSize)
        // data bytes already zero
        return out
    }

    @Test fun publishRenamesNonEmptyValidWav() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-publish").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            File(dir, partial).writeBytes(wavBytes(samples = 16))
            assertEquals("rec-a-1.wav", publishRecording(dir, partial))
            assertTrue(File(dir, "rec-a-1.wav").exists())
            assertFalse(File(dir, partial).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun publishDiscardsEmptyOrMissingPartial() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-discard").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            File(dir, partial).writeBytes(ByteArray(0))
            assertNull(publishRecording(dir, partial))
            assertFalse(File(dir, "rec-a-1.wav").exists())
            assertFalse(File(dir, partial).exists())
            // Missing partial publishes nothing and creates nothing.
            assertNull(publishRecording(dir, recordingPartialName("rec-b-2.wav")))
            assertFalse(File(dir, "rec-b-2.wav").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // fix-60: storage exhaustion mid-recording can leave a non-empty but
    // truncated WAV (header/data sizes overrun actual bytes). Such files must
    // NEVER be published as a finished recording.

    @Test fun publishDiscardsTruncatedWavWhenDataDeclaredLargerThanFile() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-trunc").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            // Header claims 800 bytes of data but only 16 bytes of payload present.
            val bytes = wavBytes(samples = 8)
            val truncated = bytes.copyOfRange(0, 44 + 16)
            // Patch data chunk size to claim the full 800 bytes (simulates a
            // header written for the intended size but payload cut short).
            fun putInt(off: Int, v: Int) {
                truncated[off] = (v and 0xFF).toByte(); truncated[off+1] = ((v ushr 8) and 0xFF).toByte()
                truncated[off+2] = ((v ushr 16) and 0xFF).toByte(); truncated[off+3] = ((v ushr 24) and 0xFF).toByte()
            }
            putInt(40, 800)  // data chunk declares 800 bytes
            putInt(4, 36 + 800) // RIFF size matches declared data
            File(dir, partial).writeBytes(truncated)
            assertTrue("fixture must be non-empty", File(dir, partial).length() > 0)
            assertNull(publishRecording(dir, partial))
            assertFalse(File(dir, "rec-a-1.wav").exists())
            assertFalse("truncated partial must be discarded", File(dir, partial).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun publishDiscardsWhenRiffSizeOverrunsActualFile() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-riff").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            // Valid small payload but RIFF container size claims a much bigger file.
            val bytes = wavBytes(samples = 8)
            fun putInt(off: Int, v: Int) {
                bytes[off] = (v and 0xFF).toByte(); bytes[off+1] = ((v ushr 8) and 0xFF).toByte()
                bytes[off+2] = ((v ushr 16) and 0xFF).toByte(); bytes[off+3] = ((v ushr 24) and 0xFF).toByte()
            }
            putInt(4, 36 + 800) // RIFF says 800 bytes of data follow header
            // but actual data chunk + bytes are only 16
            File(dir, partial).writeBytes(bytes)
            assertNull(publishRecording(dir, partial))
            assertFalse(File(dir, "rec-a-1.wav").exists())
            assertFalse(File(dir, partial).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun publishDiscardsRandomNonEmptyGarbage() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-garbage").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            File(dir, partial).writeBytes(ByteArray(128) { 0x41 })
            assertNull(publishRecording(dir, partial))
            assertFalse(File(dir, "rec-a-1.wav").exists())
            assertFalse(File(dir, partial).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun isPublishableRecordingWavAcceptsValidAndRejectsTruncated() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-valid").toFile()
        try {
            val ok = File(dir, "ok.wav").apply { writeBytes(wavBytes(samples = 32)) }
            assertTrue(isPublishableRecordingWav(ok))

            val truncated = File(dir, "trunc.wav").apply {
                val b = wavBytes(samples = 32)
                writeBytes(b.copyOfRange(0, b.size - 10)) // cut mid-payload
            }
            assertFalse(isPublishableRecordingWav(truncated))

            val badRiff = File(dir, "bad.wav").apply { writeBytes(wavBytes(samples = 8)) }
            // corrupt RIFF magic
            val bb = badRiff.readBytes(); bb[0] = 'X'.code.toByte(); badRiff.writeBytes(bb)
            assertFalse(isPublishableRecordingWav(badRiff))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun publishRefusesEscapingNames() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-escape").toFile()
        try {
            assertNull(publishRecording(dir, "../rec-a-1.partial.wav"))
            assertNull(publishRecording(dir, "rec-a-1.wav"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun tapConsentAloneIsNeverRemembered() {
        // The helper is stateless; a per-call tap cannot satisfy the gate
        // without the persisted opt-in, no matter how often it is supplied.
        repeat(3) {
            assertFalse(recordingConsentGiven(persistedConsent = false, explicitTapConsent = true))
        }
    }

    // Issue #60 gap fixes: orphan cleanup and hold-stop decision.

    @Test fun orphanCleanupDeletesOnlyPartials() {
        // Explicitly under the module build dir: no test temp files in /tmp.
        val parent = File("build/tmp").apply { mkdirs() }
        val dir = java.nio.file.Files.createTempDirectory(parent.toPath(), "es-rec-orphans").toFile()
        try {
            File(dir, "rec-a-1.partial.wav").writeBytes(byteArrayOf(1))
            File(dir, "rec-b-2.partial.wav").writeBytes(byteArrayOf(2))
            File(dir, "rec-c-3.wav").writeBytes(byteArrayOf(3))
            File(dir, "notes.txt").writeText("keep")
            File(dir, "sub").mkdirs()
            File(dir, "sub/rec-d-4.partial.wav").writeBytes(byteArrayOf(4))

            assertEquals(2, deleteOrphanedRecordingPartials(dir))

            assertFalse(File(dir, "rec-a-1.partial.wav").exists())
            assertFalse(File(dir, "rec-b-2.partial.wav").exists())
            assertTrue(File(dir, "rec-c-3.wav").exists())
            assertTrue(File(dir, "notes.txt").exists())
            // Not recursive: a partial in a subdirectory is not ours to delete.
            assertTrue(File(dir, "sub/rec-d-4.partial.wav").exists())
            // Second run finds nothing left.
            assertEquals(0, deleteOrphanedRecordingPartials(dir))
            assertEquals(0, deleteOrphanedRecordingPartials(File(dir, "missing")))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun listRecordingsShowsOnlyFinishedWavsNewestFirst() {
        val parent = File("build/tmp").apply { mkdirs() }
        val dir = java.nio.file.Files.createTempDirectory(parent.toPath(), "es-rec-list").toFile()
        try {
            val older = File(dir, "rec-a-100.wav").apply { writeBytes(byteArrayOf(1)); setLastModified(1_000L) }
            val newer = File(dir, "rec-b-200.wav").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(2_000L) }
            File(dir, "rec-c-300.partial.wav").writeBytes(byteArrayOf(9))
            File(dir, "notes.txt").writeText("keep")
            File(dir, "sub").mkdirs()
            File(dir, "sub/rec-d-400.wav").writeBytes(byteArrayOf(4))

            val listed = listRecordings(dir)
            assertEquals(listOf("rec-b-200.wav", "rec-a-100.wav"), listed.map { it.name })
            assertEquals(3L, listed[0].sizeBytes)
            assertEquals(2_000L, listed[0].modifiedMs)
            assertEquals(1_000L, listed[1].modifiedMs)
            assertTrue(older.exists() && newer.exists())
            assertEquals(emptyList<RecordingFileEntry>(), listRecordings(File(dir, "missing")))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun holdStopsRecordingOnlyForTheRecordedActiveCall() {
        assertFalse(holdStopsRecording(recordingActive = false, recordingCallId = "a", callKey = "a"))
        assertFalse(holdStopsRecording(recordingActive = true, recordingCallId = null, callKey = "a"))
        // A hold of another leg (secondary/conference peer) keeps recording.
        assertFalse(holdStopsRecording(recordingActive = true, recordingCallId = "a", callKey = "b"))
        assertTrue(holdStopsRecording(recordingActive = true, recordingCallId = "a", callKey = "a"))
    }
}
