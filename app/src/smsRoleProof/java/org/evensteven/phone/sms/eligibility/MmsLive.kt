package org.evensteven.phone.sms.eligibility

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.evensteven.phone.R
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.phone.sms.AndroidSmsSender

/** Real picture messages over the SIM through SmsManager and the system MMS store. Logs categories only, never content. */
internal object MmsLive {
    val MMS: Uri = Uri.parse("content://mms")
    fun log(s: String) { android.util.Log.i("EvenStevenMms", s) }

    private fun file(c: Context) = File(c.cacheDir, "mms").apply { mkdirs() }.let { File(it, UUID.randomUUID().toString() + ".pdu") }
    private fun uri(c: Context, f: File) = FileProvider.getUriForFile(c, c.packageName + ".mmspdu", f)
    private fun pending(c: Context, kind: String, f: File, row: Long, sub: Int, loc: String = "") = PendingIntent.getBroadcast(c, f.name.hashCode(),
        Intent(c, MmsResultReceiver::class.java).setAction("org.evensteven.phone.MMS_$kind").putExtra("file", f.name).putExtra("row", row).putExtra("sub", sub).putExtra("loc", loc),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    fun send(c: Context, sub: Int, to: List<String>, image: Uri?, text: String?): Boolean {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld() || sub < 0 || to.isEmpty()) return false
        val manager = AndroidSmsSender.smsManagerFor(c, sub) ?: return false
        val cap = manager.carrierConfigValues?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300_000)?.coerceIn(50_000, 1_000_000) ?: 300_000
        val jpeg = image?.let { shrink(c, it, cap - 20_000) ?: run { log("SEND category=unreadable_picture"); return false } }
        val tid = "T" + System.currentTimeMillis().toString(16)
        val row = store(c, sub, Telephony.Mms.MESSAGE_BOX_OUTBOX, 128, tid, null, null, to,
            listOfNotNull(jpeg?.let { MmsWire.Part("image/jpeg", "image.jpg", null, it) }, text?.takeIf(String::isNotBlank)?.let { MmsWire.Part("text/plain", "text.txt", it, it.toByteArray()) }))
        val f = file(c); f.writeBytes(MmsWire.sendReq(tid, to, text?.takeIf(String::isNotBlank), jpeg))
        log("SEND category=start bytes=${f.length()} cap=$cap to=${to.size} stored=${row >= 0}")
        return runCatching { manager.sendMultimediaMessage(c, uri(c, f), null, null, pending(c, "SENT", f, row, sub)); true }
            .getOrElse { log("SEND category=${it.javaClass.simpleName}"); box(c, row, Telephony.Mms.MESSAGE_BOX_FAILED); f.delete(); false }
    }

    private fun shrink(c: Context, u: Uri, cap: Int): ByteArray? = runCatching {
        val raw = c.contentResolver.openInputStream(u)!!.use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
        if (raw.size <= cap && o.outMimeType == "image/jpeg") return raw
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / s > 1600) s *= 2
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = s })!!
        listOf(85, 70, 50, 30).firstNotNullOfOrNull { q -> ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray().takeIf { it.size <= cap } }
    }.getOrNull()

    fun arrived(c: Context, i: Intent) {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) return log("PUSH category=no_role")
        val d = i.getByteArrayExtra("data") ?: return log("PUSH category=no_data")
        val sub = i.getIntExtra("subscription", i.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1))
        val n = try { MmsWire.notice(d) } catch (e: MmsWire.Bad) { return log("PUSH category=unparsed type=${d.getOrNull(1)?.toInt()?.and(255)} ${e.message}") }
        val known = c.contentResolver.query(MMS, arrayOf("_id"), "tr_id=?", arrayOf(n.transactionId), null)?.use { it.count } ?: 0
        log("PUSH category=notice sub=$sub from=${n.from != null} known=$known"); if (known > 0) return
        val row = store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 130, n.transactionId, n.location, n.from, emptyList(), emptyList())
        fetch(c, sub, n.location, row)
    }
    private fun fetch(c: Context, sub: Int, loc: String, row: Long) {
        val f = file(c); f.createNewFile(); val m = AndroidSmsSender.smsManagerFor(c, sub) ?: return log("FETCH category=no_manager")
        runCatching { m.downloadMultimediaMessage(c, loc, uri(c, f), null, pending(c, "FETCHED", f, row, sub, loc)); log("FETCH category=start") }.onFailure { log("FETCH category=${it.javaClass.simpleName}") }
    }

    fun result(c: Context, i: Intent, code: Int) {
        val f = File(File(c.cacheDir, "mms"), File(i.getStringExtra("file") ?: return).name); val row = i.getLongExtra("row", -1); val sub = i.getIntExtra("sub", -1)
        val http = i.getIntExtra("android.telephony.extra.MMS_HTTP_STATUS", 0); val ok = code == Activity.RESULT_OK
        try { when (i.action) {
            "org.evensteven.phone.MMS_SENT" -> {
                val st = MmsWire.sendStatus(i.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA)); val good = ok && (st == 0x80 || st < 0)
                log("SEND category=${if (good) "sent" else "failed"} code=$code http=$http status=$st"); box(c, row, if (good) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_FAILED)
            }
            "org.evensteven.phone.MMS_FETCHED" -> {
                if (!ok) return log("FETCH category=failed code=$code http=$http")
                val r = try { MmsWire.received(f.readBytes()) } catch (e: MmsWire.Bad) { return log("FETCH category=unparsed bytes=${f.length()} ${e.message}") }
                val tid = c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("tr_id"), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: r.transactionId
                val from = r.from ?: return log("FETCH category=no_sender")
                val stored = store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 132, tid.orEmpty(), null, from, r.to, r.parts.filter { it.type != "application/smil" })
                log("FETCH category=received parts=${r.parts.map { it.type }} bytes=${r.parts.sumOf { it.data.size }} to=${r.to.size} cc=${r.cc.size} stored=${stored >= 0}")
                if (stored >= 0) c.contentResolver.delete(ContentUris.withAppendedId(MMS, row), null, null)
                val words = r.parts.mapNotNull { it.text }.joinToString("\n")
                postCarrierAlert(c, sub, from, null, words.ifBlank { c.getString(R.string.messages_mms_picture_message) })
                if (tid != null) { val a = file(c); a.writeBytes(MmsWire.retrieved(tid)); AndroidSmsSender.smsManagerFor(c, sub)?.sendMultimediaMessage(c, uri(c, a), i.getStringExtra("loc"), null, pending(c, "ACKED", a, -1, sub)) }
            }
            else -> log("ACK category=${if (ok) "sent" else "failed"} code=$code http=$http")
        } } finally { f.delete() }
    }

    private fun box(c: Context, row: Long, b: Int) { if (row >= 0) c.contentResolver.update(ContentUris.withAppendedId(MMS, row), ContentValues().apply { put("msg_box", b) }, null, null) }
    private fun store(c: Context, sub: Int, box: Int, type: Int, tid: String, loc: String?, from: String?, to: List<String>, parts: List<MmsWire.Part>): Long = runCatching {
        val peers = (if (from != null) listOf(from) else to).toSet()
        val id = ContentUris.parseId(c.contentResolver.insert(MMS, ContentValues().apply {
            put("thread_id", Telephony.Threads.getOrCreateThreadId(c, peers)); put("msg_box", box); put("m_type", type); put("v", 18); put("date", System.currentTimeMillis() / 1000)
            put("sub_id", sub); put("tr_id", tid); put("ct_l", loc); put("ct_t", "application/vnd.wap.multipart.related"); put("read", if (from == null) 1 else 0); put("seen", 1)
        })!!)
        fun addr(a: String, t: Int) = c.contentResolver.insert(Uri.parse("content://mms/$id/addr"), ContentValues().apply { put("address", a); put("type", t); put("charset", 106) })
        if (from != null) addr(from, 137); to.forEach { addr(it, 151) }
        parts.forEachIndexed { n, p ->
            val u = c.contentResolver.insert(Uri.parse("content://mms/$id/part"), ContentValues().apply { put("mid", id); put("seq", n); put("ct", p.type); put("name", p.name); put("cl", p.name); if (p.text != null) { put("text", p.text); put("chset", 106) } })!!
            if (p.text == null) c.contentResolver.openOutputStream(u)!!.use { it.write(p.data) }
        }
        id
    }.getOrElse { log("STORE category=${it.javaClass.simpleName}"); -1 }

    /** Rows for Messages; id is mms:<row>:<picture part or 0>. */
    fun rows(c: Context): List<CarrierSmsHistoryMapper.CarrierSmsRow> = runCatching {
        c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "date", "msg_box", "m_type", "read"), "m_type IN (128,130,132)", null, "date DESC LIMIT 40")?.use { q -> buildList {
            while (q.moveToNext()) {
                val id = q.getLong(0); val box = q.getInt(3); val want = if (box == 1) 137 else 151; var text = ""; var pic = 0L
                val peers = c.contentResolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), "type=$want", null, null)?.use { a -> buildList { while (a.moveToNext()) add(a.getString(0)) } }.orEmpty()
                c.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid=$id", null, "seq")?.use { p -> while (p.moveToNext()) { val t = p.getString(1).orEmpty(); if (t.startsWith("image/") && pic == 0L) pic = p.getLong(0) else if (t == "text/plain") text += p.getString(2).orEmpty() } }
                if (q.getInt(4) == 130) text = c.getString(R.string.messages_mms_picture_not_downloaded)
                if (peers.isNotEmpty()) add(CarrierSmsHistoryMapper.CarrierSmsRow(id, q.getInt(1), peers.joinToString(";"), text, q.getLong(2) * 1000, box, q.getInt(5) != 0, externalId = "mms:$id:$pic"))
            }
        } }.orEmpty()
    }.getOrElse { log("ROWS category=${it.javaClass.simpleName}"); emptyList() }
}

class MmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { val code = resultCode; val p = goAsync(); Thread { try { MmsLive.result(context.applicationContext, intent, code) } catch (e: Exception) { MmsLive.log("RESULT category=${e.javaClass.simpleName}") } finally { p.finish() } }.start() }
}

