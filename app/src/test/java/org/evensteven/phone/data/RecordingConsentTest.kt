package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionsEngine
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
        assertEquals(CaptionsEngine.AUTO, AppSettings().captionsEngine)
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

    @Test fun publishRenamesNonEmptyPartial() {
        val dir = java.nio.file.Files.createTempDirectory("es-rec-publish").toFile()
        try {
            val partial = recordingPartialName("rec-a-1.wav")
            File(dir, partial).writeBytes(byteArrayOf(1, 2, 3))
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
