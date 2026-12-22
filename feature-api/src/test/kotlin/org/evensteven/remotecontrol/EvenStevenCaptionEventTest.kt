package org.evensteven.remotecontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 caption events: exact one-line JSON, fixed key order, null preservation
 * and the log-sink redaction boundary (ring keeps text, logcat line does not).
 */
class EvenStevenCaptionEventTest {

    private fun json(event: EvenStevenEvent): String = EvenStevenEventJson.toJson(event)

    private fun partial() = EvenStevenEvent.Caption(
        tMono = 10L,
        tWall = 20L,
        screen = "incall",
        call = "call-1",
        kind = EvenStevenEvent.Caption.KIND_PARTIAL,
        side = EvenStevenEvent.Caption.SIDE_NEAR,
        utteranceId = 3L,
        text = "hello \"world\"\nline",
        startMs = 1500L,
        engine = "MOONSHINE",
    )

    @Test
    fun partial_exactJson_fixedKeyOrder() {
        val line = json(partial())
        assertFalse("single line", line.contains('\n'))
        assertEquals(
            "{\"t_mono\":10,\"t_wall\":20,\"screen\":\"incall\",\"type\":\"caption\"," +
                "\"call\":\"call-1\",\"side\":\"near\",\"kind\":\"partial\",\"utterance_id\":3," +
                "\"text\":\"hello \\\"world\\\"\\nline\",\"start_ms\":1500,\"end_ms\":null," +
                "\"engine\":\"MOONSHINE\",\"rms_dbfs\":null,\"dropped_ms\":null," +
                "\"gap_count\":null,\"rtf\":null,\"reason\":null}",
            line,
        )
        assertEquals("hello \"world\"\nline", JSONObject(line).getString("text"))
    }

    @Test
    fun final_carriesStartEndAndEngine() {
        val line = json(
            EvenStevenEvent.Caption(
                1, 2, "incall", call = "call-1", kind = "final", side = "far",
                utteranceId = 7, text = "done", startMs = 900, endMs = 900, engine = "MLKIT_ADVANCED",
            ),
        )
        val parsed = JSONObject(line)
        assertEquals("final", parsed.getString("kind"))
        assertEquals("far", parsed.getString("side"))
        assertEquals(900L, parsed.getLong("start_ms"))
        assertEquals(900L, parsed.getLong("end_ms"))
        assertEquals("MLKIT_ADVANCED", parsed.getString("engine"))
    }

    @Test
    fun gap_carriesLossFieldsAndNoText() {
        val line = json(
            EvenStevenEvent.Caption(
                1, 2, "incall", call = "call-1", kind = "gap", side = "near",
                startMs = 100, endMs = 350, droppedMs = 250, gapCount = 1, reason = "overflow",
            ),
        )
        val parsed = JSONObject(line)
        assertEquals("gap", parsed.getString("kind"))
        assertTrue(parsed.isNull("text"))
        assertEquals(250L, parsed.getLong("dropped_ms"))
        assertEquals(1, parsed.getInt("gap_count"))
        assertEquals("overflow", parsed.getString("reason"))
    }

    @Test
    fun speechNoText_carriesLevelAndLoss() {
        val line = json(
            EvenStevenEvent.Caption(
                1, 2, "incall", call = "call-1", kind = "speech_no_text", side = "near",
                startMs = 1000, endMs = 4200, rmsDbfs = -32.5f, droppedMs = 120, gapCount = 2,
                engine = "MOONSHINE",
            ),
        )
        val parsed = JSONObject(line)
        assertEquals(-32.5, parsed.getDouble("rms_dbfs"), 0.001)
        assertEquals(120L, parsed.getLong("dropped_ms"))
        assertEquals(2, parsed.getInt("gap_count"))
        assertFalse(line.contains("E-"))
    }

    @Test
    fun engineStalled_isEngineWideWhenSideIsNull() {
        val line = json(
            EvenStevenEvent.Caption(
                1, 2, "incall", call = "call-1", kind = "engine_stalled",
                reason = "all_backends", engine = null,
            ),
        )
        val parsed = JSONObject(line)
        assertTrue(parsed.isNull("side"))
        assertTrue(parsed.isNull("engine"))
        assertEquals("all_backends", parsed.getString("reason"))
    }

    @Test
    fun nonFiniteLevelsBecomeNull() {
        val line = json(
            EvenStevenEvent.Caption(
                1, 1, null, call = "call-1", kind = "speech_no_text",
                rmsDbfs = Float.NaN, rtf = Float.POSITIVE_INFINITY,
            ),
        )
        val parsed = JSONObject(line)
        assertTrue(parsed.isNull("rms_dbfs"))
        assertTrue(parsed.isNull("rtf"))
    }

    @Test
    fun type_registryIncludesCaption() {
        val line = json(partial())
        assertEquals("caption", JSONObject(line).getString("type"))
    }
}
