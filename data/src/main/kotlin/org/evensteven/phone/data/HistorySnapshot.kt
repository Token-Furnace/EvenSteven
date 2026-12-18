package org.evensteven.phone.data

import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord

/**
 * Resolve names off the UI thread, but select allowed rows and labels at publication.
 *
 * Public because :app consumes it across the :data module boundary (#15);
 * pure JVM, depending only on :core-model types.
 */
class HistorySnapshot(
    private val sip: List<UnifiedCallRecord>,
    private val merged: List<UnifiedCallRecord>,
    resolveName: (UnifiedCallRecord) -> UnifiedCallRecord
) {
    private val namedSip = sip.map(resolveName)
    private val namedMerged = merged.map(resolveName)

    fun visible(callLogAccess: Boolean, contactsAccess: Boolean): List<UnifiedCallRecord> = when {
        callLogAccess && contactsAccess -> namedMerged
        callLogAccess -> merged
        contactsAccess -> namedSip
        else -> sip
    }
}

/**
 * Publication decision for one history refresh (#34 step 4 preserve-half):
 * SIP history must stay visible without READ_CALL_LOG in every launch/resume
 * state, while cellular rows still require call-log access.
 *
 * [previous] models the warm UI state (already SIP-filtered synchronously on
 * role loss, or the initial empty list on cold start). A failed local SIP
 * read ([sipLogs] == null) must never masquerade as "no SIP history": retain
 * the previously visible rows, still dropping cellular rows when call-log
 * access is absent. SIP rows live in the local store, so their visibility
 * depends only on that read succeeding — never on READ_CALL_LOG, and never
 * on a SIP account still existing (rows outlive account deletion; the label
 * falls back at read time).
 *
 * Public because :app consumes it across the :data module boundary (#15),
 * like HistorySnapshot.
 */
object HistoryPublication {
    fun visible(
        previous: List<UnifiedCallRecord>,
        sipLogs: List<UnifiedCallRecord>?,
        merged: List<UnifiedCallRecord>,
        callLogAccess: Boolean,
        contactsAccess: Boolean,
        resolveName: (UnifiedCallRecord) -> UnifiedCallRecord
    ): List<UnifiedCallRecord> {
        if (sipLogs == null) {
            return if (callLogAccess) previous
            else previous.filter { it.transportType == CallTransportType.SIP }
        }
        return HistorySnapshot(sipLogs, merged, resolveName).visible(callLogAccess, contactsAccess)
    }
}
