package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Executable regression for the production decision behind
 * [MmsLive.notifyDownloadFailed] (#1417): injected callbacks
 * ([DownloadFailedEnv]) run the real decision on the host JVM, so a mutation
 * that ignores !isValid (or the update count) fails here instead of hiding
 * behind source-token assertions.
 *
 * Proven behaviours: a persisted pending row alerts exactly once; update
 * returning 0 or throwing stays quiet and never alerts; an invalid row type, a
 * missing row, a resolver crash or row < 0 never alerts; the quiet mark
 * persists the failure mark but posts no alert.
 */
class MmsDownloadFailedDecisionTest {

    private open class Probe : DownloadFailedEnv {
        var rowType: DownloadFailedRowType? = DownloadFailedRowType(true, 130)
        var rowTypeThrow: RuntimeException? = null
        var markFailedReturn = 1
        var markFailedThrow: RuntimeException? = null
        val markFailedRows = mutableListOf<Pair<Long, Boolean>>()
        var quiet: Set<Long> = emptySet()
        var sender: String? = "+15550001111"
        var senderThrow: RuntimeException? = null
        val failureTexts = mutableListOf<Int>()
        var alertThrow: RuntimeException? = null
        val alerts = mutableListOf<Triple<Int, String, String>>()

        override fun queryRowType(row: Long): DownloadFailedRowType? {
            rowTypeThrow?.let { throw it }
            return rowType
        }

        override fun markFailed(row: Long, permanent: Boolean): Int {
            markFailedRows.add(row to permanent)
            markFailedThrow?.let { throw it }
            return markFailedReturn
        }

        override fun quietRows(): Set<Long> = quiet
        override fun sender(row: Long): String? {
            senderThrow?.let { throw it }
            return sender
        }

        override fun failureText(resId: Int): String {
            failureTexts.add(resId)
            return "wording:$resId"
        }

        override fun alert(sub: Int, from: String, body: String) {
            alertThrow?.let { throw it }
            alerts.add(Triple(sub, from, body))
        }
    }

    @Test
    fun persistedPendingRowAlertsExactlyOnce() {
        val env = Probe()
        assertTrue("valid pending row that persists must alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertEquals("alert posted exactly once", 1, env.alerts.size)
        assertEquals("failure mark persisted once on the row", listOf(7L to false), env.markFailedRows)
        assertEquals("temporary failure wording", R.string.messages_mms_download_failed, env.failureTexts.single())
        assertEquals("alert carries the conversation sender", "+15550001111", env.alerts.single().second)
        assertEquals("alert carries the failure wording", "wording:${R.string.messages_mms_download_failed}", env.alerts.single().third)
        assertEquals("alert on the arriving subscription", 2, env.alerts.single().first)
    }

    @Test
    fun permanentFailureUsesPictureUnavailableWording() {
        val env = Probe()
        assertTrue(notifyDownloadFailedDecision(7L, 2, permanent = true, env))
        assertEquals(R.string.messages_mms_picture_unavailable, env.failureTexts.single())
        assertEquals(listOf(7L to true), env.markFailedRows)
    }

    @Test
    fun unknownSenderFallsBackToUnknownSenderToken() {
        val env = Probe().apply { sender = null }
        assertTrue(notifyDownloadFailedDecision(7L, 2, false, env))
        assertEquals(MmsRules.UNKNOWN_SENDER, env.alerts.single().second)
    }

    @Test
    fun updateReturningZeroStaysQuietAndNeverAlerts() {
        val env = Probe().apply { markFailedReturn = 0 }
        assertFalse("store that persisted nothing must not alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue("no alert when the update count is 0", env.alerts.isEmpty())
        assertEquals("persistence still attempted once", listOf(7L to false), env.markFailedRows)
        assertTrue("no wording resolved when quiet", env.failureTexts.isEmpty())
    }

    @Test
    fun updateThrowingStaysQuietAndNeverAlerts() {
        val env = Probe().apply { markFailedThrow = RuntimeException("store boom") }
        assertFalse("store crash must not alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue("no alert when the store throws", env.alerts.isEmpty())
        assertEquals("persistence attempted once before the crash", listOf(7L to false), env.markFailedRows)
    }

    @Test
    fun resolverQueryThrowingStaysQuietAndNeverAlerts() {
        val env = Probe().apply { rowTypeThrow = RuntimeException("resolver boom") }
        assertFalse("resolver crash must not alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue("no alert when the resolver throws", env.alerts.isEmpty())
        assertTrue("no persistence attempted before the row type is known", env.markFailedRows.isEmpty())
    }

    @Test
    fun nonPendingRowTypeNeverAlerts() {
        val env = Probe().apply { rowType = DownloadFailedRowType(true, 132) }
        assertFalse("a stored message row must not alert a download failure", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue(env.alerts.isEmpty())
        assertTrue(env.markFailedRows.isEmpty())
    }

    @Test
    fun emptyCursorNeverAlerts() {
        val env = Probe().apply { rowType = DownloadFailedRowType(false, -1) }
        assertFalse("a cursor without rows must not alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue(env.alerts.isEmpty())
        assertTrue(env.markFailedRows.isEmpty())
    }

    @Test
    fun missingCursorNeverAlerts() {
        val env = Probe().apply { rowType = null }
        assertFalse("a query without cursor must not alert", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue(env.alerts.isEmpty())
        assertTrue(env.markFailedRows.isEmpty())
    }

    @Test
    fun negativeRowNeverAlertsAndTouchesNothing() {
        val env = Probe()
        assertFalse("a row that never existed must not alert", notifyDownloadFailedDecision(-1L, 2, false, env))
        assertTrue(env.alerts.isEmpty())
        assertTrue(env.markFailedRows.isEmpty())
        assertTrue(env.failureTexts.isEmpty())
    }

    @Test
    fun quietRowPersistsTheMarkButPostsNoAlert() {
        val env = Probe().apply { quiet = setOf(7L) }
        assertFalse("our own silent retry must not alert the owner", notifyDownloadFailedDecision(7L, 2, false, env))
        assertTrue(env.alerts.isEmpty())
        assertEquals("the failure mark is persisted even for a quiet row", listOf(7L to false), env.markFailedRows)
    }

    @Test
    fun senderCrashPropagatesLikeProduction() {
        val env = Probe().apply { senderThrow = RuntimeException("people boom") }
        assertThrows(RuntimeException::class.java) { notifyDownloadFailedDecision(7L, 2, false, env) }
    }

    @Test
    fun wordingCrashPropagatesLikeProduction() {
        val env = object : Probe() {
            override fun failureText(resId: Int): String = throw RuntimeException("string boom")
        }
        assertThrows(RuntimeException::class.java) { notifyDownloadFailedDecision(7L, 2, false, env) }
    }

    @Test
    fun alertCrashPropagatesLikeProduction() {
        val env = Probe().apply { alertThrow = RuntimeException("notice boom") }
        assertThrows(RuntimeException::class.java) { notifyDownloadFailedDecision(7L, 2, false, env) }
    }
}
