package org.evensteven.phone.spamlist

import java.io.ByteArrayInputStream
import java.io.InterruptedIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** Audit gap: the 5 MB download cap inside [SpamListStore.readCapped]. Synthetic bytes only. */
class SpamListAuditReadCappedTest {

    @Test fun oneByteOverTheCapThrowsTooLarge() {
        val cap = 5 * 1024 * 1024
        val input = ByteArrayInputStream(ByteArray(cap + 1))
        try {
            SpamListStore.readCapped(input)
            fail("expected TooLargeException")
        } catch (_: TooLargeException) {
        }
    }

    @Test fun exactlyTheCapPasses() {
        val cap = 5 * 1024 * 1024
        val out = SpamListStore.readCapped(ByteArrayInputStream(ByteArray(cap)))
        assertEquals(cap, out.size)
    }

    @Test fun anInterruptedDownloadThrowsInterrupted() {
        Thread.currentThread().interrupt()
        try {
            SpamListStore.readCapped(ByteArrayInputStream(ByteArray(4096)))
            fail("expected InterruptedIOException")
        } catch (_: InterruptedIOException) {
        } finally {
            Thread.interrupted()
        }
    }
}
