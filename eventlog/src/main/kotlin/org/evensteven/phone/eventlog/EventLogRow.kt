package org.evensteven.phone.eventlog

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row of the shared #851 event log (schema v1, used by every lane).
 *
 * Codes are stored exactly as the OS/network reported them; nothing here is
 * invented wording. Mapping sites cite the standard:
 *
 * - `sip_code` / `sip_reason_phrase`: RFC 3261 §7.2 defines
 *   `Status-Line = SIP-Version SP Status-Code SP Reason-Phrase CRLF`, and
 *   RFC 3261 §21 lists the 1xx-6xx status codes. The phrase is stored
 *   verbatim (bounded and sanitized), never re-worded.
 * - `q850_cause`: ITU-T Q.850 cause values, carried in SIP by the RFC 3326
 *   `Reason` header (`Reason: protocol *( ";" protocol-parameters )`, e.g.
 *   `Reason: Q.850;cause=16`). RFC 3398 §A maps between Q.850/ISUP causes
 *   and SIP status codes; the cause is stored as reported, not re-derived.
 * - `android_disconnect_code`: the numeric `android.telecom.DisconnectCause`
 *   code Android Telecom handed to the app.
 *
 * `ims_reason` is deliberately absent in v1: nothing in either engine
 * produces it yet (readiness audit §4), and adding a column later is cheap.
 *
 * Indexes mirror the queries in [EventLogDao]: time-window pruning
 * (`ts_wall_ms`), single-event lookup by call (`call_id`), and kind filters.
 */
@Entity(
    tableName = "event_log",
    indices = [
        Index(value = ["ts_wall_ms"]),
        Index(value = ["call_id"]),
        Index(value = ["kind"]),
    ],
)
data class EventLogRow(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,

    /** Wall-clock time, epoch milliseconds (#609: kept separate from elapsed). */
    @ColumnInfo(name = "ts_wall_ms")
    val tsWallMs: Long,

    /** Monotonic time since boot, milliseconds (#609). */
    @ColumnInfo(name = "ts_elapsed_ms")
    val tsElapsedMs: Long,

    /** [EventKind] name as text (extensible without a migration). */
    @ColumnInfo(name = "kind")
    val kind: String,

    /** [EventDirection] name as text, or null when the kind has no direction. */
    @ColumnInfo(name = "direction")
    val direction: String? = null,

    /** Account id / SIM subscription reference, or null. */
    @ColumnInfo(name = "line_ref")
    val lineRef: String? = null,

    /** SIP Call-ID (or the app's call key), linking the Recents card (#846). */
    @ColumnInfo(name = "call_id")
    val callId: String? = null,

    /** Lane-defined outcome token, closed per kind in code (e.g. ANSWERED). */
    @ColumnInfo(name = "outcome")
    val outcome: String? = null,

    @ColumnInfo(name = "sip_code")
    val sipCode: Int? = null,

    @ColumnInfo(name = "sip_reason_phrase")
    val sipReasonPhrase: String? = null,

    @ColumnInfo(name = "q850_cause")
    val q850Cause: Int? = null,

    @ColumnInfo(name = "android_disconnect_code")
    val androidDisconnectCode: Int? = null,

    /** Bounded sanitized app-originated text; debug tier only, never audio or message bodies. */
    @ColumnInfo(name = "detail")
    val detail: String? = null,
)
