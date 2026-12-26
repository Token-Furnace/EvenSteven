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
        // Building the event is inside the guard too: receipt goes on whatever happens here.
        runCatching {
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
            FlightRecorderHooks.record(e)
        }
        if (isTerminal(code)) markTerminal()
    }

    /**
     * One role-gate exit (spec B.5): a throwing gate is EXIT_GATE_EXCEPTION with
     * the exception fields, a lost role is the caller's [lostCode]; exactly one
     * terminal per delivery is kept by [emit]'s suppression.
     */
    internal fun emitRoleGateExit(
        gate: org.evensteven.phone.sms.eligibility.GateCheckResult,
        lostCode: FlightCode,
        category: String,
        extra: Map<String, Any?> = emptyMap(),
        log: ((String) -> Unit)? = null,
    ) {
        when (gate.check) {
            org.evensteven.phone.sms.eligibility.GateCheck.EXCEPTION -> emit(
                org.evensteven.flightrecorder.SmsRxCode.EXIT_GATE_EXCEPTION,
                f = exceptionFields(gate.error).plus("category" to category).plus(extra),
            )
            else -> {
                log?.let { runCatching { it("ROLE_LOST category=$category") } }
                emit(lostCode, f = mapOf("category" to category).plus(extra))
            }
        }
    }

    private fun isTerminal(code: FlightCode): Boolean {
        val name = code.toString()
        return name.startsWith("EXIT_") || name == "STORED" || name == "PART_PENDING" || name == "REJECTED" || name == "SIM_FULL" || name == "FLASH_DISPLAYED"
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
     * from the recorder's cached snapshot refresh (API 35+ only). Below API 35 -
     * or before the first refresh - the value is UNKNOWN and the record says so
     * (null) instead of a plausible wrong call-time mono: the DELIVER_INTENT
     * field is "mono of process start", not "now". Never a binder poll on this
     * thread (spec B.6 receive path never blocks). API 35+ behaviour unchanged.
     */
    fun processStartMonoMs(context: Context?): Long? {
        return FlightRecorderHooks.snapshotProcStartMonoMs()
    }

    /** Cold start or not: the newest process-start reason is the SMS broadcast (API 35+ only), cached snapshot. */
    fun coldStart(context: Context? = null): Boolean = FlightRecorderHooks.snapshotColdStart()

    fun dozeState(context: Context?): Map<String, Any?> = FlightRecorderHooks.snapshotDoze()

    fun processImportance(): Int = FlightRecorderHooks.snapshotProcImportance()

    fun roleHeld(context: Context?): Any =
        FlightRecorderHooks.snapshotRoleHeld() ?: org.evensteven.phone.flightrecorder.FlightSmsStateReader.UNAVAILABLE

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
        return runCatching { wapPushIntentFieldsUnsafe(context, intent) }
            .getOrElse { mapOf("fields_failed" to it.javaClass.name) }
    }

    private fun wapPushIntentFieldsUnsafe(context: Context?, intent: Intent): Map<String, Any?> {
        // Hostile bundle: every extras access fails closed to empty fields, never a throw
        // before the WAP_PUSH_INTENT emit (spec B.5 fail-closed, BadParcelableException reachable).
        val extras = runCatching { intent.extras }.getOrDefault(null)
        val names = runCatching { extras?.keySet() }.getOrDefault(null)?.toList().orEmpty()
        fun hex(key: String): String? = runCatching {
            val v = extras?.get(key)
            (v as? ByteArray)?.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.getOrDefault(null)
        return mapOf(
            "action" to runCatching { intent.action }.getOrDefault(null),
            "type" to runCatching { intent.type }.getOrDefault(null),
            "extra_names" to names,
            // spec B.5 WAP_PUSH row: all extras - names AND values, unlike the SMS row's
            // "(names)" - so arbitrary extra values are recorded too, where JSON-safe
            // (byte arrays as hex strings); credential-named extras are skipped by
            // construction (spec B.2, FlightCodec.credentialRefused).
            "extras" to extrasValues(extras, names),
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

    /** All extras by name with their values, JSON-safe only (spec B.5 WAP_PUSH all extras). */
    private fun extrasValues(extras: android.os.Bundle?, names: List<String>): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        for (name in names) {
            if (org.evensteven.flightrecorder.FlightCodec.credentialRefused(name)) continue
            val raw = runCatching { extras?.get(name) }.getOrDefault(null)
            val safe = jsonSafeValue(raw)
            if (safe === UNSAFE) continue // not JSON-safe: value not recorded, name stays
            out[name] = safe
        }
        return out
    }

    private val UNSAFE = Any()

    /** Byte arrays -> hex strings; JSON-safe scalars kept; anything else unsafe (never
     *  half-encodable, so one bad extra cannot kill the whole record). */
    private fun jsonSafeValue(v: Any?): Any? {
        if (v == null) return null
        return when {
            v is ByteArray -> v.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            v is String || v is Boolean -> v
            v is Number -> when {
                v is Double && (v.isNaN() || v.isInfinite()) -> UNSAFE
                v is Float && (v.isNaN() || v.isInfinite()) -> UNSAFE
                else -> v
            }
            v is List<*> -> v.map { jsonSafeValue(it) }.filterNot { it === UNSAFE }
            v is Map<*, *> -> v.entries.mapNotNull { e ->
                if (org.evensteven.flightrecorder.FlightCodec.credentialRefused(e.key?.toString() ?: "")) return@mapNotNull null
                val safe = jsonSafeValue(e.value)
                if (safe === UNSAFE) null else (e.key.toString() to safe)
            }.toMap()
            else -> UNSAFE
        }
    }

    /** Spec B.5 table row 1 fields for the SMS_DELIVER intent, complete and unmasked. */
    fun deliverIntentFields(context: Context?, intent: Intent): Map<String, Any?> {
        if (!FlightRecorderHooks.recording) return emptyMap() // spec B.6: zero cost when off
        return runCatching { deliverIntentFieldsUnsafe(context, intent) }
            .getOrElse { mapOf("fields_failed" to it.javaClass.name) }
    }

    private fun deliverIntentFieldsUnsafe(context: Context?, intent: Intent): Map<String, Any?> {
        // Hostile bundle: every extras access fails closed to empty fields, never a throw
        // before the DELIVER_INTENT emit (spec B.5 fail-closed, BadParcelableException reachable).
        val extras = runCatching { intent.extras }.getOrDefault(null)
        val names = runCatching { extras?.keySet() }.getOrDefault(null)?.toList().orEmpty()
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
