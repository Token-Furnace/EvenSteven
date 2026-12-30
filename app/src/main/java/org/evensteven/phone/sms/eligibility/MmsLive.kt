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
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.evensteven.phone.R
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.sms.AndroidContactLookup
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.phone.sms.AndroidSmsSender
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsinbound.decideInboundAlert
import org.evensteven.smsinbound.toSenderContactOutcome
import org.evensteven.smsprovider.ContactResult
import org.evensteven.phone.telecom.homeCountry

/** Real picture messages over the SIM through SmsManager and the system MMS store. Logs categories only, never content. */
internal object MmsLive {
    val MMS: Uri = Uri.parse("content://mms")
    /** One arrival, one stored row, one alert: check-and-store is atomic. */
    private val rowLock = Any()
    /**
     * Test seam for the instrumented provider proof: when set, the carrier ACK
     * is recorded here instead of handed to SmsManager. Null (production)
     * keeps the real sendMultimediaMessage path unchanged.
     */
    internal var ackSenderOverride: ((Context, Int, String, String) -> Unit)? = null
    /**
     * Test seam for the instrumented double-failure proof: when set, the store
     * lambda is consulted instead of the provider insert; returning -1 stands
     * for a provider insert refusal after the negative waiting-row URI query
     * (row=-1). Production default null keeps the real store path unchanged.
     */
    internal var storeRefusalOverride: (() -> Long)? = null
    /** Shares [rowLock]: every state change of a sent row goes through it. */
    private val outbox = MmsOutbox(rowLock, SystemClock::elapsedRealtime, ::log)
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

