package org.evensteven.flightrecorder

/**
 * One flight-recorder event (issue #744 slice 1, spec B.2).
 *
 * Canonical JSON line key order (see [FlightCodec]): `v,seq,wall,mono,boot,pid,
 * src,code[,sub][,slot][,id],f`. The optional fields `sub`, `slot` and `id` are
 * omitted when null; `f` is always present (empty object when no fields).
 *
 * Field rules (spec B.2):
 * - `v` schema version, always [SCHEMA_VERSION].
 * - `seq` strictly increasing per install, persisted, never reused: handed out
 *   by a [SequenceStore].
 * - `wall` UTC wall clock, ISO-8601 with milliseconds, e.g.
 *   `2026-12-20T17:05:23.412Z` ([FlightWall.formatUtcMs]).
 * - `mono` caller-passed `SystemClock.elapsedRealtime()` ms.
 * - `boot` caller-passed opaque boot id (`Settings.Global.BOOT_COUNT` or the
 *   fallback boot id derived from `wall - mono`).
 * - `pid` caller-passed process id.
 * - `src`/`code` fixed enums, never free text.
 * - `id` optional string tying the steps of one message or call together.
 * - `f` complete unmasked fields; values are JSON values (String, Number,
 *   Boolean, null, List, Map with string keys). NO field type takes a
 *   credential: nothing here is, or carries, a password, token or key.
 */
data class FlightEvent(
    val v: Int = SCHEMA_VERSION,
    val seq: Long,
    val wall: String,
    val mono: Long,
    val boot: Long,
    val pid: Int,
    val src: FlightSource,
    val code: FlightCode,
    val sub: Int? = null,
    val slot: Int? = null,
    val id: String? = null,
    val f: Map<String, Any?> = emptyMap(),
) {
    init {
        require(src == code.source) { "code $code does not belong to source $src" }
    }

    companion object {
        /** Schema version of the event line, written as `v`. */
        const val SCHEMA_VERSION: Int = 1
    }
}
