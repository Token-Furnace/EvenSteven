package org.evensteven.remotecontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/**
 * #834 events.poll feed: ring paging by absolute cursor, loss reporting after
 * eviction, long-poll wake-up and the page JSON the remote API returns.
 */
class EvenStevenEventFeedTest {

    private fun text(s: String, t: Long = 0) = EvenStevenEvent.Text(t, t, null, "toast", s)

    @Test
    fun emptyRing_pageIsEmptyAndKeepsCursor() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        val page = ring.page(after = 0, max = 10)
        assertEquals(0L, page.firstIndex)
        assertEquals(0L, page.nextIndex)
        assertEquals(0L, page.lost)
        assertTrue(page.events.isEmpty())
    }

    @Test
    fun pageReturnsEventsAfterCursorOldestFirst() {
        val ring = EvenStevenEventRingBuffer(capacity = 8)
        for (i in 1..5) ring.record(text("e$i"))
        val page = ring.page(after = 2, max = 10)
        assertEquals(2L, page.firstIndex)
        assertEquals(5L, page.nextIndex)
        assertEquals(0L, page.lost)
        assertEquals(listOf("e3", "e4", "e5"), page.events.map { (it as EvenStevenEvent.Text).text })
    }

    @Test
    fun pageRespectsMaxAndNextCursor() {
        val ring = EvenStevenEventRingBuffer(capacity = 8)
        for (i in 1..5) ring.record(text("e$i"))
        val page = ring.page(after = 0, max = 2)
        assertEquals(0L, page.firstIndex)
        assertEquals(5L, page.nextIndex)
        assertEquals(listOf("e1", "e2"), page.events.map { (it as EvenStevenEvent.Text).text })
    }

    @Test
    fun cursorBehindRetainedWindow_reportsLostAndReturnsTail() {
        val ring = EvenStevenEventRingBuffer(capacity = 3)
        for (i in 1..6) ring.record(text("e$i"))
        val page = ring.page(after = 1, max = 10)
        // 2 events were evicted since the cursor (indices 1 and 2; retained 3..5)
        assertEquals(2L, page.lost)
        assertEquals(3L, page.firstIndex)
        assertEquals(6L, page.nextIndex)
        assertEquals(listOf("e4", "e5", "e6"), page.events.map { (it as EvenStevenEvent.Text).text })
    }

    @Test
    fun cursorAheadOfRing_yieldsEmptyPageWithSameCursor() {
        val ring = EvenStevenEventRingBuffer(capacity = 3)
        ring.record(text("e1"))
        val page = ring.page(after = 9, max = 10)
        assertTrue(page.events.isEmpty())
        assertEquals(9L, page.nextIndex)
    }

    @Test
    fun longPollWakesWhenEventIsRecorded() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        val writer = thread {
            Thread.sleep(30)
            ring.record(text("late"))
        }
        val started = System.currentTimeMillis()
        val page = ring.poll(after = 0, max = 10, waitMs = 2_000)
        writer.join()
        assertTrue("waited for the event", System.currentTimeMillis() - started >= 20)
        assertEquals(listOf("late"), page.events.map { (it as EvenStevenEvent.Text).text })
        assertEquals(1L, page.nextIndex)
    }

    @Test
    fun longPollTimesOutEmpty() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        val started = System.currentTimeMillis()
        val page = ring.poll(after = 0, max = 10, waitMs = 50)
        assertTrue(page.events.isEmpty())
        assertTrue(System.currentTimeMillis() - started >= 40)
    }

    @Test
    fun longPollReturnsImmediatelyWhenEventsExist() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        ring.record(text("ready"))
        val page = ring.poll(after = 0, max = 10, waitMs = 5_000)
        assertEquals(1, page.events.size)
    }

    @Test
    fun pageJson_shapeAndEscaping() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        ring.record(EvenStevenEvent.Text(1, 2, null, "toast", "a\"b"))
        val json = EvenStevenEventJson.pageToJson(ring.page(after = 0, max = 10))
        assertEquals(
            "{\"v\":1,\"first\":0,\"next\":1,\"lost\":0,\"events\":[" +
                "{\"t_mono\":1,\"t_wall\":2,\"screen\":null,\"type\":\"text\"," +
                "\"kind\":\"toast\",\"text\":\"a\\\"b\"}]}",
            json,
        )
        val parsed = JSONObject(json)
        assertEquals(1, parsed.getJSONArray("events").length())
    }

    @Test
    fun pageJson_emptyPage() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        assertEquals(
            "{\"v\":1,\"first\":3,\"next\":3,\"lost\":0,\"events\":[]}",
            EvenStevenEventJson.pageToJson(ring.page(after = 3, max = 10)),
        )
    }

    @Test
    fun pageJsonByteBudget_truncatesAndPointsNextAtTheFirstOmittedEvent() {
        val ring = EvenStevenEventRingBuffer(capacity = 8)
        for (i in 1..3) ring.record(EvenStevenEvent.Text(1, 1, null, "toast", "x".repeat(200)))
        val json = EvenStevenEventJson.pageToJson(ring.page(after = 0, max = 10), maxBytes = 250)
        val parsed = JSONObject(json)
        assertEquals(0, parsed.getInt("first"))
        assertEquals(1, parsed.getJSONArray("events").length())
        assertEquals(1, parsed.getInt("next"))
        // The next poll resumes at the first omitted event, not past it.
        assertEquals(1L, ring.page(after = parsed.getLong("next"), max = 10).firstIndex)
    }
}
