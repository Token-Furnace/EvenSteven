package org.evensteven.phone.sms

import java.io.File
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #41: per-part carrier reports, also late ones, decide what the stored text says. */
class SmsReportLedgerTest {

    private class MapStore : SmsReportStore {
        val saved = mutableMapOf<Long, String>()
        override fun rows() = saved.keys.toSet()
        override fun read(row: Long) = saved[row]
        override fun write(row: Long, text: String?) {
            if (text == null) saved.remove(row) else saved[row] = text
        }
    }

    private val disk = MapStore()
    private val late = mutableListOf<Long>()
    private var stored = true
    private val written = mutableListOf<Pair<Long, TextRowState>>()

    /** A new process: only [disk] is carried over. */
    private fun process() = SmsRowReports(SmsReportLedger(disk), { late += it }) { row, state -> written += row to state; stored }

    private fun part(index: Int, message: String = "m") = OutgoingSmsPartId(message, index)
    private fun rowNow() = written.last().second

    @Test
    fun lateReportsCorrectTheRowAfterProcessRestart() {
        process().apply { open(7, 1, "m", 2) }.settle(7, dispatched = false, unknown = true)
        assertEquals(TextRowState.UNCONFIRMED, rowNow())

        process().report(7, part(0), PartReport.SENT)
        assertEquals("half an answer changes nothing", 1, written.size)
        process().report(7, part(1), PartReport.SENT)
        assertEquals(TextRowState.SENT, rowNow())
        process().report(7, part(0), PartReport.DELIVERED)
        assertEquals("one part still open", TextRowState.SENT, rowNow())
        process().report(7, part(1), PartReport.DELIVERED)
        assertEquals(TextRowState.DELIVERED, rowNow())
    }

    @Test
    fun oneFailedPartFailsTheWholeTextWhateverTheOthersSay() {
        for (failure in listOf(PartReport.REFUSED, PartReport.NOT_DELIVERED)) {
            val reports = process().apply { open(7, 1, "m", 3); settle(7, dispatched = false, unknown = true) }
            reports.report(7, part(1), failure)
            assertEquals("others still unknown", TextRowState.FAILED, rowNow())
            reports.report(7, part(0), PartReport.DELIVERED)
            reports.report(7, part(2), PartReport.DELIVERED)
            assertEquals(TextRowState.FAILED, rowNow())
        }
    }

    @Test
    fun lateDeliveryFailureTurnsASentTextIntoAFailedOne() {
        val reports = process().apply { open(7, 1, "m", 1) }
        reports.report(7, part(0), PartReport.SENT)
        reports.settle(7, dispatched = true, unknown = false)
        assertEquals(TextRowState.SENT, rowNow())
        process().report(7, part(0), PartReport.NOT_DELIVERED)
        assertEquals(TextRowState.FAILED, rowNow())
    }

    @Test
    fun duplicateAndReorderedReportsAreHarmless() {
        val reports = process().apply { open(7, 1, "m", 2); settle(7, dispatched = true, unknown = false) }
        repeat(3) { reports.report(7, part(0), PartReport.DELIVERED) }
        assertEquals("three reports of one part are not two parts", TextRowState.SENT, rowNow())
        reports.report(7, part(1), PartReport.DELIVERED)
        val before = disk.saved.toMap()
        for (late in PartReport.entries) reports.report(7, part(0), late)
        assertEquals(TextRowState.DELIVERED, rowNow())
        assertEquals(before, disk.saved)
    }

    @Test
    fun theRowIsLeftAloneUntilTheSendCallEnds() {
        val reports = process().apply { open(7, 1, "m", 2) }
        reports.report(7, part(0), PartReport.REFUSED)
        assertTrue("a running send must not be offered for retry", written.isEmpty())
        assertFalse(reports.recover(7))
        reports.settle(7, dispatched = false, unknown = true)
        assertEquals("the definite answer beats the timeout", TextRowState.FAILED, rowNow())
    }

    /** What the user is told and what the row offers must agree (#928 marks "unknown" with a flag). */
    @Test
    fun theToldOutcomeIsTheOneTheRowShows() {
        fun end(result: VoipMessageSendResult, vararg reports: PartReport): VoipMessageSendResult {
            val rows = process().apply { open(7, 1, "m", 2) }
            reports.forEachIndexed { i, r -> rows.report(7, part(i), r) }
            val settled = rows.settle(7, result is VoipMessageSendResult.Dispatched, result.isUnconfirmedSend())
            return settledResult(result, settled) { VoipMessageSendResult.Dispatched("x", "t") }
        }
        val unknown = VoipMessageSendResult.Failed(CARRIER_SEND_UNKNOWN, mayHaveLeft = true)

        assertEquals(unknown.copy(storedInThread = true), end(unknown, PartReport.SENT))
        assertEquals("no retry", TextRowState.UNCONFIRMED, rowNow())
        // Any other reason with the flag is just as unconfirmed.
        end(VoipMessageSendResult.Failed("carrier_send_error", mayHaveLeft = true))
        assertEquals(TextRowState.UNCONFIRMED, rowNow())

        val refused = end(unknown, PartReport.SENT, PartReport.REFUSED)
        assertFalse("a refused part is a failure", refused.isUnconfirmedSend())
        assertEquals("retry by hand", TextRowState.FAILED, rowNow())

        assertTrue(end(unknown, PartReport.SENT, PartReport.SENT) is VoipMessageSendResult.Dispatched)
        assertTrue(end(VoipMessageSendResult.Dispatched("x", "t"), PartReport.NOT_DELIVERED) is VoipMessageSendResult.Failed)
        stored = false
        assertFalse((end(VoipMessageSendResult.Failed("no_sms_manager")) as VoipMessageSendResult.Failed).storedInThread)
    }

