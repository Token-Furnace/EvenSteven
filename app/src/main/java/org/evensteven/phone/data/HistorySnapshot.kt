package org.evensteven.phone.data

import org.evensteven.phone.model.UnifiedCallRecord

/** Resolve names off the UI thread, but select allowed rows and labels at publication. */
internal class HistorySnapshot(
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
