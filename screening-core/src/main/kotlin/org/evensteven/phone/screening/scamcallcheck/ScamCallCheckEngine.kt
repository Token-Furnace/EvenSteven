package org.evensteven.phone.screening.scamcallcheck

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * CallId-bound async ScamCallCheck lookup engine core (ES-PEI23 ENGINE spec
 * lines 10/16/17/21).
 *
 * - startLookup returns immediately: never delays ring, never blocks answer.
 * - Bounded: TIMEOUT_MS hard cap (3_000 ms) chosen short so a result can land
 *   while the same callId is still ringing; nothing waits longer.
 * - Results bound to callId: stale/wrong-call/late results are discarded
 *   silently (log category only, no numbers).
 * - No numbers in logs or persistence: the engine logs category-only strings
 *   via [logCategory]; digits never reach any log. The pending map is
 *   in-memory, call-scoped, expiring with the call (cleared on deliver or
 *   endCall) - no result cache outlives the call.
 */
interface ScamCallCheckTransport {
    /**
     * Single GET https://scamcallcheck.com/api/number/{digits} - digits only
     * in the path, no other fields/headers/params. Implementations call
     * [onResponse] exactly once, from any thread.
     *
     * [recheck] is re-evaluated by the transport IMMEDIATELY before the GET
     * leaves (after queueing, before the network): when it is false the call
     * was ended, answered, superseded or its consent revoked in the meantime,
     * so zero bytes are transmitted and [onResponse] reports unavailable.
     */
    fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean = { true })
}

interface ScamCallCheckListener {
    fun onLookupResult(callId: String, lookup: ScamCallCheckLookup)
    /** Skip/unavailable/timeout/discard: silent, UI shows nothing. */
    fun onLookupUnavailable(callId: String)
}

class ScamCallCheckEngine(
    private val transport: ScamCallCheckTransport,
    private val transmission: () -> Boolean = { false },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val logCategory: (String) -> Unit = {},
) {
    private val pending = ConcurrentHashMap<String, Pending>()
    private val seq = AtomicLong()

    /** Short hard cap; state exact: 3_000 ms, never extended. Returns the lookup generation. */
    fun startLookup(
        callId: String,
        digits: String,
        listener: ScamCallCheckListener,
        recheck: () -> Boolean = { true },
        token: Long = 0L,
        ownerNow: () -> Boolean = { true },
    ): Long {
        if (callId.isBlank() || digits.isBlank()) {
            listener.onLookupUnavailable(callId)
            return -1L
        }
        if (!transmission()) {
            listener.onLookupUnavailable(callId)
            return -1L
        }
        val deadline = clockMs() + timeoutMs
        val generation = seq.incrementAndGet()
        // ENGINE RACE FIX pending-overwrite ownership CAS: the write goes forward
        // only when the slot is absent, owned by this same token (own supersede)
        // or this call instance still owns the id (facade ownerNow re-evaluated
        // atomically inside the key lock) - a stale call whose id was reused can
        // never overwrite the new owner's pending.
        val installed = pending.compute(callId) { _, current ->
            if (ownerNow() || (current != null && current.token == token)) {
                Pending(callId, digits, deadline, generation, listener, token)
            } else {
                current
            }
        }
        if (installed == null || installed.token != token || installed.generation != generation) {
            return -1L // aborted: the slot belongs to another call instance
        }
        // The executor fetch re-evaluates [beforeGet] immediately before the
        // GET: generation CAS (a superseding or reused-generation lookup moved
        // on), consent, still-ringing and the bounded deadline all cancel the
        // queued fetch with zero transmission; end/remove callbacks alone are
        // never sufficient.
        val beforeGet = {
            recheck() && pending[callId]?.generation == generation && clockMs() < deadline
        }
        transport.get(digits, { code, body ->
            onResponse(callId, generation, code, body, token)
        }, beforeGet)
        return generation
    }

    /** Current pending generation for [callId], or null when none is queued. */
    fun generationOf(callId: String): Long? = pending[callId]?.generation

    /**
     * The call ended/answered: its pending lookup expires with the call.
     *
     * Ownership compare-and-remove: only the call instance that owns the slot
     * (same per-call token captured at start) ends it. A delayed endCall for
     * an OLD call whose id was reused by a NEW call (different token) never
     * removes the new call's pending - no ID-only removal. The old global-seq
     * snapshot raced: executed late (after the reused id started the new call)
     * it snapshotted a seq past the new call's generation and removed it.
     */
    fun endCall(callId: String, token: Long) {
        pending.compute(callId) { _, current ->
            if (current != null && current.token == token) null else current
        }
    }

    /**
     * Transport thread entry: bound to callId, bounded, discard rules all silent.
     *
     * Check-and-act atomic vs removal - ONE CAS decides the single winner:
     * - the slot is owned by this exact (generation, token) pair => winner:
     *   taken (removed) right here, BEFORE any compute or delivery, so an end
     *   that runs after this CAS finds nothing to remove and cannot un-win it;
     * - the slot is gone (end already removed it / the winner was already
     *   taken by a replay) or owned by a newer pair => not the winner:
     *   discarded with zero listener actions - either the response delivers
     *   before the end or the end wins and the response is discarded, never
     *   both, counts prove exactly one.
     */
    fun onResponse(callId: String, generation: Long, code: Int, body: String?, token: Long = 0L) {
        var winner: Pending? = null
        pending.compute(callId) { _, current ->
            winner = null // per-invocation reset: a CAS retry re-evaluates fresh
            if (current != null && current.generation == generation && current.token == token) {
                winner = current
                null
            } else {
                current
            }
        }
        val entry = winner ?: run {
            logCategory("discarded_stale_or_wrong_call")
            return
        }
        if (clockMs() >= entry.deadline) {
            // Late result: discard silently, log category only, no numbers.
            logCategory("discarded_late")
            return
        }
        deliver(entry, code, body)
    }

    /**
     * Wrong-call guard with an explicit digits check: a response whose digits
     * do not match the pending lookup for that callId is discarded silently.
     */
    fun onResponseFor(callId: String, digits: String, code: Int, body: String?) {
        val entry = pending[callId]
        if (entry == null || entry.digits != digits) {
            logCategory("discarded_wrong_call")
            return
        }
        onResponse(callId, entry.generation, code, body, entry.token)
    }

    private fun deliver(entry: Pending, code: Int, body: String?) {
        val outcome = ScamCallCheckParse.parse(if (code == 200) body else null, entry.digits)
        val lookup = (outcome as? ScamCallCheckParseOutcome.Parsed)?.lookup
        if (lookup == null) {
            if (code == 200) logCategory("discarded_response_mismatch")
            logCategory("lookup_unavailable")
            entry.listener.onLookupUnavailable(entry.callId)
            return
        }
        entry.listener.onLookupResult(
            entry.callId,
            lookup.copy(
                lifetimeToken = entry.token,
                lookupGeneration = entry.generation,
            ),
        )
    }

    private data class Pending(
        val callId: String,
        val digits: String,
        val deadline: Long,
        val generation: Long,
        val listener: ScamCallCheckListener,
        val token: Long = 0L,
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 3_000L
    }
}
