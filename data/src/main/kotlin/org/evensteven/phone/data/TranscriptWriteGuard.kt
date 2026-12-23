package org.evensteven.phone.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes transcript writes against deletes (#834, DESIGN-C 3.3).
 *
 * The call-history writer captures [currentEpoch] synchronously when a call
 * ends and re-checks [mayWrite] inside its write transaction. A delete or
 * clear-all bumps the epoch synchronously on the caller thread BEFORE its
 * asynchronous delete work is launched, and records every removed call id as
 * a tombstone; a late transcript write for a deleted call is therefore
 * rejected instead of resurrecting rows.
 *
 * `sip_call_logs.id` is AUTOINCREMENT, so a deleted id is never reused and a
 * tombstone can never match a different call. The epoch/tombstone check is
 * the policy that protects the future append-to-existing-row path; with v1's
 * atomic row+transcript insert it is a belt-and-braces guard.
 *
 * Pure JVM (no Android imports) so the policy is unit-tested directly.
 */
class TranscriptWriteGuard {
    private val epoch = AtomicLong(0L)
    private val tombstones = ConcurrentHashMap.newKeySet<Long>()

    /** Epoch to capture before scheduling a transcript write. */
    fun currentEpoch(): Long = epoch.get()

    /** Called synchronously by every delete/clear before it is scheduled. */
    fun bumpEpoch(): Long = epoch.incrementAndGet()

    /** Records a call row removed since process start. */
    fun tombstone(callId: Long) {
        tombstones.add(callId)
    }

    /** True when [callId] was not deleted and no delete happened since capture. */
    fun mayWrite(callId: Long, capturedEpoch: Long): Boolean =
        capturedEpoch == epoch.get() && callId !in tombstones
}
