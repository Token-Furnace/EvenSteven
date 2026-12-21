package org.evensteven.phone.sms.flightrecorder

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import org.evensteven.flightrecorder.FlightCode
import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightWall
import org.evensteven.phone.flightrecorder.FlightRecorderHooks

/**
 * PART C slice 1 (issue #744 spec B.5): one record per receive-path arrow.
 *
 * Every call site checks [FlightRecorderHooks.recording] first (zero cost when
 * the mode is off); the seam itself re-checks and a throwing recorder never
 * escapes an instrumented path, so every android call here is best effort.
 */
object FlightSmsRxRecorder {

    @Volatile
    var monoClock: () -> Long = { SystemClock.elapsedRealtime() }

    @Volatile
    var wallClock: () -> Long = { System.currentTimeMillis() }

    private val counter = java.util.concurrent.atomic.AtomicLong(0L)

    /** One id per SMS_DELIVER intent: `rx-<counter>` (spec B.5). Allocated only while the mode is on (spec B.6 zero cost off). */
    fun nextRxId(): String =
        if (!FlightRecorderHooks.recording) "" else "rx-%06d".format(counter.incrementAndGet())

    private val mmsCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun nextMmsId(): String =
        if (!FlightRecorderHooks.recording) "" else "mms-%06d".format(mmsCounter.incrementAndGet())

    /** Thread-local delivery id so downstream classes record under the same id. */
    private val rxIdLocal = ThreadLocal<String>()

    fun bindRxId(id: String) { if (!FlightRecorderHooks.recording) return; rxIdLocal.set(id); terminalLocal.remove() }
    fun clearRxId() { rxIdLocal.remove(); terminalLocal.remove(); deliverMonoLocal.remove() }
    fun currentRxId(): String? = rxIdLocal.get()

    /** Monotonic DELIVER_INTENT stamp of the in-flight delivery, for total-ms fields. */
    private val deliverMonoLocal = ThreadLocal<Long>()

    fun bindDeliverMono(monoMs: Long) { if (!FlightRecorderHooks.recording) return; deliverMonoLocal.set(monoMs) }
    fun clearDeliverMono() { deliverMonoLocal.remove() }
    fun deliverMonoMs(): Long = deliverMonoLocal.get() ?: 0L

    fun totalMsSinceDeliver(): Long =
        runCatching { monoClock() }.getOrDefault(0L) - deliverMonoMs()

    fun emit(
        code: FlightCode,
        f: Map<String, Any?> = emptyMap(),
        id: String? = currentRxId(),
        sub: Int? = null,
        slot: Int? = null,
    ) {
        if (!FlightRecorderHooks.recording) return
        if (terminalDone() && isTerminal(code)) return
        val mono = runCatching { monoClock() }.getOrDefault(0L)
        val e = FlightEvent(
            seq = 0L,
            wall = FlightWall.formatUtcMs(runCatching { wallClock() }.getOrDefault(System.currentTimeMillis())),
            mono = mono,
            boot = currentBootId(),
            pid = pid(),
            src = code.source,
            code = code,
            sub = sub,
            slot = slot,
            id = id,
            f = f,
        )
        runCatching { FlightRecorderHooks.record(e) }
        if (isTerminal(code)) markTerminal()
    }

    private fun isTerminal(code: FlightCode): Boolean {
        val name = code.toString()
        return name.startsWith("EXIT_") || name == "STORED" || name == "PART_PENDING" || name == "REJECTED" || name == "SIM_FULL"
    }

    private val terminalLocal = ThreadLocal<Boolean>()

    private fun terminalDone(): Boolean = terminalLocal.get() == true
    private fun markTerminal() { terminalLocal.set(true) }
    fun resetTerminal() { terminalLocal.remove() }

    /** The SMS_DELIVER arrival note at DELIVER_INTENT (spec B.7 since_last_rx). */
    fun noteDeliver(monoMs: Long) {
        if (!FlightRecorderHooks.recording) return
        runCatching { FlightRecorderHooks.noteSmsRxDeliver(monoMs) }
    }