    @Test
    fun aFailureAfterTheSendCallIsAnnouncedOnce() {
        val reports = process().apply { open(7, 1, "m", 2) }
        reports.report(7, part(0), PartReport.SENT)
        reports.settle(7, dispatched = true, unknown = false)
        assertTrue(late.isEmpty())
        repeat(2) { process().report(7, part(0), PartReport.NOT_DELIVERED) }
        process().report(7, part(1), PartReport.REFUSED)
        assertEquals(listOf(7L), late)
        // The send call itself announces what it already knows.
        process().apply { open(8, 1, "n", 1); report(8, part(0, "n"), PartReport.REFUSED); settle(8, false, false) }
        assertEquals(listOf(7L), late)
    }

    @Test
    fun aKilledSendIsRecoveredFromItsReports() {
        process().apply { open(7, 1, "m", 1); report(7, part(0), PartReport.SENT) }
        assertTrue(written.isEmpty())
        assertTrue(process().recover(7))
        assertEquals(TextRowState.SENT, rowNow())
        process().open(8, 1, "n", 1)
        assertFalse("nothing proved", process().recover(8))
    }

    @Test
    fun aReportNeverTouchesAnotherText() {
        val reports = process().apply { open(7, 1, "m", 1); settle(7, dispatched = true, unknown = false) }
        val count = written.size
        assertNull("row id reused by the provider", reports.report(7, part(0, "older"), PartReport.REFUSED))
        assertNull("part that was never sent", reports.report(7, part(5), PartReport.REFUSED))
        reports.forget(7)
        assertNull("taken for retry", reports.report(7, part(0), PartReport.DELIVERED))
        assertEquals(count, written.size)
    }

    @Test
    fun theLedgerIsBoundedAndHoldsNoContent() {
        val ledger = SmsReportLedger(disk, maxRows = 5)
        for (row in 1L..20L) ledger.open(row, 1, "m$row", 2)
        assertEquals((16L..20L).toSet(), disk.rows())
        ledger.open(20, 1, "again", 2)
        assertEquals(5, disk.saved.size)
    }

    @Test
    fun onlyTpStatusZeroIsDelivered() {
        // 3GPP TS 23.040 section 9.2.3.15
        assertEquals(DeliveryVerdict.DELIVERED, deliveryVerdict("3gpp", 0x00))
        for (status in listOf(0x01, 0x02, 0x1F, 0x20, 0x30, 0x3F, 0x80, 0xFF, null)) {
            assertEquals("status $status", DeliveryVerdict.NO_VERDICT, deliveryVerdict("3gpp", status))
        }
        for (status in listOf(0x40, 0x46, 0x5F, 0x60, 0x7F)) {
            assertEquals("status $status", DeliveryVerdict.NOT_DELIVERED, deliveryVerdict("3gpp", status))
        }
    }

    @Test
    fun cdmaStatusUsesErrorClassAndCode() {
        fun status(errorClass: Int, code: Int) = ((errorClass shl 8) or code) shl 16
        assertEquals(DeliveryVerdict.DELIVERED, deliveryVerdict("3gpp2", status(0, 2)))
        assertEquals(DeliveryVerdict.NO_VERDICT, deliveryVerdict("3gpp2", status(0, 0)))
        assertEquals("temporary", DeliveryVerdict.NO_VERDICT, deliveryVerdict("3gpp2", status(2, 4)))
        assertEquals("permanent", DeliveryVerdict.NOT_DELIVERED, deliveryVerdict("3gpp2", status(3, 5)))
    }

    /** Needs Android to run, so pinned on the source like the other sender wiring. */
    @Test
    fun reportsReachANonExportedManifestReceiverWithTheirPdu() {
        fun read(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        val sender = read("src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsSender.kt")
        assertTrue(sender.contains("Intent(appContext, SmsReportReceiver::class.java)"))
        assertTrue(sender.contains("reportIntent(DELIVERED_ACTION, id), DELIVERED_FLAGS)"))
        assertTrue(Regex("DELIVERED_FLAGS = [^/]*FLAG_MUTABLE").containsMatchIn(sender))
        assertTrue(Regex("SENT_FLAGS = [^/]*FLAG_IMMUTABLE").containsMatchIn(sender))
        assertTrue(
            read("src/smsRoleProof/AndroidManifest.xml").contains(
                "<receiver android:name=\"org.evensteven.phone.sms.SmsReportReceiver\" android:exported=\"false\" />",
            ),
        )
    }
}
