package org.evensteven.phone.sms

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.evensteven.phone.sms.eligibility.MmsLive
import org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver
import org.evensteven.phone.sms.eligibility.retryFailedProviderInserts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * #1513 on a device: texts that used to be lost have a row in content://sms.
 * The app must be the texting app, except for the two [phase] steps, which a
 * host script runs around a role change and an app restart.
 */
class Inbound1513DeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sender = "+15550100999"
    private val sub = SmsManager.getDefaultSmsSubscriptionId().coerceAtLeast(1)
    private val phase = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("phase")
    /** Seconds of the day: a new run must not look like a redelivery of the last one. */
    private var stamp = (System.currentTimeMillis() / 1000 % 86_000).toInt()

    @Before fun clean() {
        if (phase != null) return
        assertTrue("the app must hold the SMS role", AndroidSmsRoleGate(context).isSmsRoleHeld())
        context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "address=?", arrayOf(sender))
    }

    private fun ordinary() = assumeTrue("host phase", phase == null)

    /** Control: this one was never lost. */
    @Test fun ordinaryText() { ordinary(); deliver(pdu(text = "ordinary")); assertStored("ordinary", 1) }

    @Test fun protocolIdentifiers() { ordinary()
        for (pid in listOf(0x20, 0x24, 0x41)) { deliver(pdu(pid = pid, text = "pid $pid")); assertStored("pid $pid", 1) } }

    @Test fun messageWaitingUcs2() { ordinary(); deliver(pdu(dcs = 0xE8, text = "waiting")); assertStored("waiting", 1) }

    @Test fun partOneOfOne() { ordinary(); deliver(pdu(dcs = 0x08, text = "one of one", udh = byteArrayOf(5, 0, 3, 7, 1, 1))); assertStored("one of one", 1) }

    @Test fun sameWordsTwiceAreTwoTextsButARedeliveryIsNot() { ordinary()
        val first = pdu(pid = 0x24, text = "ok")
        deliver(first); assertStored("ok", 1)
        deliver(pdu(pid = 0x24, text = "ok")); assertStored("ok", 2)
        deliver(first); Thread.sleep(3000); assertStored("ok", 2)
    }

    /** The app's own database cannot open: a folder stands in its place. */
    @Test fun ownDatabaseDown() { ordinary()
        val db = context.getDatabasePath("sms-delivery-proof-v1.db"); val aside = File(db.path + ".aside")
        val existed = db.renameTo(aside)
        assertTrue(File(db, "x").mkdirs())
        try { deliver(pdu(text = "database down")); assertStored("database down", 1) }
        finally { db.deleteRecursively(); if (existed) aside.renameTo(db) }
    }

    @Test fun notedTextIsStoredOnce() { ordinary(); note("noted"); retryFailedProviderInserts(context); retryFailedProviderInserts(context); assertStored("noted", 1) }

    @Test fun finishKeptAfterRoleReturns() {
        assumeTrue(phase == "regained")
        assertTrue(AndroidSmsRoleGate(context).isSmsRoleHeld())
        var acknowledgements = 0
        MmsLive.ackSenderOverride = { _, _, _, _ -> acknowledgements++ }
        try { MmsLive.finishKept(context) } finally { MmsLive.ackSenderOverride = null }
        assertEquals(1, acknowledgements)
        assertFalse(File(context.noBackupFilesDir, "mms-kept/role-1513.pdu").exists())
    }

    /** Without the role, a downloaded picture is kept and a text is noted. */
    @Test fun phaseBefore() { assumeTrue(phase == "before")
        assertFalse(AndroidSmsRoleGate(context).isSmsRoleHeld())
        note("after restart")
        val f = File(File(context.cacheDir, "mms").apply { mkdirs() }, "role-1513.pdu").apply { writeBytes(picture()) }
        val waiting = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("waitingRow")?.toLong() ?: -1L
        MmsLive.result(context, Intent("org.evensteven.phone.MMS_FETCHED").putExtra("file", f.name).putExtra("row", waiting)
            .putExtra("sub", sub).putExtra("loc", "http://mmsc.invalid/role-1513"), android.app.Activity.RESULT_OK)
        assertTrue("the picture is kept", File(context.noBackupFilesDir, "mms-kept/role-1513.pdu").exists())
    }

    private fun note(body: String) {
        retryFailedProviderInserts(context) // makes the tables when the role is held
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("sms-delivery-proof-v1.db").apply { parentFile!!.mkdirs() }, null)
        db.use { it.execSQL("INSERT OR REPLACE INTO sms_provider_retry_v1 VALUES (?,?,?,?,?,?,?)", arrayOf<Any>("test:$body", sub, sender, -1, body, System.currentTimeMillis(), 0)) }
    }

    /** M-Retrieve.conf with one text part. */
    private fun picture(): ByteArray = java.io.ByteArrayOutputStream().apply {
        fun b(vararg v: Int) = v.forEach { write(it) }
        fun s(v: String) { write(v.toByteArray()); write(0) }
        b(0x8C, 0x84, 0x98); s("tx-role-1513"); b(0x8B); s("role-1513@mmsc.invalid"); b(0x8D, 0x92)
        val from = byteArrayOf(0x80.toByte()) + "$sender/TYPE=PLMN".toByteArray() + 0
        b(0x89, from.size); write(from); b(0x84, 0xB3, 1, 1, 7, 0x83); write("picture".toByteArray())
    }.toByteArray()

    private fun deliver(pdu: ByteArray) = SmsDeliveryEligibilityReceiver().onReceive(context, Intent(Telephony.Sms.Intents.SMS_DELIVER_ACTION)
        .putExtra("pdus", arrayOf<Any>(pdu) as java.io.Serializable).putExtra("format", "3gpp").putExtra("subscription", sub))

    private fun count(body: String) = context.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf("_id"), "address=? AND body=?", arrayOf(sender, body), null)!!.use { it.count }
    private fun assertStored(body: String, times: Int) {
        val end = System.currentTimeMillis() + 20_000
        while (count(body) < times && System.currentTimeMillis() < end) Thread.sleep(200)
        assertEquals("rows in content://sms for '$body'", times, count(body))
    }

    /** SMS-DELIVER (3GPP TS 23.040 section 9.2.2.1); every call gets its own time stamp. */
    private fun pdu(pid: Int = 0, dcs: Int = 0, text: String, udh: ByteArray? = null): ByteArray {
        val ucs2 = dcs and 0x0C == 0x08
        val words = if (ucs2) text.toByteArray(Charsets.UTF_16BE) else gsm7(text)
        val data = (udh ?: ByteArray(0)) + words
        val digits = sender.drop(1)
        val second = stamp++
        return byteArrayOf(0, if (udh != null) 0x44 else 0x04, digits.length.toByte(), 0x91.toByte()) + semi(digits) +
            byteArrayOf(pid.toByte(), dcs.toByte()) + semi("261227" + "%02d%02d%02d".format(second / 3600, second / 60 % 60, second % 60) + "00") +
            byteArrayOf((if (ucs2) data.size else text.length).toByte()) + data
    }
    private fun semi(digits: String) = digits.let { if (it.length % 2 == 1) it + "F" else it }.chunked(2)
        .map { ((Character.digit(it[1], 16) shl 4) or Character.digit(it[0], 16)).toByte() }.toByteArray()
    private fun gsm7(text: String): ByteArray {
        val out = ByteArray((text.length * 7 + 7) / 8)
        text.forEachIndexed { n, ch -> for (bit in 0..6) if ((ch.code shr bit) and 1 == 1) (n * 7 + bit).let { out[it / 8] = (out[it / 8].toInt() or (1 shl (it % 8))).toByte() } }
        return out
    }
}
