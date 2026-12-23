package org.evensteven.phone.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #834 `events.poll` payload: strict, fail-closed, defaults documented. */
class EventsPollPayloadTest {

    @Test
    fun emptyPayload_usesDefaults() {
        assertEquals(EventsPollQuery(0L, EVENTS_POLL_DEFAULT_MAX, 0L), parseEventsPollPayload(""))
        assertEquals(EventsPollQuery(0L, EVENTS_POLL_DEFAULT_MAX, 0L), parseEventsPollPayload("{}"))
    }

    @Test
    fun fullQuery_parses() {
        assertEquals(
            EventsPollQuery(after = 5L, max = 10, waitMs = 500L),
            parseEventsPollPayload("{\"after\":5,\"max\":10,\"waitMs\":500}"),
        )
    }

    @Test
    fun unknownKey_isRejected() {
        assertNull(parseEventsPollPayload("{\"after\":1,\"cursor\":2}"))
    }

    @Test
    fun outOfRangeValues_areRejected() {
        assertNull(parseEventsPollPayload("{\"after\":-1}"))
        assertNull(parseEventsPollPayload("{\"max\":0}"))
        assertNull(parseEventsPollPayload("{\"max\":${EVENTS_POLL_MAX_MAX + 1}}"))
        assertNull(parseEventsPollPayload("{\"waitMs\":-1}"))
        assertNull(parseEventsPollPayload("{\"waitMs\":${EVENTS_POLL_MAX_WAIT_MS + 1}}"))
    }

    @Test
    fun nonIntegerValues_areRejected() {
        assertNull(parseEventsPollPayload("{\"after\":\"1\"}"))
        assertNull(parseEventsPollPayload("{\"after\":1.5}"))
        assertNull(parseEventsPollPayload("{\"after\":true}"))
    }

    @Test
    fun malformedJson_isRejected() {
        assertNull(parseEventsPollPayload("not json"))
        assertNull(parseEventsPollPayload("[1,2]"))
    }
}
