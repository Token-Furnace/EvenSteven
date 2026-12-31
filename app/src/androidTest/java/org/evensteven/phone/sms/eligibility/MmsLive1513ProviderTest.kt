package org.evensteven.phone.sms.eligibility

import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.smsScreeningConfig
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * #1513 items 3/4 provider-row proof (issue #1513 v1.2.0 blocker).
 *
 * Every assertion is against the real Android MMS provider through the app's
 * ContentResolver (content://mms), or against the carrier ACK the fixed code
 * must not send. The ACK is recorded through MmsLive's internal ACK seam;
 * production default (null) is the real SmsManager.sendMultimediaMessage path.
 *
 * Paths:
 *  1. unparsed push, store succeeds  -> minimal content://mms inbox row (130)
 *  2. unparsed push, store fails     -> no row, store failure logged (not silent)
 *  3. repeated fetch (already stored) -> ACK, waiting row gone; store refused -> kept, stored later
 *  4. fresh fetch (stored > 0)       -> new content://mms row + exactly one ACK
 *
 * Run with the app as the default SMS app (SMS role held):
 *   ./gradlew :app:connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.class=org.evensteven.phone.sms.eligibility.MmsLive1513ProviderTest
 */
@RunWith(AndroidJUnit4::class)
class MmsLive1513ProviderTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val sub = 1
    private val loc = "http://mmsc.example/mms/42"
    private val freshLoc = "http://mmsc.example/mms/fresh"
    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x01)

    private data class Row(
        val id: Long,
        val trId: String?,
        val mType: Int,
        val box: Int,
        val ctL: String?,
        val mId: String?,
        val respSt: Int?,
    )

    @Before
    fun roleHeld() {
        assertTrue(
            "the app must hold the SMS role for this proof (set it as default SMS app); got " +
                AndroidSmsRoleGate(context).isSmsRoleHeld(),
            AndroidSmsRoleGate(context).isSmsRoleHeld(),
        )
        context.contentResolver.delete(Uri.parse("content://mms"), "tr_id LIKE 'tx-%' OR tr_id LIKE 'U%'", null)
        File(context.noBackupFilesDir, "mms-kept").deleteRecursively() // left by the refused-store tests
    }

    // ---------------------------------------------------------------- item 3

    @Test
    fun unparsedPushStoresMinimalInboxRow() {
        val data = truncatedNoticePdu()
        MmsLive.arrived(context, Intent().putExtra("data", data).putExtra("subscription", sub))
        val tid = unparsedId(data)
        val rows = rowsByTrId(tid)
        assertEquals("an unparsed push must leave exactly one provider row", 1, rows.size)
        val row = rows.single()
        assertEquals("minimal row is an inbox MMS (content://mms, m_type 130)", 130, row.mType)
        assertEquals(Telephony.Mms.MESSAGE_BOX_INBOX, row.box)
        assertEquals("synthetic unparsed content location (provider-accepted, non-null)", "unparsed://$tid", row.ctL)
        assertEquals(0, partCount(row.id))
        assertEquals("marked not available, so nothing asks for it again", MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP, row.respSt)
        MmsLive.arrived(context, Intent().putExtra("data", data).putExtra("subscription", sub))
        assertEquals("the same push again adds nothing", 1, rowsByTrId(tid).size)
    }

    // ---------------------------------------------------------------- item 4

    @Test
    fun repeatedFetchIsAcknowledgedAndCleansUp() {
        // The picture IS stored (first copy), so the carrier may forget it and no waiting bubble stays.
        val waiting = insertRow("tx-rec-1513", 130, loc, null)
        insertRow("tx-rec-1513", 132, loc, "msg-1@mmsc.example")
        val ack = fetched(pdu("tx-rec-1513", "msg-1@mmsc.example", loc), waiting, loc)
        assertEquals(1, ack.calls.size)
        assertEquals("one complete row, no waiting row", listOf(132), rowsByTrId("tx-rec-1513").map { it.mType })
    }

    @Test
    fun deletedWhileDownloadingDoesNotComeBack() {
        val waiting = insertRow("tx-del-1513", 130, loc, null)
        context.contentResolver.delete(Uri.parse("content://mms/$waiting"), null, null)
        fetched(pdu("tx-del-1513", "msg-del@mmsc.example", loc), waiting, loc)
        assertEquals(0, rowsByTrId("tx-del-1513").size)
    }

    /** A failure in the middle: the store refuses once, then the kept picture is finished. */
    @Test
    fun refusedPictureIsKeptAndStoredLater() {
        val at = "http://mmsc.example/mms/kept"
        for (withRow in listOf(true, false)) {
            val tid = "tx-kept-$withRow"
            val waiting = if (withRow) insertRow(tid, 130, at + withRow, null) else -1L
            MmsLive.storeRefusalOverride = { -1L }
            val refused = try { fetched(pdu(tid, "$tid@mmsc.example", at + withRow), waiting, at + withRow) } finally { MmsLive.storeRefusalOverride = null }
            assertEquals("never acknowledged before it is stored", 0, refused.calls.size)
            val ack = AckRecorder()
            MmsLive.ackSenderOverride = ack::record
            try { MmsLive.finishKept(context); MmsLive.finishKept(context) } finally { MmsLive.ackSenderOverride = null }
            assertEquals("withRow=$withRow", listOf(132), rowsByTrId(tid).map { it.mType })
            assertEquals(1, ack.calls.size)
        }
        assertEquals(0, File(context.noBackupFilesDir, "mms-kept").listFiles().orEmpty().size)
    }

    @Test
    fun deliveryReportIsNoMessage() {
        val report = B().b(0x8C, 0x86).b(0x8D, 0x92).b(0x8B).s("report-1513").done()
        MmsLive.arrived(context, Intent().putExtra("data", report).putExtra("subscription", sub))
        assertEquals(0, rowsByTrId(unparsedId(report)).size)
    }

    private fun fetched(pdu: ByteArray, row: Long, loc: String): AckRecorder {
        val ack = AckRecorder()
        MmsLive.ackSenderOverride = ack::record
        try { MmsLive.result(context, fetchedIntent(pdu, row, loc), Activity.RESULT_OK) } finally { MmsLive.ackSenderOverride = null }
        return ack
    }

    @Test
    fun missingWaitingRowAndStoreFailureDoesNotAck() {
        // row=-1 (negative waiting-row URI) AND stored=-1 (provider store
        // refusal), role held, transaction id present, no deletion, not a
        // repeat: the old `stored < 0 && row >= 0` guard let this ACK. The
        // store seam proves the store was attempted after the negative URI
        // query (no pre-store throw); the ACK recorder proves no carrier ACK.
        val ack = AckRecorder()
        var storeAttempts = 0
        MmsLive.ackSenderOverride = ack::record
        MmsLive.storeRefusalOverride = { storeAttempts++; -1L }
        try {
            MmsLive.result(context, fetchedIntent(pdu("tx-missing-1513", "msg-missing@mmsc.example", loc), -1, loc), Activity.RESULT_OK)
        } finally {
            MmsLive.storeRefusalOverride = null
            MmsLive.ackSenderOverride = null
        }
        assertEquals("the negative waiting-row URI must not throw before the store", 1, storeAttempts)
        assertEquals("row=-1 AND stored=-1 with role held must never ACK", 0, ack.calls.size)
    }

    @Test
    fun freshFetchStoresRowAndAcksFreshStoreOnly() {
        val waiting = insertRow("tx-fresh-1513", 130, freshLoc, null)
        val ack = AckRecorder()
        MmsLive.ackSenderOverride = ack::record
        try {
            MmsLive.result(context, fetchedIntent(pdu("tx-fresh-1513", "msg-fresh@mmsc.example", freshLoc), waiting, freshLoc), Activity.RESULT_OK)
        } finally {
            MmsLive.ackSenderOverride = null
        }
        val stored = rowsByTrId("tx-fresh-1513").filter { it.mType == 132 }
        assertEquals("a fresh store must leave exactly one complete provider row", 1, stored.size)
        assertEquals("msg-fresh@mmsc.example", stored.single().mId)
        assertEquals(freshLoc, stored.single().ctL)
        assertEquals("exactly one carrier ACK for the fresh store", 1, ack.calls.size)
        assertEquals("tx-fresh-1513", ack.calls.single().tid)
        assertEquals(freshLoc, ack.calls.single().loc)
    }

    @Test
    fun blockedPictureKeepsOriginalMediaAndNewPicturesArriveAfterUnblocking() {
        val settings = EvenStevenApp.instance.settingsRepository
        val oldCalls = settings.current.screeningConfig
        val oldTexts = settings.current.smsScreeningConfig
        val sender = "+15550001111"
        fun receive(transaction: String): Long {
            val location = "http://mmsc.example/mms/$transaction"
            val waiting = insertRow(transaction, 130, location, null)
            val ack = fetched(pdu(transaction, "$transaction@mmsc.example", location), waiting, location)
            assertEquals(1, ack.calls.size)
            return rowsByTrId(transaction).single().id
        }
        fun delivered(id: Long) {
            val normal = MmsLive.rows(context).single { it.providerId == id }
            assertFalse(normal.read)
            assertTrue(MmsLive.rows(context, blockedOnly = true).none { it.providerId == id })
        }
        try {
            settings.setSmsScreeningConfig(oldTexts.copy(enabled = false, explicitDeny = emptySet()))
            settings.setScreeningConfig(oldCalls.copy(enabled = false, explicitDeny = emptySet()))
            val before = receive("tx-before-1671")
            settings.setScreeningConfig(settings.current.screeningConfig.copy(explicitDeny = setOf(sender)))
            val blocked = receive("tx-blocked-1671")
            delivered(before)
            assertTrue(MmsLive.rows(context).none { it.providerId == blocked })
            val archived = MmsLive.rows(context, blockedOnly = true).single { it.providerId == blocked }
            assertTrue(archived.read)
            assertEquals("hello 1513", archived.body)
            val part = requireNotNull(archived.externalId).substringAfterLast(':').toLong()
            val bytes = context.contentResolver.openInputStream(Uri.parse("content://mms/part/$part"))!!.use { it.readBytes() }
            assertArrayEquals(jpegBytes, bytes)
            assertEquals(CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY, MmsLive.threadKeys(context)?.get(blocked))

            // Refuse the private membership write only. The MMS provider and its original photo stay available.
            AndroidSmsProofDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL("CREATE TRIGGER refuse_test_mms_route BEFORE INSERT ON screened_mms WHEN NEW.tid = 'tx-failopen-1671' BEGIN SELECT RAISE(FAIL, 'refused'); END")
                try {
                    delivered(receive("tx-failopen-1671"))
                } finally {
                    db.execSQL("DROP TRIGGER refuse_test_mms_route")
                }
            }
            settings.setScreeningConfig(settings.current.screeningConfig.copy(explicitDeny = emptySet()))
            delivered(receive("tx-unblocked-1671"))
            assertTrue(MmsLive.rows(context, blockedOnly = true).any { it.providerId == blocked })
        } finally {
            settings.setSmsScreeningConfig(oldTexts)
            settings.setScreeningConfig(oldCalls)
        }
    }

    @Test
    fun blockedPicturesSurviveBothRoleLossChecks() {
        checkRoleLoss(blocked = true, loseAt = 1)
        checkRoleLoss(blocked = true, loseAt = 2)
    }

    @Test
    fun ordinaryPictureStillNotifiesOnRoleLoss() {
        checkRoleLoss(blocked = false, loseAt = 1)
        checkRoleLoss(blocked = false, loseAt = 2)
    }

    private fun checkRoleLoss(blocked: Boolean, loseAt: Int) {
        val transaction = "tx-role-$blocked-$loseAt"
        val location = "http://mmsc.example/mms/$transaction"
        val waiting = insertRow(transaction, 130, location, null)
        val resolver = context.contentResolver
        resolver.insert(Uri.parse("content://mms/$waiting/addr"), ContentValues().apply {
            put("address", "+15550001111"); put("type", 137); put("charset", 106)
        })
        if (blocked) {
            assertTrue(MmsScreeningStore.save(context, waiting, sub, transaction, MmsScreening(blocked = true)))
            assertEquals(1, resolver.update(ContentUris.withAppendedId(MmsLive.MMS, waiting), ContentValues().apply { put("read", 1) }, null, null))
        }
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        fun notices() = manager.activeNotifications.filter { it.notification.channelId == "sms_carrier" }
        fun clearNotices() {
            notices().forEach { manager.cancel(it.tag, it.id) }
            val end = android.os.SystemClock.elapsedRealtime() + 2000
            while (notices().isNotEmpty() && android.os.SystemClock.elapsedRealtime() < end) android.os.SystemClock.sleep(25)
            assertTrue(notices().isEmpty())
        }
        val ack = AckRecorder()
        MmsLive.ackSenderOverride = ack::record
        try {
            clearNotices()
            var checks = 0
            val intent = fetchedIntent(pdu(transaction, "$transaction@mmsc.example", location), waiting, location)
            MmsLive.result(context, intent, Activity.RESULT_OK) { ++checks < loseAt }
            assertEquals(loseAt, checks)
            assertEquals(0, ack.calls.size)
            assertEquals(listOf(waiting), rowsByTrId(transaction).map { it.id })
            assertEquals(null, row(waiting).respSt)
            val pending = MmsLive.rows(context, blockedOnly = blocked).single { it.providerId == waiting }
            assertEquals(blocked, pending.read)
            if (!blocked) {
                val until = android.os.SystemClock.elapsedRealtime() + 2000
                while (notices().none { it.tag == "sms_no_content" } && android.os.SystemClock.elapsedRealtime() < until) android.os.SystemClock.sleep(25)
                assertTrue(notices().any { it.tag == "sms_no_content" })
            } else assertTrue(notices().isEmpty())
            val retained = File(File(context.noBackupFilesDir, "mms-kept"), intent.getStringExtra("file")!!)
            assertTrue(retained.exists())
            MmsLive.finishKept(context)
            assertFalse(retained.exists())
            assertEquals(1, ack.calls.size)
            val completed = rowsByTrId(transaction).single()
            assertEquals(132, completed.mType)
            val picture = MmsLive.rows(context, blockedOnly = blocked).single { it.providerId == completed.id }
            assertEquals(blocked, picture.read)
            assertTrue(MmsLive.rows(context, blockedOnly = !blocked).none { it.providerId == completed.id })
            val part = requireNotNull(picture.externalId).substringAfterLast(':')
            assertArrayEquals(jpegBytes, resolver.openInputStream(Uri.parse("content://mms/part/$part"))!!.use { it.readBytes() })
            if (blocked) assertTrue(notices().isEmpty())
        } finally {
            MmsLive.ackSenderOverride = null
            clearNotices()
        }
    }

    // ---------------------------------------------------------------- helpers

    private class AckRecorder {
        data class Call(val tid: String, val loc: String)
        val calls = mutableListOf<Call>()
        fun record(c: Context, sub: Int, tid: String, loc: String) {
            calls += Call(tid, loc)
        }
    }

    private fun insertRow(trId: String, type: Int, loc: String?, messageId: String?): Long {
        val values = ContentValues().apply {
            put("thread_id", 4242 + sub)
            put("msg_box", Telephony.Mms.MESSAGE_BOX_INBOX)
            put("m_type", type)
            put("v", 18)
            put("date", System.currentTimeMillis() / 1000)
            put("sub_id", sub)
            put("tr_id", trId)
            if (messageId != null) put("m_id", messageId)
            if (loc != null) put("ct_l", loc)
            put("ct_t", "application/vnd.wap.multipart.related")
            put("read", 0)
            put("seen", 1)
        }
        val uri = context.contentResolver.insert(Uri.parse("content://mms"), values) ?: error("insert returned null")
        return ContentUris.parseId(uri)
    }

    private fun row(id: Long): Row {
        val c = context.contentResolver
            .query(Uri.parse("content://mms/$id"), arrayOf("_id", "tr_id", "m_type", "msg_box", "ct_l", "m_id", Telephony.BaseMmsColumns.RESPONSE_STATUS), null, null, null)
            ?: error("row $id unreadable")
        return c.use { q ->
            assertTrue("row $id missing", q.moveToFirst())
            Row(
                q.getLong(0),
                q.getString(1),
                q.getInt(2),
                q.getInt(3),
                q.getString(4),
                q.getString(5),
                if (q.isNull(6)) null else q.getInt(6),
            )
        }
    }

    private fun rowsByTrId(trId: String): List<Row> {
        val c = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id", "tr_id", "m_type", "msg_box", "ct_l", "m_id", Telephony.BaseMmsColumns.RESPONSE_STATUS),
            "tr_id=?", arrayOf(trId), null,
        ) ?: return emptyList()
        return c.use { q ->
            buildList {
                while (q.moveToNext()) add(
                    Row(
                        q.getLong(0), q.getString(1), q.getInt(2), q.getInt(3), q.getString(4), q.getString(5),
                        if (q.isNull(6)) null else q.getInt(6),
                    )
                )
            }
        }
    }

    private fun partCount(rowId: Long): Int =
        context.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id"), "mid=?", arrayOf(rowId.toString()), null)?.use { q ->
            var n = 0
            while (q.moveToNext()) n++
            n
        } ?: 0

    private fun fetchedIntent(pdu: ByteArray, row: Long, loc: String): Intent {
        val file = File(File(context.cacheDir, "mms"), "proof-${System.nanoTime()}.pdu").apply { parentFile?.mkdirs(); writeBytes(pdu) }
        return Intent("org.evensteven.phone.MMS_FETCHED")
            .putExtra("file", file.name)
            .putExtra("row", row)
            .putExtra("sub", sub)
            .putExtra("loc", loc)
    }

    private fun pdu(transactionId: String, messageId: String, contentLocation: String): ByteArray {
        val b = B()
        b.b(0x8C, 0x84) // M-Retrieve.conf
        b.b(0x98); b.s(transactionId)
        b.b(0x8B); b.s(messageId)
        b.b(0x8D, 0x92)
        b.b(0x89); b.fromValue("+15550001111")
        b.b(0x97); b.s("+15552223333/TYPE=PLMN")
        b.b(0x84); val ct = B().b(0xB3).done(); b.len(ct.size); b.bytes(ct)
        b.uintvar(2)
        val th = partHeadersText(); val td = "hello 1513".toByteArray()
        b.uintvar(th.size); b.uintvar(td.size); b.bytes(th); b.bytes(td)
        val ih = partHeadersImage()
        b.uintvar(ih.size); b.uintvar(jpegBytes.size); b.bytes(ih); b.bytes(jpegBytes)
        return b.done()
    }

    private class B {
        val o = ByteArrayOutputStream()
        fun b(vararg v: Int) = v.forEach(o::write).let { this }
        fun s(v: String): B { o.write(v.toByteArray()); o.write(0); return this }
        fun bytes(v: ByteArray): B { o.write(v); return this }
        fun len(n: Int): B {
            if (n < 31) o.write(n) else { o.write(31); uintvar(n) }
            return this
        }
        fun uintvar(n: Int): B {
            var v = n
            val tmp = mutableListOf<Int>()
            do { tmp.add(v and 0x7F); v = v ushr 7 } while (v != 0)
            for (i in tmp.size - 1 downTo 0) o.write(tmp[i] or if (i == 0) 0 else 0x80)
            return this
        }
        fun fromValue(addr: String): B {
            val inner = B().b(0x80).s("$addr/TYPE=PLMN").o.toByteArray()
            len(inner.size); bytes(inner); return this
        }
        fun longInt(v: Long): B {
            if (v == 0L) return b(1, 0)
            var n = 0; var t = v
            while (t != 0L) { n++; t = t ushr 8 }
            b(n)
            for (i in n - 1 downTo 0) b(((v ushr (i * 8)) and 0xFF).toInt())
            return this
        }
        fun done(): ByteArray = o.toByteArray()
    }

    private fun partHeadersText(): ByteArray {
        val ct = B().b(0x83).b(0x81, 0xEA).b(0x85); ct.s("text.txt"); ct.s("x-zz"); ct.s("q")
        val h = B(); h.len(ct.o.size()); h.bytes(ct.done()); return h.done()
    }

    private fun partHeadersImage(): ByteArray {
        val ct = B().b(0x9E).b(0x85); ct.s("image.jpg")
        val h = B(); h.len(ct.o.size()); h.bytes(ct.done()); return h.done()
    }

    /** M-Notification.ind without its mandatory X-Mms-Content-Location. */
    private fun truncatedNoticePdu(): ByteArray =
        B().b(0x8C, 0x82).b(0x98).s("tx-notice-1513").b(0x8D, 0x92).b(0x89).fromValue("+15551112222").done()

    private fun unparsedId(d: ByteArray): String =
        "U" + MessageDigest.getInstance("SHA-256").digest(d).joinToString("") { "%02x".format(it) }
}