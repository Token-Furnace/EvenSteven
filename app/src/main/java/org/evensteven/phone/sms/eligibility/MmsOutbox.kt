package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.data.CarrierSmsHistoryMapper

/**
 * State of the picture and group messages we send (#42, #450): which rows this
 * process handed to the platform, and the only place that moves a sent row
 * from one box to another. Each check and its write happen under [lock], so a
 * result and the clean-up of lost results cannot overwrite each other.
 * No Android here: the message store sits behind [Rows].
 */
internal class MmsOutbox(private val lock: Any, private val now: () -> Long, private val log: (String) -> Unit) {
    interface Rows {
        /** Ids of the rows still "sending". */
        fun waiting(): List<Long>
        /** Move a definitely failed row back to "sending"; its SIM, or null when it may not be sent again. */
        fun claimFailed(row: Long): Int?
        /**
         * [onlyIfWaiting]: leave a row alone that already has its result.
         * True when the row was actually written; false when the guard
         * left it alone (its result arrived elsewhere).
         */
        fun write(row: Long, box: Int, respSt: Int?, onlyIfWaiting: Boolean): Boolean
    }

    private val started = mutableMapOf<Long, Long>()

    fun started(row: Long) { synchronized(lock) { started[row] = now() } }

    /** SIM of the claimed row, or null: refused, or the message store failed (then nothing was sent). */
    fun claim(rows: Rows, row: Long): Int? = synchronized(lock) {
        try {
            rows.claimFailed(row)?.also { started[row] = now() }
        } catch (e: Exception) {
            log("RESEND category=${e.javaClass.simpleName}"); null
        }
    }

    /**
     * Final state of one sent row; [respSt] null = a definite failure, which
     * also clears an earlier "not confirmed". When the store refuses the write
     * the row stays "sending" and [settleAbandoned] picks it up later.
     */
    fun settle(rows: Rows, row: Long, box: Int, respSt: Int? = null) {
        synchronized(lock) {
            started.remove(row)
            if (row < 0) return
            try { rows.write(row, box, respSt, onlyIfWaiting = false) } catch (e: Exception) { log("SETTLE category=${e.javaClass.simpleName}") }
        }
    }

    /**
     * Rows still "sending" whose result is lost (see [MmsRules.abandoned]): the
     * carrier may have them, so they become "not confirmed" and are never sent
     * again by us. A result that does arrive later still corrects the row.
     * [onAbandoned] runs once per row actually settled as not confirmed, so
     * the caller can tell the user (#1117) instead of leaving the change
     * visible only inside the conversation.
     */
    fun settleAbandoned(rows: Rows, onAbandoned: (Long) -> Unit = {}) {
        synchronized(lock) {
            try {
                MmsRules.abandoned(rows.waiting(), started, now()).forEach { row ->
                    log("SETTLE category=unconfirmed")
                    started.remove(row)
                    // Only a row this pass actually settled as not confirmed
                    // is reported: a row whose result arrived meanwhile (the
                    // guarded write left it alone) gets no notice.
                    if (rows.write(row, CarrierSmsHistoryMapper.MESSAGE_TYPE_FAILED, -1, onlyIfWaiting = true)) {
                        onAbandoned(row)
                    }
                }
            } catch (e: Exception) { log("SETTLE category=${e.javaClass.simpleName}") }
        }
    }
}