    // ------------------------------------------------------------- environment

    /** Boot id consistent with every other record: BOOT_COUNT first, derived id only as fallback (spec B.2). */
    fun currentBootId(): Long = runCatching { FlightRecorderHooks.currentBootId() }.getOrDefault(derivedBootId())

    private fun derivedBootId(): Long {
        val deltaMs = runCatching { wallClock() }.getOrDefault(System.currentTimeMillis()) -
            runCatching { monoClock() }.getOrDefault(0L)
        return kotlin.math.round(deltaMs / 10000.0).toLong()
    }

    private fun pid(): Int = runCatching { Process.myPid() }.getOrDefault(0)

    /**
     * `mono` of process start in the elapsedRealtime timebase (spec B.5 row 1),
     * from ApplicationStartInfo's process-start timestamp (API 35+), never the
     * first-touch time of this object. Below API 35 the best-effort fallback is
     * the mono clock at call time.
     */
    fun processStartMonoMs(context: Context?): Long {
        val fallback = runCatching { monoClock() }.getOrDefault(0L)
        if (android.os.Build.VERSION.SDK_INT < 35) return fallback
        val am = runCatching { context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrDefault(null)
            ?: return fallback
        val reasons = runCatching { am.getHistoricalProcessStartReasons(1) }.getOrDefault(emptyList()) ?: emptyList()
        val mine = reasons.firstOrNull { it.pid == android.os.Process.myPid() } ?: reasons.firstOrNull()
        val ts = mine?.startupTimestamps ?: emptyMap()
        val forkNs = ts[android.app.ApplicationStartInfo.START_TIMESTAMP_FORK]
            ?: ts[android.app.ApplicationStartInfo.START_TIMESTAMP_LAUNCH]
        if (forkNs == null || forkNs <= 0L) return fallback
        // The startup timestamps are monotonic-uptime nanoseconds; convert into the
        // elapsedRealtime timebase every other mono value uses (spec B.2).
        val forkUptimeMs = forkNs / 1_000_000L
        val sleepMs = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis()
        return forkUptimeMs + sleepMs
    }

    /** Cold start or not: the newest process-start reason is the SMS broadcast (API 35+ only). */
    fun coldStart(context: Context? = null): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT < 35) return@runCatching false
        val am = context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching false
        val reasons = am.getHistoricalProcessStartReasons(1)
        if (reasons.isNullOrEmpty()) return@runCatching false
        reasons.first().reason == android.app.ApplicationStartInfo.START_REASON_BROADCAST
    }.getOrDefault(false)

    fun dozeState(context: Context?): Map<String, Any?> {
        val power = if (context == null) null else runCatching {
            context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        }.getOrDefault(null)
        if (power == null) return emptyMap()
        return mapOf(
            "deep" to runCatching { power.isDeviceIdleMode }.getOrDefault(false),
            "light" to runCatching { power.isDeviceLightIdleMode }.getOrDefault(false),
            "power_save" to runCatching { power.isPowerSaveMode }.getOrDefault(false),
        )
    }

    fun processImportance(): Int = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance
    }.getOrDefault(-1)

    fun roleHeld(context: Context?): Boolean = runCatching {
        org.evensteven.phone.sms.AndroidSmsRoleGate(context!!).isSmsRoleHeld()
    }.getOrDefault(false)

    // ------------------------------------------------------------- PDU fields

    data class UdInfo(val udhHex: String, val concatRef: Int?, val concatSeq: Int?, val concatCount: Int?)

    fun pduUdInfo(pdu: ByteArray): UdInfo {
        var pos = 0
        fun need(n: Int): Boolean = pos >= 0 && n >= 0 && pos + n <= pdu.size
        fun u8(): Int = pdu[pos++].toInt() and 0xFF
        if (!need(1)) return UdInfo("", null, null, null)
        val scaLen = u8()
        pos += scaLen
        if (!need(1)) return UdInfo("", null, null, null)
        val firstOctet = u8()
        val udhi = firstOctet and 0x40 != 0
        if (!need(4)) return UdInfo("", null, null, null)
        val oaDigits = u8()
        val oaType = u8()
        if (oaDigits !in 1..20 || oaType and 0x80 == 0) return UdInfo("", null, null, null)
        val oaOctets = (oaDigits + 1) / 2
        pos += oaOctets
        if (!need(10)) return UdInfo("", null, null, null)
        pos += 9 // pid dcs scts
        u8() // udl
        val udStart = pos
        if (!udhi) return UdInfo("", null, null, null)
        if (!need(1)) return UdInfo("", null, null, null)
        val udhl = u8()
        if (udhl < 2 || udStart + 1 + udhl > pdu.size) return UdInfo("", null, null, null)
        val udhEnd = udStart + 1 + udhl
        val udhBytes = pdu.copyOfRange(udStart + 1, udhEnd)
        val udhHex = udhBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        var ref: Int? = null
        var seq: Int? = null
        var count: Int? = null
        var off = udStart + 1
        while (off + 2 <= udhEnd) {
            val iei = pdu[off].toInt() and 0xFF
            val iel = pdu[off + 1].toInt() and 0xFF
            if (off + 2 + iel > udhEnd) break
            if (iei == 0x00 || iei == 0x08) {
                val needLen = if (iei == 0x00) 3 else 4
                if (iel == needLen) {
                    if (iei == 0x00) {
                        ref = pdu[off + 2].toInt() and 0xFF
                        count = pdu[off + 3].toInt() and 0xFF
                        seq = pdu[off + 4].toInt() and 0xFF
                    } else {
                        ref = ((pdu[off + 2].toInt() and 0xFF) shl 8) or (pdu[off + 3].toInt() and 0xFF)
                        count = pdu[off + 4].toInt() and 0xFF
                        seq = pdu[off + 5].toInt() and 0xFF
                    }
                }
            }
            off += 2 + iel
        }
        return UdInfo(udhHex, ref, seq, count)
    }

    /** Spec B.5 last paragraph: WAP_PUSH_INTENT fields, all extras, header and data hex. */
    fun wapPushIntentFields(context: Context?, intent: Intent): Map<String, Any?> {
        if (!FlightRecorderHooks.recording) return emptyMap() // spec B.6: zero cost when off
        val extras = intent.extras
        val names = extras?.keySet()?.toList().orEmpty()
        fun hex(key: String): String? = runCatching {
            val v = extras?.get(key)
            (v as? ByteArray)?.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.getOrDefault(null)
        return mapOf(
            "action" to runCatching { intent.action }.getOrDefault(null),
            "type" to runCatching { intent.type }.getOrDefault(null),
            "extra_names" to names,
            "header_hex" to hex("header"),
            "data_hex" to hex("data"),
            "transaction_id_hex" to hex("transactionId"),
            "pdu_type" to runCatching { extras?.get("pduType") }.getOrDefault(null),
            "content_type_parameters" to runCatching { extras?.get("contentTypeParameters") }.getOrDefault(null),
            "subscription" to subscriptionOfIntent(intent),
            "slot" to slotOfIntent(intent),
            "doze" to dozeState(context),
            "role_held" to roleHeld(context),
        )
    }

    /** Spec B.5 table row 1 fields for the SMS_DELIVER intent, complete and unmasked. */
    fun deliverIntentFields(context: Context?, intent: Intent): Map<String, Any?> {
        if (!FlightRecorderHooks.recording) return emptyMap() // spec B.6: zero cost when off
        val extras = intent.extras
        val names = extras?.keySet()?.toList().orEmpty()
        val pdus = runCatching {
            extras?.get("pdus") as? Array<*>
        }.getOrDefault(null)
        val count = pdus?.size ?: 0
        val messages = runCatching {
            android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent)?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val perPdu = messages.mapIndexed { i, m -> perPduFields(m, i) }
        val rawPdus = pdus?.filterIsInstance<ByteArray>()
        val f = mutableMapOf<String, Any?>(
            "action" to runCatching { intent.action }.getOrDefault(null),
            "extra_names" to names,
            "pdus_count" to count,
            "format" to runCatching { intent.getStringExtra("format") }.getOrDefault(null),
            "subscription" to subscriptionOfIntent(intent),
            "slot" to slotOfIntent(intent),
            "message_id" to messageIdOfIntent(intent),
            "pdus" to perPdu,
            "proc_importance" to processImportance(),
            "proc_start_mono" to processStartMonoMs(context),
            "cold_start" to coldStart(context),
            "doze" to dozeState(context),
            "role_held" to roleHeld(context),
        )
        rawPdus?.forEachIndexed { i, p ->
            f["pdu_${i}_hex"] = p.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            f["pdu_${i}_length"] = p.size
        }
        return f
    }

    private fun perPduFields(m: android.telephony.SmsMessage, index: Int): Map<String, Any?> {
        @Suppress("DEPRECATION")
        val pdu = runCatching { m.pdu }.getOrDefault(null) ?: ByteArray(0)
        val info = pduUdInfo(pdu)
        val concat = if (info.concatRef != null || info.concatSeq != null || info.concatCount != null) {
            mapOf(
                "ref" to info.concatRef,
                "seq" to info.concatSeq,
                "count" to info.concatCount,
            )
        } else null
        return mapOf(
            "index" to index,
            "hex" to pdu.joinToString("") { "%02x".format(it.toInt() and 0xff) },
            "length" to pdu.size,
            "sender" to runCatching { m.originatingAddress }.getOrDefault(null),
            "service_centre_time" to runCatching { m.timestampMillis }.getOrDefault(null),
            "protocol_id" to runCatching { m.protocolIdentifier }.getOrDefault(null),
            "message_class" to runCatching { m.messageClass?.name }.getOrDefault(null),
            "status_report" to runCatching { m.isStatusReportMessage }.getOrDefault(false),
            "reply_path" to runCatching { m.isReplyPathPresent }.getOrDefault(false),
            "udh_hex" to info.udhHex,
            "concat" to concat,
        )
    }

    fun subscriptionOfIntent(intent: Intent): Int? {
        for (key in listOf(
                "android.telephony.extra.SUBSCRIPTION_INDEX",
                android.telephony.TelephonyManager.EXTRA_SUBSCRIPTION_ID,
                "subscription",
            )) {
            val present = runCatching { intent.hasExtra(key) }.getOrDefault(false)
            if (!present) continue
            val v = runCatching { intent.getIntExtra(key, -1) }.getOrDefault(-1)
            if (v >= 0) return v
        }
        return null
    }

    fun slotOfIntent(intent: Intent): Int? {
        val v = runCatching { intent.getIntExtra("android.telephony.extra.SLOT_INDEX", -1) }.getOrDefault(-1)
        return if (v >= 0) v else null
    }

    fun messageIdOfIntent(intent: Intent): Long? {
        val v = runCatching { intent.getLongExtra("messageId", 0L) }.getOrDefault(0L)
        return if (v != 0L) v else null
    }

    fun foregroundFlag(intent: Intent): Boolean =
        (runCatching { intent.flags }.getOrDefault(0) and android.content.Intent.FLAG_RECEIVER_FOREGROUND) != 0

    /** Exception class, message and the first 10 stack frames (spec B.5 EXIT_EXCEPTION). */
    fun exceptionFields(e: Throwable?): Map<String, Any?> {
        if (e == null) return mapOf("class" to null, "message" to null)
        return mapOf(
            "class" to e.javaClass.name,
            "message" to e.message,
            "frames" to e.stackTrace.take(10).map { it.toString() },
        )
    }
}
