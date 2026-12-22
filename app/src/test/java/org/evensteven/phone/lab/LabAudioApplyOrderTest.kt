package org.evensteven.phone.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #845 apply-order policy: `Core.setRecordFile()` may only run once the audio
 * stream has started. In liblinphone 5.4.129 it calls `audio_stream_record()`
 * for any existing call stream, which dereferences the stream's `soundwrite`
 * filter before `audio_stream_start_full()` creates it (tombstone:
 * `ms_filter_get_id` <- `audio_stream_record` <- `CoreImpl_setRecordFile`).
 * The real engine ordering is proven on the emulator; this pins the policy
 * the engine executes via [labAudioSteps].
 */
class LabAudioApplyOrderTest {

    private val record = "/data/user/0/org.evensteven.phone/files/lab-audio/downlink.wav"

    @Test
    fun `record file is never applied before the stream runs`() {
        assertFalse(LabAudioStep.RECORD_FILE in labAudioSteps(LabAudioStage.CALL_CREATED, record))
        assertFalse(LabAudioStep.RECORD_FILE in labAudioSteps(LabAudioStage.CALL_CREATED, null))
    }

    @Test
    fun `call creation applies use files first then the source`() {
        assertEquals(
            listOf(LabAudioStep.USE_FILES, LabAudioStep.PLAY_FILE),
            labAudioSteps(LabAudioStage.CALL_CREATED, record)
        )
    }

    @Test
    fun `stream running re-asserts the source and then opens the record file`() {
        assertEquals(
            listOf(LabAudioStep.PLAY_FILE, LabAudioStep.RECORD_FILE),
            labAudioSteps(LabAudioStage.STREAM_RUNNING, record)
        )
    }

    @Test
    fun `no record step without a record path`() {
        assertEquals(
            listOf(LabAudioStep.PLAY_FILE),
            labAudioSteps(LabAudioStage.STREAM_RUNNING, null)
        )
    }
}
