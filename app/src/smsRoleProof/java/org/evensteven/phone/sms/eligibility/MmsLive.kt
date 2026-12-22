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
import android.os.SystemClock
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
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder

/** Real picture messages over the SIM through SmsManager and the system MMS store. Logs categories only, never content. */
internal object MmsLive {
    val MMS: Uri = Uri.parse("content://mms")
    private val fetching = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
    // Monotonic (elapsedRealtime) stamps: wall clock jumps must not affect the
    // retry interval or corroborate the 7-day window. In-memory only: the
    // provider MMS store has no attempt/arrival column (see MmsRetryPolicy).
    private val lastAttempt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val firstSeenMono = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    // Monotonic time when this object was first initialized (close to process
    // start). Used as a lower bound for rows that predate this process; rows
    // created here get their exact creation stamp in store().
    private val processStartMono = SystemClock.elapsedRealtime()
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
        val f = file(c)
        try {
            f.writeBytes(MmsWire.sendReq(tid, to, text?.takeIf(String::isNotBlank), jpeg))
            log("SEND category=start bytes=${f.length()} cap=$cap to=${to.size} stored=${row >= 0}")
        } catch (e: Exception) {
            f.delete(); throw e
        }
        return runCatching { manager.sendMultimediaMessage(c, uri(c, f), null, null, pending(c, "SENT", f, row, sub)); true }
            .getOrElse { log("SEND category=${it.javaClass.simpleName}"); box(c, row, Telephony.Mms.MESSAGE_BOX_FAILED); f.delete(); false }
    }

    private fun shrink(c: Context, u: Uri, cap: Int): ByteArray? = runCatching {
        // Bounded source read; the passed cap still governs the in-cap fast
        // path (byte-identical) and the downscaled output size below.
        val raw = c.contentResolver.openInputStream(u)!!.use { MmsWire.readBounded(it, MmsWire.MAX_SOURCE_IMAGE_BYTES) ?: return null }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
        if (raw.size <= cap && o.outMimeType == "image/jpeg") return raw
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / s > 1600) s *= 2
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = s })!!
        listOf(85, 70, 50, 30).firstNotNullOfOrNull { q -> ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray().takeIf { it.size <= cap } }
    }.getOrNull()

    fun arrived(c: Context, i: Intent) {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_ROLE_LOST_MIDWAY, f = mapOf("category" to "no_role"))
            return log("PUSH category=no_role")
        }
        val d = i.getByteArrayExtra("data") ?: run {
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_NO_DATA, f = mapOf("category" to "no_data"))
            return log("PUSH category=no_data")
        }
        val sub = i.getIntExtra("subscription", i.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1))
        val n = try { MmsWire.notice(d) } catch (e: MmsWire.Bad) {
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.MmsRxCode.EXIT_UNPARSED,
                f = FlightSmsRxRecorder.exceptionFields(e).plus("type" to d.getOrNull(1)?.toInt()?.and(255)),
            )
            return log("PUSH category=unparsed type=${d.getOrNull(1)?.toInt()?.and(255)} ${e.message}")
        }
        val known = c.contentResolver.query(MMS, arrayOf("_id"), "tr_id=?", arrayOf(n.transactionId), null)?.use { it.count } ?: 0
        log("PUSH category=notice sub=$sub from=${n.from != null} known=$known")
        if (known > 0) {
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_KNOWN_RETRY, f = mapOf("transaction_id" to n.transactionId, "known" to known))
            retryKnown(c, n.transactionId); return
        }
        val row = store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 130, n.transactionId, n.location, n.from, emptyList(), emptyList())
        fetch(c, sub, n.location, row)
    }
    // Rows tried again on our own initiative: a failure there is not news for the owner.
    private val quiet = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private fun fetch(c: Context, sub: Int, loc: String, row: Long, silent: Boolean = false): Boolean {
        // Acquire the in-flight slot BEFORE touching quiet: a tap during a silent
        // auto-retry must not clear the silent mark of the attempt still running.
        if (!fetching.add(row)) {
            log("FETCH category=in_flight row=$row")
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_FETCH_IN_FLIGHT, f = mapOf("row" to row))
            return false
        }
        if (silent) quiet.add(row) else quiet.remove(row)
        // Monotonic stamp: immune to wall-clock jumps (issue #607).
        lastAttempt[row] = SystemClock.elapsedRealtime()
        val f = file(c)
        try { f.createNewFile() } catch (e: Exception) { f.delete(); fetching.remove(row); throw e }
        val m = AndroidSmsSender.smsManagerFor(c, sub)
        if (m == null) {
            f.delete(); fetching.remove(row); log("FETCH category=no_manager")
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_FETCH_NO_MANAGER, f = mapOf("row" to row))
            notifyDownloadFailed(c, row, sub); return false
        }
        return runCatching {
            m.downloadMultimediaMessage(c, loc, uri(c, f), null, pending(c, "FETCHED", f, row, sub, loc))
            log("FETCH category=start")
            // FETCH_STARTED is the start of an async download, not its success exit: the
            // download itself completes in MmsResultReceiver, whose result records belong
            // to slice 4 (mms.tx/mms.rx download results) and are left documented there -
            // no FETCH_COMPLETED terminal is added here because B.5's MMS exits do not
            // clearly define one for a fetch that has not finished yet.
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.FETCH_STARTED, f = mapOf("row" to row))
            true
        }.getOrElse { e ->
            log("FETCH category=${e.javaClass.simpleName}")
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_FETCH_FAILED, f = FlightSmsRxRecorder.exceptionFields(e).plus("row" to row))
            f.delete(); fetching.remove(row); notifyDownloadFailed(c, row, sub); false
        }
    }

    private fun addrOf(c: Context, row: Long): String? = runCatching {
        c.contentResolver.query(Uri.parse("content://mms/$row/addr"), arrayOf("address"), "type=137", null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** Owner-visible failure alert for a pending (m_type=130) download row. */
    private fun notifyDownloadFailed(c: Context, row: Long, sub: Int) {
        if (row in quiet) return
        val from = addrOf(c, row) ?: return
        postCarrierAlert(c, sub, from, null, c.getString(R.string.messages_mms_download_failed))
    }

    private fun retryKnown(c: Context, tid: String) {
        runCatching {
            c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "ct_l", "m_type"), "tr_id=? AND m_type=130", arrayOf(tid), null)?.use { q ->
                while (q.moveToNext()) {
                    val loc = q.getString(2).orEmpty()
                    if (loc.isNotBlank()) fetch(c, q.getInt(1), loc, q.getLong(0))
                }
            }
        }.onFailure {
            // Auto-retries are quiet for the owner, but a provider error
            // must still leave a category trace instead of vanishing.
            log("RETRY_KNOWN category=${it.javaClass.simpleName}")
        }
    }

    /** Retry one pending download row by provider id (tap on the bubble). Tap bypasses the attempt throttle; in-flight downloads are still refused. */
    fun retryRow(c: Context, row: Long, force: Boolean = true): Boolean {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) return false
        var started = false
        runCatching {
            c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("sub_id", "ct_l", "m_type"), null, null, null)?.use { q ->
                if (q.moveToFirst() && q.getInt(2) == 130) {
                    val loc = q.getString(1).orEmpty()
                    // Tap = explicit retry: fetch() still refuses while a download is in flight.
                    if (loc.isNotBlank()) started = fetch(c, q.getInt(0), loc, row)
                }
            }
        }.onFailure {
            // A tap retry that dies on a provider error records its
            // category (and still returns started=false to the caller)
            // instead of failing silently.
            log("RETRY_ROW category=${it.javaClass.simpleName}")
        }
        return started
    }

    /** Retry pending downloads (app start / history load), silently. Selection: [MmsRetryPolicy]. Returns rows started. */
    fun retryPending(c: Context): Int {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) return 0
        // A picture of a SIM that is gone can never be fetched; carriers drop old ones.
        val active = runCatching { c.getSystemService(android.telephony.SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }.toSet() }.getOrDefault(emptySet())
        val pending = runCatching {
            // #609 follow-up: _id is the provider's insert order; DESC primary
            // keeps the newest-inserted pending rows inside the LIMIT-50 cap
            // under clock jumps (wall date display-only; selection itself is
            // #607-tolerant, only the newest-first heuristic changes).
            c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "ct_l", "date"), "m_type=130", null, "_id DESC LIMIT 50")?.use { q ->
                buildList {
                    while (q.moveToNext()) {
                        add(MmsRetryPolicy.Pending(q.getLong(0), q.getInt(1), q.getString(2).orEmpty(), q.getLong(3)))
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
        // Give every pending row a monotonic first-seen stamp: rows created by
        // this process keep their creation stamp; rows predating it get the
        // process start as a lower bound. Without this, a pre-existing row
        // would only have the refreshable lastAttempt stamp and could be
        // retried forever instead of expiring after the 7-day window.
        pending.forEach { p -> firstSeenMono.putIfAbsent(p.row, processStartMono) }
        // Wall now ages the persisted `date` column; monotonic now and the
        // in-process stamps (firstSeenMono backfilled for every row above,
        // plus lastAttempt) drive the interval and the window corroboration.
        // The policy's wall-only fallback is for direct callers/tests; see
        // MmsRetryPolicy.KDoc.
        val selected = MmsRetryPolicy.selectAutoRetry(
            pending,
            active,
            System.currentTimeMillis(),
            lastAttempt.toMap(), // monotonic elapsedRealtime stamps
            SystemClock.elapsedRealtime(),
            firstSeenMono.toMap(), // monotonic first-seen stamps for rows created here
        )
        return selected.count { fetch(c, it.subscriptionId, it.location, it.row, silent = true) }
    }

    fun result(c: Context, i: Intent, code: Int) {
        val f = File(File(c.cacheDir, "mms"), File(i.getStringExtra("file") ?: return).name); val row = i.getLongExtra("row", -1); val sub = i.getIntExtra("sub", -1)
        val http = i.getIntExtra("android.telephony.extra.MMS_HTTP_STATUS", 0); val ok = code == Activity.RESULT_OK
        try { when (i.action) {
            "org.evensteven.phone.MMS_SENT" -> {
                val st = MmsWire.sendStatus(i.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA))
                val outcome = MmsWire.sendOutcome(ok, st)
                val category = when (outcome) {
                    MmsWire.SendOutcome.ACCEPTED -> "sent"
                    MmsWire.SendOutcome.UNCONFIRMED -> "unconfirmed"
                    MmsWire.SendOutcome.FAILED -> "failed"
                }
                log("SEND category=$category code=$code http=$http status=$st")
                when (outcome) {
                    MmsWire.SendOutcome.ACCEPTED -> box(c, row, Telephony.Mms.MESSAGE_BOX_SENT, respSt = st)
                    // Negative resp_st is written only here, so ok=false negatives never reach the column.
                    MmsWire.SendOutcome.UNCONFIRMED -> box(c, row, Telephony.Mms.MESSAGE_BOX_FAILED, respSt = st)
                    MmsWire.SendOutcome.FAILED -> box(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
                }
            }
            "org.evensteven.phone.MMS_FETCHED" -> {
                fetching.remove(row)
                if (!ok) { log("FETCH category=failed code=$code http=$http"); notifyDownloadFailed(c, row, sub); return }
                val pdu = MmsWire.readBoundedFile(f, MmsWire.MAX_RECEIVED_BYTES)
                val r = try { MmsWire.received(pdu ?: throw MmsWire.Bad(0, -5)) } catch (e: MmsWire.Bad) { log("FETCH category=unparsed bytes=${f.length()} ${e.message}"); notifyDownloadFailed(c, row, sub); return }
                val tid = c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("tr_id"), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: r.transactionId
                val from = r.from ?: run { log("FETCH category=no_sender"); notifyDownloadFailed(c, row, sub); return }
                val stored = store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 132, tid.orEmpty(), null, from, r.to, r.parts.filter { it.type != "application/smil" })
                log("FETCH category=received parts=${r.parts.map { it.type }} bytes=${r.parts.sumOf { it.data.size }} to=${r.to.size} cc=${r.cc.size} stored=${stored >= 0}")
                // Only ack + alert once stored: a retrieved ack tells the MMSC the
                // content location is consumed, so acking a failed store loses the message.
                if (stored < 0) { log("FETCH category=store_failed"); notifyDownloadFailed(c, row, sub); return }
                c.contentResolver.delete(ContentUris.withAppendedId(MMS, row), null, null)
                val words = r.parts.mapNotNull { it.text }.joinToString("\n")
                postCarrierAlert(c, sub, from, null, words.ifBlank { c.getString(R.string.messages_mms_picture_message) })
                if (tid != null) {
                    val a = file(c)
                    try {
                        a.writeBytes(MmsWire.retrieved(tid))
                        val ackManager = AndroidSmsSender.smsManagerFor(c, sub)
                        if (ackManager == null) {
                            a.delete()
                        } else {
                            ackManager.sendMultimediaMessage(c, uri(c, a), i.getStringExtra("loc"), null, pending(c, "ACKED", a, -1, sub))
                            // Success: the pending ACKED result's finally deletes a.
                        }
                    } catch (e: Exception) {
                        a.delete(); throw e
                    }
                }
            }
            else -> log("ACK category=${if (ok) "sent" else "failed"} code=$code http=$http")
        } } finally { f.delete(); quiet.remove(row) }
    }

    private fun box(c: Context, row: Long, b: Int, respSt: Int? = null) {
        if (row < 0) return
        val values = ContentValues().apply {
            put("msg_box", b)
            if (respSt != null) put(Telephony.BaseMmsColumns.RESPONSE_STATUS, respSt)
        }
        try {
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), values, null, null)
        } catch (e: Exception) {
            if (respSt == null) throw e
            // A provider without the resp_st column must degrade to the plain
            // msg_box write instead of crashing MmsResultReceiver.
            log("SEND category=resp_st_write_failed ${e.javaClass.simpleName}")
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), ContentValues().apply { put("msg_box", b) }, null, null)
        }
    }
    private fun store(c: Context, sub: Int, box: Int, type: Int, tid: String, loc: String?, from: String?, to: List<String>, parts: List<MmsWire.Part>): Long = runCatching {
        val peers = (if (from != null) listOf(from) else to).toSet()
        val id = ContentUris.parseId(c.contentResolver.insert(MMS, ContentValues().apply {
            put("thread_id", Telephony.Threads.getOrCreateThreadId(c, peers)); put("msg_box", box); put("m_type", type); put("v", 18); put("date", System.currentTimeMillis() / 1000)
            put("sub_id", sub); put("tr_id", tid); put("ct_l", loc); put("ct_t", "application/vnd.wap.multipart.related"); put("read", if (from == null) 1 else 0); put("seen", 1)
        })!!)
        if (type == 130 && id >= 0) firstSeenMono[id] = SystemClock.elapsedRealtime()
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
        // #609 follow-up: _id insert-order PRIMARY DESC keeps the newest
        // inserted rows inside the LIMIT-40 merge cap under clock jumps; wall
        // date stays display-only (rows carry dateMs for display).
        c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "date", "msg_box", "m_type", "read", Telephony.BaseMmsColumns.RESPONSE_STATUS), "m_type IN (128,130,132)", null, "_id DESC LIMIT 40")?.use { q -> buildList {
            while (q.moveToNext()) {
                val id = q.getLong(0); val box = q.getInt(3); val want = if (box == 1) 137 else 151; var text = ""; var pic = 0L
                val peers = c.contentResolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), "type=$want", null, null)?.use { a -> buildList { while (a.moveToNext()) add(a.getString(0)) } }.orEmpty()
                c.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid=$id", null, "seq")?.use { p -> while (p.moveToNext()) { val t = p.getString(1).orEmpty(); if (t.startsWith("image/") && pic == 0L) pic = p.getLong(0) else if (t == "text/plain") text += p.getString(2).orEmpty() } }
                if (q.getInt(4) == 130) text = c.getString(R.string.messages_mms_picture_not_downloaded)
                val extId = if (q.getInt(4) == 130) "mms:$id:pending" else "mms:$id:$pic"
                val respSt: Int? = if (q.isNull(6)) null else q.getInt(6)
                if (peers.isNotEmpty()) add(CarrierSmsHistoryMapper.CarrierSmsRow(id, q.getInt(1), peers.joinToString(";"), text, q.getLong(2) * 1000, box, q.getInt(5) != 0, unconfirmed = box == Telephony.Mms.MESSAGE_BOX_FAILED && MmsWire.isUnconfirmedRespStatus(respSt), externalId = extId))
            }
        } }.orEmpty()
    }.getOrElse { log("ROWS category=${it.javaClass.simpleName}"); emptyList() }
}

class MmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { val code = resultCode; val p = goAsync(); Thread { try { MmsLive.result(context.applicationContext, intent, code) } catch (e: Throwable) { MmsLive.log("RESULT category=${e.javaClass.simpleName}") } finally { p.finish() } }.start() }
}
// Slice 4 owns the mms.tx/mms.rx download and send result records (B.8 slice 4: result-code
// table for API names, MMS network request); this receiver's download outcomes stay
// unrecorded here by slice-1 scope and are left documented for slice 4.

