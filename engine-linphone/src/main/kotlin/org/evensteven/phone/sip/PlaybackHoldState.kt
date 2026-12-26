package org.evensteven.phone.sip

/**
 * #831 outgoing playback-hold state: per-call hold records over the one
 * core-global playback gain. The gain is captured by the first armed
 * call and restored when the last record goes; re-arming a held call is
 * idempotent and keeps its first start time (the limit is measured from
 * the first arm, never restarted by a re-arm). Extracted from
 * LinphoneEngine so the arm/release/gain-restore semantics run in host
 * unit tests with a fake clock and gain sink; the engine owns the
 * platform calls and the release poller.
 */
internal class PlaybackHoldState(
    private val nowMs: () -> Long,
    private val getGainDb: () -> Float,
    private val setGainDb: (Float) -> Unit
) {
    private class Record(val startedMs: Long, val previousGainDb: Float)

    private val records = mutableMapOf<String, Record>()

    /** Arm [key]; true when newly armed (gain silenced). Re-arm of a held key is a no-op keeping its start time. */
    fun arm(key: String): Boolean {
        if (key in records) return false
        val previousGainDb = records.values.firstOrNull()?.previousGainDb ?: getGainDb()
        records[key] = Record(nowMs(), previousGainDb)
        setGainDb(-80f)
        return true
    }

    /** Release [key]; held-for ms, or null when not held. Restores the captured gain when the last record goes. */
    fun release(key: String): Long? {
        val removed = records.remove(key) ?: return null
        if (records.isEmpty()) setGainDb(removed.previousGainDb)
        return nowMs() - removed.startedMs
    }

    fun isHeld(key: String): Boolean = key in records

    fun startedMs(key: String): Long? = records[key]?.startedMs

    fun keys(): Set<String> = records.keys.toSet()

    fun isEmpty(): Boolean = records.isEmpty()
}
