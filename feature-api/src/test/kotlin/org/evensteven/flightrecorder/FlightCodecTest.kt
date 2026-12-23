package org.evensteven.flightrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codec tests (issue #744 slice 1): canonical key order, RFC 8259 hostile
 * strings (surrogates, control chars, hex escapes) round trip, parse strictness.
 */
class FlightCodecTest {

    private fun ev(
        seq: Long = 1842,
        wall: String = "2026-12-20T17:05:23.412Z",
        mono: Long = 987654321,
        boot: Long = 14,
        pid: Int = 12276,
        src: FlightSource = FlightSource.SMS_RX,
        code: FlightCode = SmsRxCode.DELIVER_INTENT,
        sub: Int? = 3,
        slot: Int? = 0,
        id: String? = "rx-000213",
        f: Map<String, Any?> = emptyMap(),
    ) = FlightEvent(
        seq = seq, wall = wall, mono = mono, boot = boot, pid = pid,
        src = src, code = code, sub = sub, slot = slot, id = id, f = f,
    )

    @Test
    fun canonical_line_matches_spec_example_key_order() {
        val f = mapOf(
            "pdus" to 1L,
            "format" to "3gpp",
            "from" to "+15551234567",
            "bytes" to 153L,
            "sc_time" to "2026-12-20T17:05:21Z",
            "udh" to "0003CD0705",
            "concat" to mapOf("ref" to 205L, "seq" to 5L, "count" to 7L),
            "pdu_hex" to listOf("07..."),
            "msgid" to 4711L,
        )
        val event = ev(f = f)
        val expected = "{\"v\":1,\"seq\":1842,\"wall\":\"2026-12-20T17:05:23.412Z\"," +
            "\"mono\":987654321,\"boot\":14,\"pid\":12276,\"src\":\"sms.rx\"," +
            "\"code\":\"DELIVER_INTENT\",\"sub\":3,\"slot\":0,\"id\":\"rx-000213\"," +
            "\"f\":{\"pdus\":1,\"format\":\"3gpp\",\"from\":\"+15551234567\",\"bytes\":153," +
            "\"sc_time\":\"2026-12-20T17:05:21Z\",\"udh\":\"0003CD0705\"," +
            "\"concat\":{\"ref\":205,\"seq\":5,\"count\":7},\"pdu_hex\":[\"07...\"],\"msgid\":4711}}"
        assertEquals(expected, FlightCodec.encode(event))
        assertEquals(expected + "\n", FlightCodec.encodeLine(event))
    }

    @Test
    fun optional_fields_omitted_when_null() {
        val event = ev(sub = null, slot = null, id = null, f = emptyMap())
        val json = FlightCodec.encode(event)
        assertEquals(-1, json.indexOf("\"sub\""))
        assertEquals(-1, json.indexOf("\"slot\""))
        assertEquals(-1, json.indexOf("\"id\""))
        assertTrue(json.contains("\"f\":{}"))
        // fixed order: f last
        assertTrue(json.indexOf("\"f\":{}") > json.indexOf("\"code\""))
    }

    @Test
    fun round_trip_hostile_strings_surrogates_control_chars_hex() {
        val hostile = listOf(
            "quote\"back\\slash",
            "tab\tnl\ncr\r",
            "bell\bformfeed\u000C",
            "\u0000\u0001\u001f\u007f",
            "loneHigh\uD83D",
            "loneLow\uDC00",
            "pair\uD83D\uDE00",
            "emoji\uD83D\uDE00x",
            "rtl עברית ok",
            "hex\u0041\u00e9\u4e2d",
            "slash/",
            "solidus sep",
        )
        for (s in hostile) {
            val event = ev(id = s, f = mapOf("s" to s, "nested" to mapOf("deep" to listOf(s))))
            val json = FlightCodec.encode(event)
            val back = FlightCodec.parse(json)
            assertEquals(event, back)
            assertEquals(s, back.id)
            assertEquals(s, back.f["s"])
        }
    }

    @Test
    fun round_trip_f_values_numbers_booleans_null_lists_maps() {
        val f = mapOf(
            "long" to 4711L,
            "neg" to -99L,
            "double" to 3.14,
            "exp" to 1.5e10,
            "boolTrue" to true,
            "boolFalse" to false,
            "nullv" to null,
            "list" to listOf(1L, "two", true, null, listOf(3L)),
            "map" to mapOf("a" to 1L, "b" to mapOf("c" to "d")),
            "emptyList" to emptyList<Any?>(),
            "emptyMap" to emptyMap<String, Any?>(),
        )
        val event = ev(f = f)
        val back = FlightCodec.parse(FlightCodec.encode(event))
        assertEquals(event, back)
        assertEquals(4711L, back.f["long"])
        assertEquals(3.14, back.f["double"])
    }

    @Test
    fun control_chars_escaped_lowercase_hex_well_formed() {
        val event = ev(id = "c\u0000\u001f", f = mapOf("ctl" to "\u0000\u0001\u001f"))
        val json = FlightCodec.encode(event)
        assertTrue(json.contains("\\u0000"))
        assertTrue(json.contains("\\u001f"))
        // reparse stays equal and well-formed UTF-8
        assertEquals(event, FlightCodec.parse(json))
    }

    @Test
    fun parse_accepts_uppercase_hex_escapes_and_rejects_bad_json() {
        val line = "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3," +
            "\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}}"
        val event = FlightCodec.parse(line)
        assertEquals(5L, event.seq)
        assertEquals("A", event.wall)
        assertEquals(FlightSource.SMS_RX, event.src)
        assertEquals(SmsRxCode.STORED, event.code)

        val upper = line.replace("\"A\"", "\"\\u0041\"")
        assertEquals(event, FlightCodec.parse(upper))

        val bad = listOf(
            "{not json",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\"}",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}} extra",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{},\"zz\":1}",
            "{\"v\":2,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}}",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"nope\",\"code\":\"STORED\",\"f\":{}}",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"NOPE\",\"f\":{}}",
            "{\"v\":1,\"seq\":\"x\",\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}}",
            "{\"v\":1,\"seq\":05,\"wall\":\"A\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}}",
            "{\"v\":1,\"seq\":5,\"wall\":\"A\\q\",\"mono\":1,\"boot\":2,\"pid\":3,\"src\":\"sms.rx\",\"code\":\"STORED\",\"f\":{}}",
        )
        for (b in bad) {
            assertThrows(FlightCodec.FlightCodecException::class.java) { FlightCodec.parse(b) }
        }
    }

    @Test
    fun future_sources_have_no_codes() {
        assertThrows(FlightCodec.FlightCodecException::class.java) {
            FlightCodec.parse("{\"v\":1,\"seq\":1,\"wall\":\"A\",\"mono\":1,\"boot\":1,\"pid\":1,\"src\":\"power\",\"code\":\"X\",\"f\":{}}")
        }
    }

    @Test
    fun code_source_mismatch_rejected_at_construction() {
        assertThrows(IllegalArgumentException::class.java) {
            FlightEvent(seq = 1, wall = "w", mono = 1, boot = 1, pid = 1,
                src = FlightSource.RECORDER, code = SmsRxCode.FINISHED)
        }
    }

    @Test
    fun wall_mono_boot_exact_format() {
        assertEquals("1970-01-01T00:00:00.000Z", FlightWall.formatUtcMs(0L))
        assertEquals("2025-01-20T19:05:23.412Z", FlightWall.formatUtcMs(1737399923412L))
        assertEquals("2000-02-29T00:00:00.000Z", FlightWall.formatUtcMs(951782400000L))
        assertEquals("2025-01-01T00:00:00.123Z", FlightWall.formatUtcMs(1735689600123L))
        val event = ev(wall = FlightWall.formatUtcMs(1737399923412L), mono = 987654321L, boot = 14L, pid = 12276)
        val json = FlightCodec.encode(event)
        assertTrue(json.contains("\"wall\":\"2025-01-20T19:05:23.412Z\""))
        assertTrue(json.contains("\"mono\":987654321"))
        assertTrue(json.contains("\"boot\":14"))
        assertTrue(json.contains("\"pid\":12276"))
    }
}
