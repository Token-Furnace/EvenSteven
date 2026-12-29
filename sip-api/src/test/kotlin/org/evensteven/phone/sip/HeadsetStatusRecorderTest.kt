package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetStatusRecorderTest {

    @Test fun platformConstantsPinnedExactly() {
        assertEquals("STATE_AUDIO_DISCONNECTED (10)", HeadsetStatusRecorder.audioName(10)?.let { "$it (10)" })
        assertEquals("STATE_AUDIO_CONNECTING (11)", HeadsetStatusRecorder.audioName(11)?.let { "$it (11)" })
        assertEquals("STATE_AUDIO_CONNECTED (12)", HeadsetStatusRecorder.audioName(12)?.let { "$it (12)" })
        assertEquals("STATE_DISCONNECTED (0)", HeadsetStatusRecorder.connectionName(0)?.let { "$it (0)" })
        assertEquals("STATE_CONNECTING (1)", HeadsetStatusRecorder.connectionName(1)?.let { "$it (1)" })
        assertEquals("STATE_CONNECTED (2)", HeadsetStatusRecorder.connectionName(2)?.let { "$it (2)" })
        assertEquals("STATE_DISCONNECTING (3)", HeadsetStatusRecorder.connectionName(3)?.let { "$it (3)" })
        assertEquals("SCO_AUDIO_STATE_DISCONNECTED (0)", HeadsetStatusRecorder.scoName(0)?.let { "$it (0)" })
        assertEquals("SCO_AUDIO_STATE_CONNECTED (1)", HeadsetStatusRecorder.scoName(1)?.let { "$it (1)" })
        assertEquals("SCO_AUDIO_STATE_CONNECTING (2)", HeadsetStatusRecorder.scoName(2)?.let { "$it (2)" })
        assertEquals("SCO_AUDIO_STATE_ERROR (-1)", HeadsetStatusRecorder.scoName(-1)?.let { "$it (-1)" })
    }

    @Test fun statusLineShowsOnlyDeliveredThisCallExactlyAsReturned() {
        HeadsetStatusRecorder.reset()
        assertEquals("", HeadsetStatusRecorder.statusLine(0))
        HeadsetStatusRecorder.recordSco(0, 1_000)
        // delivered before the call window (since 2_000): nothing, never stale cross-call
        assertEquals("", HeadsetStatusRecorder.statusLine(2_000))
        HeadsetStatusRecorder.recordSco(0, 3_000)
        assertEquals("SCO_AUDIO_STATE_DISCONNECTED (0)", HeadsetStatusRecorder.statusLine(2_000))
        HeadsetStatusRecorder.recordAudio(10, 12, 4_000)
        val line = HeadsetStatusRecorder.statusLine(2_000)
        assertTrue(line.contains("STATE_AUDIO_DISCONNECTED (10)"))
        assertTrue(line.contains("SCO_AUDIO_STATE_DISCONNECTED (0)"))
        HeadsetStatusRecorder.reset()
        assertEquals("", HeadsetStatusRecorder.statusLine(0)) // fresh call: no stale status
    }

    @Test fun unknownValuesNeverGuessed() {
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordAudio(-1, -1, 1_000)
        HeadsetStatusRecorder.recordConnection(99, 1_000)
        HeadsetStatusRecorder.recordSco(-2, 1_000)
        assertEquals("", HeadsetStatusRecorder.statusLine(0))
    }

    @Test fun staleScoNotShownWhenAudioDeliveredLater() {
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(0, 1_000)
        HeadsetStatusRecorder.recordAudio(10, 12, 3_000)

        val line = HeadsetStatusRecorder.statusLine(2_000)

        assertTrue(line.contains("STATE_AUDIO_DISCONNECTED (10)"))
        assertFalse(line.contains("SCO_AUDIO_STATE"))
    }

    @Test fun freshFieldShownWhenAnotherFieldIsStale() {
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(0, 1_000)
        HeadsetStatusRecorder.recordConnection(2, 2_000)

        val line = HeadsetStatusRecorder.statusLine(2_000)

        assertTrue(line.contains("STATE_CONNECTED (2)"))
        assertFalse(line.contains("SCO_AUDIO_STATE"))
    }

    @Test fun refusedVoiceLinkTable() {
        HeadsetStatusRecorder.reset()
        // nothing delivered: cannot wait forever, the policy's failed notice settles it
        assertTrue(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(0, 1_000) // SCO disconnected = refused
        assertTrue(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(-1, 1_000) // SCO error = refused
        assertTrue(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordAudio(10, 12, 1_000) // profile audio disconnected = refused
        assertTrue(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordConnection(0, 1_000) // profile disconnected = refused
        assertTrue(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(2, 1_000) // still connecting: not a refusal yet
        assertFalse(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordAudio(11, 10, 1_000) // audio connecting: not a refusal yet
        assertFalse(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordSco(1, 1_000) // SCO connected: never a refusal
        assertFalse(HeadsetStatusRecorder.refusedVoiceLink())
        HeadsetStatusRecorder.reset()
        HeadsetStatusRecorder.recordAudio(12, 11, 1_000)
        assertFalse(HeadsetStatusRecorder.refusedVoiceLink())
    }
}