    /**
     * Send one picture and/or text to everyone in [to]. A text that cannot
     * start is still stored, as FAILED, so it never disappears; a picture that
     * cannot start is reported by the caller.
     */
    fun send(c: Context, sub: Int, to: List<String>, image: Uri?, text: String?, onRefusal: ((String) -> Unit)? = null): Boolean {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            // #1153 honesty: the closed role gate is the cause, logged by
            // category instead of vanishing into a bare false.
            log("SEND category=sms_role_not_held")
            return false
        }
        if (sub < 0 || to.isEmpty()) return false
        val words = text?.takeIf(String::isNotBlank)
        val wordsPart = words?.let { MmsWire.Part("text/plain", "text.txt", it, it.toByteArray()) }
        if (image == null && wordsPart == null) return false
        val tid = newTid()
        val manager = AndroidSmsSender.smsManagerFor(c, sub)
        if (manager == null || !to.all(MmsRules::canReceive)) {
            log("SEND category=not_possible manager=${manager != null}")
            // Store the failed text only while we still hold the role (AUDIT Q7).
            if (image == null && AndroidSmsRoleGate(c).isSmsRoleHeld()) store(c, sub, Telephony.Mms.MESSAGE_BOX_FAILED, 128, tid, null, null, to, listOfNotNull(wordsPart))
            return false
        }
        val cap = manager.carrierConfigValues?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300_000)?.coerceIn(50_000, 1_000_000) ?: 300_000
        // Text and headers share the limit with the picture.
        val room = cap - 20_000 - (wordsPart?.data?.size ?: 0)
        // What the picker says the picture is; the shrink decides what the bytes really are.
        val declared = image?.let { c.contentResolver.getType(it).orEmpty() } ?: ""
        // A picked video leaves byte-identical as its own MMS part, never
        // re-encoded: what the carrier limit cannot carry is refused before
        // any row or PDU exists (#1151). The room is the picture path's own.
        val shrunk = if (image != null && declared.startsWith("video/")) {
            val stream = runCatching { c.contentResolver.openInputStream(image) }.getOrNull()
            if (stream == null) { log("SEND category=unreadable_picture"); return false }
            val bytes = runCatching { stream.use { MmsWire.readBounded(it, room) } }.getOrNull()
            if (bytes == null) { log("SEND category=video_too_large"); return false }
            Shrunk(bytes, declared)
        } else {
            image?.let {
                var tooLarge = false
                shrink(c, it, room, declared) { tooLarge = true } ?: run {
                    if (tooLarge) {
                        log("SEND category=picture_too_large")
                        onRefusal?.invoke("picture_too_large")
                    } else log("SEND category=unreadable_picture")
                    return false
                }
            }
        }
        val picture = shrunk?.let { MmsWire.Part(it.type, MmsWire.fileNameOf(it.type), null, it.bytes) }
        // Role check right before the provider write and before network hand-over (AUDIT Q7).
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) { log("SEND category=role_lost"); return false }
        val row = synchronized(rowLock) {
            if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) -1L else
                store(c, sub, Telephony.Mms.MESSAGE_BOX_OUTBOX, 128, tid, null, null, to,
                    listOfNotNull(picture, wordsPart))
                    .also { if (it >= 0) outbox.started(it) }
        }
        // Without a row a later failure would have nowhere to show.
        if (row < 0) { if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) log("SEND category=role_lost"); return false }
        // Re-check before handing the message to the platform (AUDIT Q7).
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) { log("SEND category=role_lost"); return false }
        return transmit(c, manager, sub, row, tid, to, words, picture)
    }

    private fun newTid() = "T" + System.currentTimeMillis().toString(16) + UUID.randomUUID().toString().take(4)

    /** Stable id for an announcement the wire cannot parse: digest of the raw PDU. */
    private fun unparsedId(d: ByteArray): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        "U" + md.digest(d).joinToString("") { "%02x".format(it) }
    }.getOrDefault("U" + d.contentHashCode().toString(16))

    /**
     * Whether the SEND_SMS app op allows handing a message to the radio.
     * With the op set to "ignore" the platform drops an MMS hand-over
     * without ever firing the sent PendingIntent (#1107), so the row
     * would sit in the outbox until it aged into "Not confirmed"; the
     * caller checks first and settles the row FAILED instead.
     */
    private fun sendSmsOpAllowed(c: Context): Boolean {
        val ops = c.getSystemService(android.app.AppOpsManager::class.java) ?: return true
        val mode = ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_SEND_SMS, android.os.Process.myUid(), c.packageName)
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    /** Hand one stored row to the platform; every failure leaves the row FAILED. */
    private fun transmit(c: Context, manager: SmsManager, sub: Int, row: Long, tid: String, to: List<String>, text: String?, picture: MmsWire.Part?): Boolean {
        // Do not hand a message to the network after role loss (AUDIT Q7).
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) { log("SEND category=role_lost"); return false }
        if (!sendSmsOpAllowed(c)) {
            log("SEND category=send_sms_op_ignored")
            settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
            return false
        }
        // A retried video is re-checked against the carrier limit it must fit
        // today: over-limit means no PDU leaves (#1151), same refusal as pick.
        if (picture?.type?.startsWith("video/") == true) {
            val capNow = manager.carrierConfigValues?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300_000)?.coerceIn(50_000, 1_000_000) ?: 300_000
            val roomNow = capNow - 20_000 - (text?.takeIf(String::isNotBlank)?.toByteArray()?.size ?: 0)
            if (picture.data.size > roomNow) {
                log("RESEND category=video_too_large")
                settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
                return false
            }
        }
        val f = file(c)
        return runCatching {
            f.writeBytes(MmsWire.sendReq(tid, to, text, picture?.data, picture?.type ?: "image/jpeg", picture?.name))
            log("SEND category=start bytes=${f.length()} to=${to.size}")
            manager.sendMultimediaMessage(c, uri(c, f), null, null, pending(c, "SENT", f, row, sub)); true
        }.getOrElse {
            log("SEND category=${it.javaClass.simpleName}"); f.delete()
            // Write the failure only while we still hold the role (AUDIT Q7).
            if (AndroidSmsRoleGate(c).isSmsRoleHeld()) settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
            false
        }
    }

    /**
     * Send a FAILED row again on explicit user request, in the same row. The
     * claim (FAILED -> OUTBOX under the lock) stops a double press; a row the
     * carrier may have accepted (unconfirmed, see [MmsWire.sendOutcome]) is
     * refused. False, never an exception, when the message store fails.
     */
    fun resend(c: Context, row: Long): Boolean {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            log("RESEND category=sms_role_not_held")
            return false
        }
        val tid = newTid()
        // The entry gate above is the claim gate: it runs immediately before
        // the claim's provider write. No second check after the claim — a
        // claimed row must not be abandoned in OUTBOX by a bare return;
        // transmit()'s gate still stops any network hand-over after role loss.
        val sub = outbox.claim(sentRows(c, tid), row) ?: return false
        val manager = runCatching { AndroidSmsSender.smsManagerFor(c, sub) }.getOrNull()
        val to = addresses(c, row).filter { it.second == 151 }.map { it.first }
        var words: String? = null; var picture: MmsWire.Part? = null
        val readable = runCatching {
            c.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text", "name"), "mid=$row", null, "seq")!!.use { p ->
                while (p.moveToNext()) {
                    val ctRow = p.getString(1)
                    when {
                        ctRow == "text/plain" -> words = p.getString(2)
                        ctRow == "image/jpeg" || ctRow == "image/gif" || ctRow.orEmpty().startsWith("video/") -> {
                            val ct = ctRow
                            val bytes = c.contentResolver.openInputStream(Uri.parse("content://mms/part/${p.getLong(0)}"))!!.use { MmsWire.readBounded(it, MmsWire.MAX_RECEIVED_BYTES) }!!
                            picture = MmsWire.storedPart(ct, p.getString(3), bytes)
                        }
                    }
                }
            }
        }.onFailure { log("RESEND category=${it.javaClass.simpleName}") }.isSuccess
        if (manager == null || to.isEmpty() || !to.all(MmsRules::canReceive) || !readable || (words == null && picture == null)) {
            log("RESEND category=not_possible")
            if (AndroidSmsRoleGate(c).isSmsRoleHeld()) settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
            return false
        }
        return transmit(c, manager, sub, row, tid, to, words, picture)
    }

    /** See [MmsOutbox.settleAbandoned]; each settled row also gets the failure notice (#1117). */
    fun settleAbandoned(c: Context) = outbox.settleAbandoned(sentRows(c)) { row ->
        runCatching { notifySendFailed(c, row, unconfirmed = true) }
            .onFailure { log("NOTIFY category=${it.javaClass.simpleName}") }
    }

    /**
     * The shade notice for a picture or group message the carrier refused
     * or never confirmed (#1117), naming the conversation it belongs to.
     * Category-only logging; the title is read back from the stored row.
     */
    private fun notifySendFailed(c: Context, row: Long, unconfirmed: Boolean) {
        val subAndBox = c.contentResolver.query(
            ContentUris.withAppendedId(MMS, row), arrayOf("sub_id", "msg_box"), null, null, null,
        )?.use { q -> if (q.moveToFirst()) q.getInt(0) to q.getInt(1) else null } ?: return
        val (sub, box) = subAndBox
        val who = people(c, row)
        val several = who.to.size + who.cc.size > 1
        val own = if (several) MmsRules.ownAmong(who.to + who.cc, ownNumbers(c, sub)) else null
        val from = if (box == 1) who.from ?: MmsRules.UNKNOWN_SENDER else null
        val peers = peers(who, from, own)
        if (peers.isEmpty()) return
        val address = peers.joinToString(";") { shown(c, it) }
        postMmsSendFailure(c, CarrierSmsHistoryMapper.carrierThreadKey(sub, address, homeCountry(c, sub)), row, address, unconfirmed)
        log("NOTIFY category=${if (unconfirmed) "unconfirmed" else "failed"}")
    }

    private class Shrunk(val bytes: ByteArray, val type: String)

    private fun shrink(c: Context, u: Uri, cap: Int, declared: String, onTooLarge: (() -> Unit)? = null): Shrunk? = runCatching {
        fun open() = c.contentResolver.openInputStream(u)!!
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; open().use { BitmapFactory.decodeStream(it, null, o) }
        // A small enough JPEG goes out byte-identical; the read stops at the cap.
        if (o.outMimeType == "image/jpeg" && cap > 0) open().use { MmsWire.readBounded(it, cap) }?.let { return Shrunk(it, "image/jpeg") }
        // A GIF the carrier limit can carry goes out byte-identical as image/gif
        // (#1150): re-encoding it would keep only its first still frame, as JPEG.
        // The picker's declared type must not disagree with what the bounds
        // decode found, so a mislabelled pick cannot slip through as GIF.
        if (o.outMimeType == "image/gif" && cap > 0 && declared.takeIf { it.isNotBlank() }?.let { it == "image/gif" } ?: true) {
            val gif = open().use { MmsWire.readBounded(it, cap) }
            if (gif == null) { onTooLarge?.invoke(); return null }
            return Shrunk(gif, "image/gif")
        }
        // Anything else is decoded from the stream at reduced size: the source
        // may be of any size, memory stays bounded by the decoded picture.
        // ImageDecoder also turns the picture upright: the new JPEG has no EXIF
        // orientation.
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, u)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize(MmsRules.sampleSize(info.size.width, info.size.height))
            d.setOnPartialImageListener { true }
        }
        val long = maxOf(bmp.width, bmp.height)
        val still = MmsRules.fit(cap, long) { edge ->
            val at = if (long <= edge) bmp else Bitmap.createScaledBitmap(bmp, maxOf(1, bmp.width * edge / long), maxOf(1, bmp.height * edge / long), true)
            ({ q -> ByteArrayOutputStream().also { at.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray() })
        } ?: return null
        Shrunk(still, "image/jpeg")
    }.onFailure { log("SHRINK category=${it.javaClass.simpleName}") }.getOrNull()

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
            log("PUSH category=unparsed type=${d.getOrNull(1)?.toInt()?.and(255)} ${e.message}")
            // Delivery and read reports come the same way and announce no message.
            if (!MmsWire.isOtherPdu(d)) unreadableNotice(c, sub, d)
            return
        }
        val row = synchronized(rowLock) {
            // Same transaction AND same place: a reused id with a new location is a new message.
            // Plus (main #1098 finding 3c): same content location on the arriving SIM already
            // carries the message - a re-announcement under a new transaction id at the same
            // place on the same SIM is the same message. Scoped to the arriving subscription.
            val known = c.contentResolver.query(
                MMS, arrayOf("_id"),
                MmsRules.KNOWN_ANNOUNCEMENT,
                arrayOf(n.transactionId, n.location, sub.toString(), n.location), null
            )?.use { it.count } ?: 0
            log("PUSH category=notice sub=$sub from=${n.from != null} known=$known")
            if (known > 0) {
                FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_KNOWN_RETRY, f = mapOf("transaction_id" to n.transactionId, "known" to known))
                null
            } else store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 130, n.transactionId, n.location, n.from ?: MmsRules.UNKNOWN_SENDER, emptyList(), emptyList(), screening = MmsScreening.forSender(c, sub, n.from))
        }
        if (row == null) { retryKnown(c, n.transactionId, sub, n.location); return }
        fetch(c, sub, n.location, row)
    }

    /**
     * An announcement we cannot read (#1513): nothing can be downloaded, but
     * the user must learn that a message came. It gets a waiting row marked as
     * not available, so no retry asks for it, and the usual notice. The same
     * push again adds nothing: the row carries the digest of the raw PDU.
     */
    private fun unreadableNotice(c: Context, sub: Int, d: ByteArray) {
        val tid = unparsedId(d)
        val row = synchronized(rowLock) {
            val known = c.contentResolver.query(MMS, arrayOf("_id"), "m_type=130 AND sub_id=? AND tr_id=?", arrayOf(sub.toString(), tid), null)?.use { it.count } ?: 0
            if (known > 0) return log("PUSH category=unparsed known=$known")
            store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 130, tid, MmsRules.UNREADABLE + tid, MmsRules.UNKNOWN_SENDER, emptyList(), emptyList())
        }
        log("PUSH category=unparsed stored=${row >= 0}")
        notifyDownloadFailed(c, row, sub, permanent = true)
    }

    // Rows tried again on our own initiative: a failure there is not news for the owner.
    private val quiet = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private fun fetch(c: Context, sub: Int, loc: String, row: Long, silent: Boolean = false): Boolean {
        // Acquire the in-flight slot BEFORE touching quiet: a tap during a silent
        // auto-retry must not clear the silent mark of the attempt still running.
        // Without a waiting row (-1) there is nothing to tell two downloads apart: neither may block the other.
        if (!fetching.add(row)) if (row >= 0) {
            log("FETCH category=in_flight row=$row")
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.MmsRxCode.EXIT_FETCH_IN_FLIGHT, f = mapOf("row" to row))
            return false
        }
        if (silent) quiet.add(row) else quiet.remove(row)
        // A tap or a re-push starts afresh: the bubble says waiting again. Our own silent retries leave a failure on show.
        if (!silent) markDownload(c, row, failed = false)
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

    /** All (address, type) pairs of one row; types are the OMA-TS-MMS_ENC header codes (137 From, 151 To, 130 Cc). */
    private fun addresses(c: Context, row: Long): List<Pair<String, Int>> = runCatching {
        c.contentResolver.query(Uri.parse("content://mms/$row/addr"), arrayOf("address", "type"), null, null, null)?.use { a -> buildList { while (a.moveToNext()) add(a.getString(0).orEmpty() to a.getInt(1)) } }
    }.getOrNull().orEmpty().filter { it.first.isNotBlank() }

    private fun people(c: Context, row: Long): MmsRules.People = addresses(c, row).let { all ->
        fun of(type: Int) = all.filter { it.second == type }.map { it.first }
        MmsRules.People(of(137).firstOrNull(), of(151), of(130))
    }

    /** What may be this SIM's own number: what the SIM says (often nothing, sometimes an old one), then what stored messages tell ([MmsRules.inferOwn]). */
    private fun ownNumbers(c: Context, sub: Int): List<String> = listOfNotNull(runCatching {
        @Suppress("DEPRECATION", "MissingPermission", "HardwareIds")
        c.getSystemService(android.telephony.TelephonyManager::class.java).createForSubscriptionId(sub).line1Number
    }.getOrNull()?.takeIf(String::isNotBlank), runCatching {
        c.contentResolver.query(MMS, arrayOf("_id"), "m_type=132 AND msg_box=1 AND sub_id=$sub", null, "_id DESC LIMIT 40")?.use { q ->
            MmsRules.inferOwn(buildList { while (q.moveToNext()) add(people(c, q.getLong(0))) })
        }
    }.getOrNull())

    private fun shown(c: Context, address: String) = if (address == MmsRules.UNKNOWN_SENDER) c.getString(R.string.history_unknown) else address

    private val contactWorker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    internal fun contactOf(c: Context, from: String, region: String? = null): ContactResult =
        // Play submission: consent-gated reads nothing; the distinct outcome
        // keeps saved-senders-only alerts working (InboundAlertPolicy).
        if (!org.evensteven.phone.data.RoleConsentStore.contactsAccess(c)) ContactResult.ConsentGated
        else if (c.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) ContactResult.AccessRevoked
        else AndroidContactLookup(c.contentResolver, contactWorker, consent = { org.evensteven.phone.data.RoleConsentStore.contactsAccess(c) }, homeCountry = region).lookup(from)

    /** Same saved-senders-only rule as texts (#39); the stored row stays unread either way. */
    private fun alert(c: Context, sub: Int, from: String, people: List<String>, body: String, failureNotice: Boolean = false, screening: MmsScreening = MmsScreening.NORMAL) {
        if (screening.blocked) return
        if (!decideInboundAlert(smsAlertModeFor(c), contactOf(c, from, homeCountry(c, sub)).toSenderContactOutcome())) return log("ALERT category=suppressed")
        postCarrierAlert(c, sub, people.joinToString(";") { shown(c, it) }, shown(c, from), body, failureNotice, spamListName = screening.warning)
    }

    /**
     * Keeps a failed download on the waiting row itself (the existing resp_st
     * column), so the conversation can say so, also after a restart. Clearing
     * only touches a row that carries the mark.
     */
    private fun markDownload(c: Context, row: Long, failed: Boolean, permanent: Boolean = false) {
        runCatching {
            val values = ContentValues().apply {
                if (failed) put(Telephony.BaseMmsColumns.RESPONSE_STATUS, if (permanent) MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP else MmsRules.DOWNLOAD_FAILED_RESP)
                else putNull(Telephony.BaseMmsColumns.RESPONSE_STATUS)
            }
            val where = if (failed) "m_type=130" else "m_type=130 AND (${Telephony.BaseMmsColumns.RESPONSE_STATUS}=${MmsRules.DOWNLOAD_FAILED_RESP} OR ${Telephony.BaseMmsColumns.RESPONSE_STATUS}=${MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP})"
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), values, where, null)
        }.onFailure { log("FETCH category=mark_failed ${it.javaClass.simpleName}") }
    }

    /** Owner-visible failure alert for a pending (m_type=130) download row. Returns true if alert was shown, false if row invalid/missing. */
    private fun notifyDownloadFailed(c: Context, row: Long, sub: Int, permanent: Boolean = false): Boolean {
        // Its waiting row could not be written on arrival: no row to mark or to
        // name a sender, but the user must still hear that a message came (#1513).
        if (row < 0) {
            alert(c, sub, MmsRules.UNKNOWN_SENDER, listOf(MmsRules.UNKNOWN_SENDER), c.getString(R.string.messages_mms_picture_not_downloaded), failureNotice = true)
            return true
        }
        var screening = MmsScreening.NORMAL
        val env = object : DownloadFailedEnv {
            override fun queryRowType(row: Long): DownloadFailedRowType? =
                c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("m_type", "tr_id"), null, null, null)?.use { q ->
                    val first = q.moveToFirst()
                    if (first) screening = savedScreening(c, row, sub, q.getString(1))
                    DownloadFailedRowType(first, if (first) q.getInt(0) else -1)
                }
            override fun markFailed(row: Long, permanent: Boolean): Int =
                c.contentResolver.update(
                    ContentUris.withAppendedId(MMS, row),
                    ContentValues().apply { put(Telephony.BaseMmsColumns.RESPONSE_STATUS, if (permanent) MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP else MmsRules.DOWNLOAD_FAILED_RESP) },
                    "m_type=130",
                    null
                )
            override fun quietRows(): Set<Long> = quiet
            override fun sender(row: Long): String? = people(c, row).from
            override fun failureText(resId: Int): String = c.getString(resId)
            override fun alert(sub: Int, from: String, body: String) =
                alert(c, sub, from, listOf(from), body, failureNotice = true, screening = screening)
        }
        return notifyDownloadFailedDecision(row, sub, permanent, env)
    }



    private fun retryKnown(c: Context, tid: String, sub: Int, location: String) {
        runCatching {
            c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "ct_l", "m_type", Telephony.BaseMmsColumns.RESPONSE_STATUS), "m_type=130 AND (tr_id=? OR (sub_id=? AND ct_l=?))", arrayOf(tid, sub.toString(), location), null)?.use { q ->
                while (q.moveToNext()) {
                    val respSt = if (q.isNull(4)) null else q.getInt(4)
                    // Permanent carrier-unavailable (#1394): do not auto-retry.
                    if (respSt == MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP) continue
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
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            log("RETRY_ROW category=sms_role_not_held")
            return false
        }
        var started = false
        runCatching {
            c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("sub_id", "ct_l", "m_type"), null, null, null)?.use { q ->
                if (q.moveToFirst() && q.getInt(2) == 130) {
                    val loc = q.getString(1).orEmpty()
                    // Tap = explicit retry: fetch() still refuses while a download is in flight.
                    if (loc.isNotBlank() && !loc.startsWith(MmsRules.UNREADABLE)) started = fetch(c, q.getInt(0), loc, row)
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
            c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "ct_l", "date", Telephony.BaseMmsColumns.RESPONSE_STATUS), "m_type=130", null, "_id DESC LIMIT 50")?.use { q ->
                buildList {
                    while (q.moveToNext()) {
                        val respSt = if (q.isNull(4)) null else q.getInt(4)
                        // Permanent carrier-unavailable (#1394): do not auto-retry.
                        if (respSt == MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP) continue
                        // #1513: an unreadable announcement has no address to download from.
                        if (q.getString(2).orEmpty().startsWith(MmsRules.UNREADABLE)) continue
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

    fun result(c: Context, i: Intent, code: Int) = result(c, i, code) { AndroidSmsRoleGate(c).isSmsRoleHeld() }

    internal fun result(c: Context, i: Intent, code: Int, fetchRoleHeld: () -> Boolean) {
        val kept = i.getBooleanExtra("kept", false) // a picture finished later, see keepPicture
        val f = File(if (kept) keptPictures(c) else File(c.cacheDir, "mms"), File(i.getStringExtra("file") ?: return).name); var keep = false; var away = i.getBooleanExtra("away", false); val row = i.getLongExtra("row", -1); val sub = i.getIntExtra("sub", -1)
        val http = i.getIntExtra("android.telephony.extra.MMS_HTTP_STATUS", 0); val ok = code == Activity.RESULT_OK
        fun deferWhileRoleLost() {
            keep = ok || kept
            away = true
            log("FETCH category=role_lost")
            val arrival = MmsScreeningStore.entries(c, row)[row]?.takeIf { it.subscription == sub }
            if (!kept && row !in quiet && arrival?.route?.blocked != true) {
                postNoticeWithoutContent(c, c.getString(R.string.messages_mms_picture_not_downloaded))
            }
        }
        try { when (i.action) {
            "org.evensteven.phone.MMS_SENT" -> {
                // Role-gated before each provider write (AUDIT Q7). The temp file is
                // still removed in finally; the in-app row state is not touched.
                if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) { log("SEND category=role_lost"); return }
                val st = MmsWire.sendStatus(i.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA))
                val outcome = MmsWire.sendOutcome(ok, st, code)
                val category = when (outcome) {
                    MmsWire.SendOutcome.ACCEPTED -> "sent"
                    MmsWire.SendOutcome.UNCONFIRMED -> "unconfirmed"
                    MmsWire.SendOutcome.FAILED -> "failed"
                }
                log("SEND category=$category code=$code http=$http status=$st")
                when (outcome) {
                    MmsWire.SendOutcome.ACCEPTED -> settle(c, row, Telephony.Mms.MESSAGE_BOX_SENT, respSt = st)
                    // Negative resp_st is written only for unconfirmed rows; it is their marker.
                    MmsWire.SendOutcome.UNCONFIRMED -> {
                        settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED, respSt = minOf(st, -1))
                        runCatching { notifySendFailed(c, row, unconfirmed = true) }
                            .onFailure { log("NOTIFY category=${it.javaClass.simpleName}") }
                    }
                    MmsWire.SendOutcome.FAILED -> {
                        settle(c, row, Telephony.Mms.MESSAGE_BOX_FAILED)
                        // #1117: a refused picture or group message is told in
                        // the shade, like a refused one-to-one text already is.
                        runCatching { notifySendFailed(c, row, unconfirmed = false) }
                            .onFailure { log("NOTIFY category=${it.javaClass.simpleName}") }
                    }
                }
            }
            "org.evensteven.phone.MMS_FETCHED" -> {
                fetching.remove(row)
                // Another app may have become the texting app during the download:
                // then nothing is parsed, read or acknowledged, and Android refuses our
                // write. The waiting row stays in Android's shared store for the new app;
                // the picture itself stays closed on disk until the role is back (#1513).
                // The notice names no sender and quotes nothing.
                if (!fetchRoleHeld()) {
                    deferWhileRoleLost()
                    return
                }
                if (!ok) { log("FETCH category=failed code=$code http=$http"); notifyDownloadFailed(c, row, sub); return }
                val pdu = MmsWire.readBoundedFile(f, MmsWire.MAX_RECEIVED_BYTES)
                val r = try { MmsWire.received(pdu ?: throw MmsWire.Bad(0, -5)) } catch (e: MmsWire.Bad) { log("FETCH category=unparsed bytes=${f.length()} ${e.message}"); notifyDownloadFailed(c, row, sub); return }
                if (MmsWire.isRetrieveFailure(r.retrieveStatus)) {
                    val transient = MmsWire.isTransientRetrieveFailure(r.retrieveStatus)
                    log("FETCH category=retrieve_failed status=${r.retrieveStatus} transient=$transient")
                    if (!transient) {
                        // Permanent: keep waiting row, mark unavailable, ack so MMSC stops resending.
                        notifyDownloadFailed(c, row, sub, permanent = true)
                        val tid = r.transactionId
                        if (tid != null) {
                            val a = file(c)
                            try {
                                a.writeBytes(MmsWire.retrieved(tid))
                                val ackManager = AndroidSmsSender.smsManagerFor(c, sub)
                                if (ackManager == null) a.delete() else ackManager.sendMultimediaMessage(c, uri(c, a), i.getStringExtra("loc"), null, pending(c, "ACKED", a, -1, sub))
                            } catch (_: Exception) { a.delete() }
                        }
                    } else {
                        // Temporary: mark as failed (retryable) so UI shows download failed and auto/tap retry still work.
                        // Do NOT ack: acknowledging may consume the content location on the MMSC.
                        notifyDownloadFailed(c, row, sub, permanent = false)
                    }
                    return
                }
                keep = true // until the store has answered: a throwing store must not cost the picture
                val originalSender = if (row >= 0) people(c, row).from else null
                val from = r.from ?: originalSender ?: MmsRules.UNKNOWN_SENDER
                val people = MmsRules.participants(from, r.to, r.cc, if (r.to.size + r.cc.size > 1) MmsRules.ownAmong(r.to + r.cc, ownNumbers(c, sub)) else null)
                val loc = i.getStringExtra("loc").orEmpty()
                // A download can finish twice (retried after a process death while
                // the platform was still busy with the first one). The second
                // copy is not stored; see MmsRules.isRepeat for what makes it one.
                var waiting: String? = null; var repeated = false; var owed = true; var deleted = false
                var screening = MmsScreening.NORMAL
                val stored = synchronized(rowLock) {
                    var rowGone = false // stays false when the store does not answer: then nothing is dropped
                    waiting = c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("tr_id"), null, null, null)?.use { if (it.moveToFirst()) it.getString(0).orEmpty() else { rowGone = true; null } }
                    // Per SIM: a message to both our numbers has one Message-ID and must show on both.
                    val have = c.contentResolver.query(MMS, arrayOf("tr_id", "m_id", "_id"), "m_type=132 AND sub_id=$sub AND ((ct_l=? AND ct_l<>'') OR (m_id=? AND m_id<>'' AND ct_l NOT LIKE '${MmsRules.INCOMPLETE}%'))", arrayOf(loc, r.messageId.orEmpty()), null)
                        ?.use { q -> buildList {
                            while (q.moveToNext()) add(MmsRules.Stored(q.getString(0).orEmpty(), q.getString(1)?.takeIf(String::isNotBlank), q.getLong(2)))
                        } }
                    // Android hides waiting rows from an app that is no longer the default SMS app:
                    // then a missing row proves no deletion. Asked after the queries it judges.
                    // Role-gated before provider writes (AUDIT Q7).
                    if (!fetchRoleHeld()) {
                        deferWhileRoleLost()
                        return
                    }
                    // While another app was the texting app, a missing row says nothing about the user either.
                    deleted = !away && MmsRules.deletedMeanwhile(row, rowGone, have, r.messageId)
                    repeated = MmsRules.isRepeat(have.orEmpty(), waiting, r.messageId)
                    owed = !deleted && (!repeated || MmsRules.alertStillOwed(have.orEmpty(), waiting))
                    // What a killed process left half written is replaced now.
                    if (loc.isNotBlank()) c.contentResolver.delete(MMS, "m_type=132 AND ct_l=?", arrayOf(MmsRules.INCOMPLETE + loc))
                    val transaction = (waiting ?: r.transactionId).orEmpty()
                    val region = homeCountry(c, sub)
                    val sameSender = originalSender != null && originalSender != MmsRules.UNKNOWN_SENDER &&
                        CarrierSmsHistoryMapper.canonicalAddress(originalSender, region) == CarrierSmsHistoryMapper.canonicalAddress(from, region)
                    screening = when {
                        repeated -> have.orEmpty().firstOrNull { it.tid == waiting && MmsRules.isRepeat(listOf(it), waiting, r.messageId) }?.let {
                            savedScreening(c, it.rowId, sub, it.tid)
                        } ?: MmsScreening.NORMAL
                        away && waiting == null -> MmsScreeningStore.entries(c, row)[row]
                            ?.takeIf { it.subscription == sub && (r.transactionId == null || it.transaction == r.transactionId) }
                            ?.route ?: MmsScreening.forSender(c, sub, from)
                        waiting != null && sameSender -> savedScreening(c, row, sub, waiting)
                        else -> MmsScreening.forSender(c, sub, from)
                    }
                    val made = if (repeated || deleted) 0L else store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX, 132, transaction, loc.ifBlank { null }, from, r.to, r.parts.filter { it.type != "application/smil" }, r.cc, people, r.messageId, screening)
                    // Delete the placeholder row only when we still hold the role.
                    if (made > 0 && screening != MmsScreening.NORMAL) screening = savedScreening(c, made, sub, transaction)
                    if (made >= 0 && c.contentResolver.delete(ContentUris.withAppendedId(MMS, row), null, null) > 0) {
                        MmsScreeningStore.forget(c, listOf(row))
                    }
                    made
                }
                val tid = waiting ?: r.transactionId
                log("FETCH category=${if (deleted) "deleted" else if (repeated) "repeated" else "received"} parts=${r.parts.map { it.type }} bytes=${r.parts.sumOf { it.data.size }} to=${r.to.size} cc=${r.cc.size} stored=${stored >= 0}")
                // Only ack + alert once stored: a retrieved ack tells the MMSC the
                // content location is consumed, so acking a failed store loses the message.
                // This also applies when the waiting row could not be inserted (#1513).
                // The picture is kept and stored at the next start; the user hears of it once.
                if (stored < 0) {
                    log("FETCH category=store_failed")
                    if (screening.blocked && row >= 0) {
                        // Keep the downloaded file for retry. Its waiting bubble and failure notice
                        // must remain reachable in the ordinary inbox if Blocked cannot hold the picture.
                        MmsScreeningStore.forget(c, listOf(row))
                        runCatching {
                            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), ContentValues().apply { put("read", 0) }, "m_type=130", null)
                        }
                    }
                    if (!kept) notifyDownloadFailed(c, row, sub)
                    return
                }
                keep = false
                val words = r.parts.mapNotNull { it.text }.joinToString("\n")
                if (owed) alert(c, sub, from, people, words.ifBlank { c.getString(R.string.messages_mms_picture_message) }, screening = screening)
                if (tid != null) {
                    val ackOverride = ackSenderOverride
                    if (ackOverride != null) {
                        ackOverride(c, sub, tid, loc)
                    } else {
                        val a = file(c)
                        try {
                            a.writeBytes(MmsWire.retrieved(tid))
                            // Role-gated before handing the download ack to the network
                            // (AUDIT Q7).
                            val ackManager = if (AndroidSmsRoleGate(c).isSmsRoleHeld()) AndroidSmsSender.smsManagerFor(c, sub) else null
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
            }
            else -> log("ACK category=${if (ok) "sent" else "failed"} code=$code http=$http")
        } } finally { if (keep) { if (!kept || away) keepPicture(c, f, row, sub, away, i.getStringExtra("loc").orEmpty()) } else { f.delete(); if (kept) File(f.path + KEPT_INFO).delete() }; quiet.remove(row) }
    }

    /** App-private and never backed up. Not the cache: Android may empty that at any time. */
    private fun keptPictures(c: Context) = File(c.noBackupFilesDir, "mms-kept").apply { mkdirs() }
    private const val KEPT_INFO = ".info"

    /**
     * Keeps a downloaded picture that could not be stored, unread, with what
     * [result] needs to finish it. The picture is moved last: a kill before
     * that leaves only a note, which [finishKept] removes.
     */
    private fun keepPicture(c: Context, f: File, row: Long, sub: Int, away: Boolean, loc: String) = runCatching {
        val target = File(keptPictures(c), f.name)
        File(target.path + KEPT_INFO).writeText("$row\n$sub\n$away\n$loc")
        if (f != target) java.nio.file.Files.move(f.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        log("KEPT category=saved")
    }.onFailure { log("KEPT category=${it.javaClass.simpleName}") }

    /**
     * Stores the pictures of [keepPicture] once EvenSteven is the texting app
     * again (role back, app start, history load). [result] decides as for a new
     * download: one that another app has stored meanwhile is not stored twice.
     * After a role loss a missing waiting row does not count as deleted: the
     * other app may have removed it, and a picture too many beats a lost one.
     */
    @Synchronized
    fun finishKept(c: Context) {
        if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) return
        val files = keptPictures(c).listFiles().orEmpty()
        files.filter { it.name.endsWith(KEPT_INFO) && !File(it.path.removeSuffix(KEPT_INFO)).exists() }.forEach { it.delete() }
        files.filter { !it.name.endsWith(KEPT_INFO) }.forEach { picture ->
            runCatching {
                val (row, sub, away, loc) = File(picture.path + KEPT_INFO).readText().split("\n", limit = 4)
                result(c, Intent("org.evensteven.phone.MMS_FETCHED").putExtra("kept", true).putExtra("file", picture.name)
                    .putExtra("row", row.toLong()).putExtra("sub", sub.toInt()).putExtra("away", away.toBoolean()).putExtra("loc", loc), Activity.RESULT_OK)
            }.onFailure { log("KEPT category=${it.javaClass.simpleName}") }
        }
    }

    private fun settle(c: Context, row: Long, b: Int, respSt: Int? = null) = outbox.settle(sentRows(c), row, b, respSt)

    /** The rows of [MmsOutbox] in the system store; [tid] is the transaction id of a new attempt. */
    private fun sentRows(c: Context, tid: String? = null) = object : MmsOutbox.Rows {
        override fun waiting(): List<Long> =
            c.contentResolver.query(MMS, arrayOf("_id"), "msg_box=${Telephony.Mms.MESSAGE_BOX_OUTBOX} AND m_type=128", null, null)?.use { q -> buildList { while (q.moveToNext()) add(q.getLong(0)) } }.orEmpty()

        override fun claimFailed(row: Long): Int? {
            val sub = c.contentResolver.query(ContentUris.withAppendedId(MMS, row), arrayOf("sub_id", "msg_box", "m_type", Telephony.BaseMmsColumns.RESPONSE_STATUS), null, null, null)?.use { q ->
                if (q.moveToFirst() && MmsRules.mayResend(q.getInt(1), q.getInt(2), if (q.isNull(3)) null else q.getInt(3))) q.getInt(0) else null
            } ?: return null
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), ContentValues().apply { put("msg_box", Telephony.Mms.MESSAGE_BOX_OUTBOX); put("tr_id", tid) }, null, null)
            return sub
        }

        override fun write(row: Long, box: Int, respSt: Int?, onlyIfWaiting: Boolean) =
            this@MmsLive.box(c, row, box, respSt, if (onlyIfWaiting) "msg_box=${Telephony.Mms.MESSAGE_BOX_OUTBOX}" else null)
    }

    private fun box(c: Context, row: Long, b: Int, respSt: Int?, where: String?): Boolean {
        val values = ContentValues().apply {
            put("msg_box", b)
            put(Telephony.BaseMmsColumns.RESPONSE_STATUS, respSt)
        }
        return try {
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), values, where, null) > 0
        } catch (e: Exception) {
            // A provider without the resp_st column must degrade to the plain
            // msg_box write instead of crashing MmsResultReceiver.
            log("SEND category=resp_st_write_failed ${e.javaClass.simpleName}")
            c.contentResolver.update(ContentUris.withAppendedId(MMS, row), ContentValues().apply { put("msg_box", b) }, where, null) > 0
        }
    }
    private fun store(c: Context, sub: Int, box: Int, type: Int, tid: String, loc: String?, from: String?, to: List<String>, parts: List<MmsWire.Part>,
        cc: List<String> = emptyList(), people: List<String> = if (from != null) listOf(from) else to, messageId: String? = null, screening: MmsScreening = MmsScreening.NORMAL): Long {
      val refusal = storeRefusalOverride
      if (refusal != null) return refusal()
      var made = -1L
      return runCatching {
        val peers = people.toSet()
        val id = ContentUris.parseId(c.contentResolver.insert(MMS, ContentValues().apply {
            put("thread_id", Telephony.Threads.getOrCreateThreadId(c, peers)); put("msg_box", box); put("m_type", type); put("v", 18); put("date", System.currentTimeMillis() / 1000)
            put("sub_id", sub); put("tr_id", tid); if (messageId != null) put("m_id", messageId); put("ct_l", if (type == 132 && loc != null) MmsRules.INCOMPLETE + loc else loc); put("ct_t", "application/vnd.wap.multipart.related"); put("read", if (from == null) 1 else 0); put("seen", 1)
        })!!)
        // Android answers a write it refused with row 0.
        require(id > 0) { "no row" }
        made = id
        if (type == 130 && id >= 0) firstSeenMono[id] = SystemClock.elapsedRealtime()
        fun addr(a: String, t: Int) = c.contentResolver.insert(Uri.parse("content://mms/$id/addr"), ContentValues().apply { put("address", a); put("type", t); put("charset", 106) })
        if (from != null) addr(from, 137); to.forEach { addr(it, 151) }; cc.forEach { addr(it, 130) }
        parts.forEachIndexed { n, p ->
            val u = c.contentResolver.insert(Uri.parse("content://mms/$id/part"), ContentValues().apply { put("mid", id); put("seq", n); put("ct", p.type); put("name", p.name); put("cl", p.name); if (p.text != null) { put("text", p.text); put("chset", 106) } })!!
            if (p.text == null) c.contentResolver.openOutputStream(u)!!.use { it.write(p.data) }
        }
        if (screening != MmsScreening.NORMAL && MmsScreeningStore.save(c, id, sub, tid, screening) && screening.blocked) {
            val markedRead = runCatching {
                c.contentResolver.update(ContentUris.withAppendedId(MMS, id), ContentValues().apply { put("read", 1) }, null, null) == 1
            }.getOrDefault(false)
            if (!markedRead) MmsScreeningStore.forget(c, listOf(id))
        }
        // Last write: from here on the row counts as the complete message.
        if (type == 132 && loc != null) c.contentResolver.update(ContentUris.withAppendedId(MMS, id), ContentValues().apply { put("ct_l", loc) }, null, null)
        id
      }.getOrElse {
        log("STORE category=${it.javaClass.simpleName}")
        // Half a message must not pass for a stored one, nor block its retry.
        if (made >= 0) runCatching {
            if (c.contentResolver.delete(ContentUris.withAppendedId(MMS, made), null, null) > 0) MmsScreeningStore.forget(c, listOf(made))
        }
        -1
      }
    }

    private fun savedScreening(c: Context, id: Long, sub: Int, tid: String?) =
        MmsScreeningStore.entries(c, id)[id]?.forRow(sub, tid) ?: MmsScreening.NORMAL

    private fun peers(who: MmsRules.People, from: String?, own: String?) =
        if (from == null) MmsRules.sentTo(who.to, own) else MmsRules.participants(from, who.to, who.cc, own)

    /**
     * Thread key of every stored message, unlimited and with half-stored rows:
     * what deleting a thread must cover. Null when the store cannot be read.
     */
    fun threadKeys(c: Context): Map<Long, String>? = synchronized(rowLock) {
        c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "msg_box", "tr_id"), "m_type IN (128,130,132)", null, null)?.use { q ->
            val numbers = mutableMapOf<Int, List<String>>()
            val routes = MmsScreeningStore.entries(c)
            buildMap {
                while (q.moveToNext()) {
                    val sub = q.getInt(1)
                    if (routes[q.getLong(0)]?.forRow(sub, q.getString(3))?.blocked == true) {
                        put(q.getLong(0), CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY)
                        continue
                    }
                    val who = people(c, q.getLong(0))
                    val own = if (who.to.size + who.cc.size > 1) MmsRules.ownAmong(who.to + who.cc, numbers.getOrPut(sub) { ownNumbers(c, sub) }) else null
                    val from = if (q.getInt(2) == 1) who.from ?: MmsRules.UNKNOWN_SENDER else null
                    val address = peers(who, from, own).joinToString(";") { shown(c, it) }
                    put(q.getLong(0), CarrierSmsHistoryMapper.carrierThreadKey(sub, address, homeCountry(c, sub)))
                }
            }
        }
    }

    /**
     * (SIM, transaction id) of the stored messages [ids], the key an in-memory
     * card has too: the complete row keeps the X-Mms-Transaction-ID of its
     * notification. Null when the store cannot be read.
     */
    fun transactions(c: Context, ids: Set<Long>): Set<Pair<Int, String>>? = buildSet {
        ids.chunked(500).forEach { chunk ->
            val q = c.contentResolver.query(MMS, arrayOf("sub_id", "tr_id"), "_id IN (${chunk.joinToString(",")})", null, null) ?: return null
            q.use { while (it.moveToNext()) it.getString(1)?.takeIf(String::isNotBlank)?.let { id -> add(it.getInt(0) to id) } }
        }
    }

    /**
     * Rows for Messages; id is mms:<row>:<first picture part, first video part or 0>.
     * One row per message; the bubble loads all its parts (mediaParts). Every row
     * loads (#1110): the newest-40 cap is gone, so no conversation (or an
     * older message inside one) can vanish behind it. Cost, deliberate:
     * whole-store read at Messages open: every MMS row now also runs
     * people() (addr query) plus a part query — O(rows) provider queries and
     * full in-memory materialization instead of the old ~40-row bound —
     * accepted deliberately so no conversation or history vanishes; no
     * silent cap raise.
     */
    fun rows(c: Context, run: org.evensteven.phone.sms.MessageLoadDiagnostics.Run? = null, blockedOnly: Boolean = false): List<CarrierSmsHistoryMapper.CarrierSmsRow> = synchronized(rowLock) { readRows(c, run, blockedOnly) }

    private fun readRows(c: Context, run: org.evensteven.phone.sms.MessageLoadDiagnostics.Run?, blockedOnly: Boolean): List<CarrierSmsHistoryMapper.CarrierSmsRow> = runCatching {
        // #609 follow-up: _id insert-order PRIMARY DESC keeps rows
        // arrival-newest under clock jumps; wall date stays display-only
        // (rows carry dateMs for display). #1110: uncapped, every row loads.
        val routes = MmsScreeningStore.entries(c)
        if (blockedOnly && routes.isEmpty()) return@runCatching emptyList()
        val base = "m_type IN (128,130,132) AND (ct_l IS NULL OR ct_l NOT LIKE '${MmsRules.INCOMPLETE}%')"
        c.contentResolver.query(MMS, arrayOf("_id", "sub_id", "date", "msg_box", "m_type", "read", Telephony.BaseMmsColumns.RESPONSE_STATUS, "tr_id"), base, null, "_id DESC")?.use { q -> val numbers = mutableMapOf<Int, List<String>>(); run?.mmsTotal = q.count; buildList {
            while (q.moveToNext()) {
                run?.let { it.mmsRows = q.position + 1 }
                val id = q.getLong(0); val box = q.getInt(3); val sub = q.getInt(1); var text = ""; var pic = 0L; var videoPic = 0L
                val route = routes[id]?.forRow(sub, q.getString(7))
                if ((route?.blocked == true) != blockedOnly) continue
                val receivedAt = route?.receivedAtMs ?: (q.getLong(2) * 1000)
                val who = people(c, id); val several = who.to.size + who.cc.size > 1
                val own = if (several) MmsRules.ownAmong(who.to + who.cc, numbers.getOrPut(sub) { ownNumbers(c, sub) }) else null
                val from = if (box == 1) who.from ?: MmsRules.UNKNOWN_SENDER else null
                val peers = peers(who, from, own)
                c.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid=$id", null, "seq")?.use { p -> while (p.moveToNext()) { val t = p.getString(1).orEmpty(); if (t.startsWith("image/") && pic == 0L) pic = p.getLong(0); if (t.startsWith("video/") && videoPic == 0L) videoPic = p.getLong(0); if (t == "text/plain") text += p.getString(2).orEmpty() } }
                // In a group the bubble must say who wrote it.
                if (from != null && peers.size > 1) text = "${shown(c, from)}: $text"
                // Shown as one-to-one because we cannot tell which recipient we are: say so.
                if (from != null && MmsRules.groupUnresolved(who.to, who.cc, own)) text = listOf(text, c.getString(R.string.messages_mms_group_reply_sender_only)).filter(String::isNotBlank).joinToString("\n\n")
                val respSt: Int? = if (q.isNull(6)) null else q.getInt(6)
                if (q.getInt(4) == 130) text = c.getString(
                    when {
                        MmsRules.downloadPermanentlyUnavailable(q.getInt(4), respSt) -> R.string.messages_mms_picture_unavailable
                        MmsRules.downloadFailed(q.getInt(4), respSt) -> R.string.messages_mms_download_failed
                        else -> R.string.messages_mms_picture_not_downloaded
                    },
                )
                val extId = if (q.getInt(4) == 130) "mms:$id:pending" else "mms:$id:${if (pic != 0L) pic else videoPic}"
                if (peers.isNotEmpty()) add(CarrierSmsHistoryMapper.CarrierSmsRow(id, sub, peers.joinToString(";") { shown(c, it) }, text, receivedAt, box, q.getInt(5) != 0, unconfirmed = box == Telephony.Mms.MESSAGE_BOX_FAILED && MmsWire.isUnconfirmedRespStatus(respSt), externalId = extId))
            }
        } } ?: emptyList<CarrierSmsHistoryMapper.CarrierSmsRow>().also { run?.nullCursor() }
    }.getOrElse { log("ROWS category=${it.javaClass.simpleName}"); run?.failed(it); emptyList() }
}

class MmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { val code = resultCode; val p = goAsync(); Thread { try { MmsLive.result(context.applicationContext, intent, code) } catch (e: Throwable) { MmsLive.log("RESULT category=${e.javaClass.simpleName}") } finally { p.finish() } }.start() }
}
// Slice 4 owns the mms.tx/mms.rx download and send result records (B.8 slice 4: result-code
// table for API names, MMS network request); this receiver's download outcomes stay
// unrecorded here by slice-1 scope and are left documented for slice 4.

