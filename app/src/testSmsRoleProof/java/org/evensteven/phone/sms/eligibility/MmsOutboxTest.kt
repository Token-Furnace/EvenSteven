package org.evensteven.phone.sms.eligibility

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real behaviour of the sent-row states: who may overwrite whom, and what a broken message store does. */
class MmsOutboxTest {
    private val sent = 2
    private val outboxBox = 4
    private val failed = 5

    private open inner class Store(vararg start: Pair<Long, Int>) : MmsOutbox.Rows {
        val box = java.util.concurrent.ConcurrentHashMap(mapOf(*start))
        val respSt = java.util.concurrent.ConcurrentHashMap<Long, Int>()
        override fun waiting() = box.filterValues { it == outboxBox }.keys.toList()
        override fun claimFailed(row: Long): Int? = if (box[row] == failed && (respSt[row] ?: 0) >= 0) 1.also { box[row] = outboxBox } else null
        override fun write(row: Long, box: Int, respSt: Int?, onlyIfWaiting: Boolean): Boolean {
            if (onlyIfWaiting && this.box[row] != outboxBox) return false
            this.box[row] = box
            if (respSt == null) this.respSt.remove(row) else this.respSt[row] = respSt
            return true
        }
    }

    private fun outbox() = MmsOutbox(Any(), { 1_000L }, {})

    @Test
    fun aResultAndTheCleanUpNeverInterleave() {
        val cleanUpRead = CountDownLatch(1)
        val resultWritten = CountDownLatch(1)
        // Both sides wait for each other at the worst moment. The clean-up here
        // ignores onlyIfWaiting, so only the shared lock can protect the row.
        val store = object : Store(7L to outboxBox) {
            override fun waiting() = super.waiting().also { cleanUpRead.countDown(); resultWritten.await(400, TimeUnit.MILLISECONDS) }
            override fun write(row: Long, box: Int, respSt: Int?, onlyIfWaiting: Boolean): Boolean {
                if (box == sent) cleanUpRead.await(400, TimeUnit.MILLISECONDS)
                val written = super.write(row, box, respSt, onlyIfWaiting = false)
                if (box == sent) resultWritten.countDown()
                return written
            }
        }
        val rows = outbox().apply { started(7) }
        val result = thread { rows.settle(store, 7, sent, 0x80) }
        Thread.sleep(100)
        val cleanUp = thread { rows.settleAbandoned(store) }
        result.join(); cleanUp.join()
        assertEquals("sent must stay sent", sent, store.box[7L])
        assertEquals(0x80, store.respSt[7L])
    }

    @Test
    fun theCleanUpOnlyTouchesRowsStillWaiting() {
        // The result arrives from elsewhere after the list was read.
        val store = object : Store(7L to outboxBox, 8L to outboxBox) {
            override fun waiting() = super.waiting().also { box[7L] = sent }
        }
        outbox().settleAbandoned(store)
        assertEquals(sent, store.box[7L])
        assertEquals(failed, store.box[8L])
        assertEquals(-1, store.respSt[8L])
        assertNull("not confirmed is never sent again", outbox().claim(store, 8))
    }

    @Test
    fun aRunningSendIsLeftAloneAndADoubleRetryClaimsOnce() {
        val store = Store(7L to failed)
        val rows = outbox()
        assertEquals(1, rows.claim(store, 7))
        assertNull(rows.claim(store, 7))
        rows.settleAbandoned(store)
        assertEquals(outboxBox, store.box[7L])
    }

    @Test
    fun abandonedRowsAreReportedOnceEachForTheFailureNotice() {
        // #1117: every row the clean-up settles as not confirmed must be
        // reported exactly once so the caller can post the shade notice;
        // a row that is no longer waiting is not reported again.
        val store = object : Store(7L to outboxBox, 8L to outboxBox) {
            override fun waiting() = super.waiting().also { box[7L] = sent }
        }
        val reported = mutableListOf<Long>()
        val rows = outbox()
        rows.settleAbandoned(store) { reported += it }
        assertEquals(listOf(8L), reported)
        assertEquals(failed, store.box[8L])
        rows.settleAbandoned(store) { reported += it }
        assertEquals("no second notice for a settled row", listOf(8L), reported)
    }

    @Test
    fun aBrokenMessageStoreDuringRetryIsARefusalNotACrash() {
        val logged = mutableListOf<String>()
        val store = object : Store(7L to failed) {
            override fun claimFailed(row: Long): Int? = throw IllegalStateException("private detail")
            override fun waiting(): List<Long> = throw IllegalStateException("private detail")
            override fun write(row: Long, box: Int, respSt: Int?, onlyIfWaiting: Boolean) = throw IllegalStateException("private detail")
        }
        val rows = MmsOutbox(Any(), { 1_000L }, { logged += it })
        assertNull(rows.claim(store, 7))
        rows.settle(store, 7, failed)
        rows.settleAbandoned(store)
        assertEquals(3, logged.size)
        assertTrue("categories only", logged.none { "private" in it })
    }
}
