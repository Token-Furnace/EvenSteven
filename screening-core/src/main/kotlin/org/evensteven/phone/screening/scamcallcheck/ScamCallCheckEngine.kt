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
        pending[callId] = Pending(callId, digits, deadline, generation, listener, token)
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
     * The call ended/answered: its pending lookup expires with the call. The
     * remove is generation-bounded to the lookups queued before this end, so
     * an older end callback can never remove a newer generation's pending.
     */
    fun endCall(callId: String) {
        val endedAt = seq.get()
        pending.compute(callId) { _, current ->
            if (current == null || current.generation <= endedAt) null else current
        }
    }

    /** Transport thread entry: bound to callId, bounded, discard rules all silent. */
    fun onResponse(callId: String, generation: Long, code: Int, body: String?, token: Long = 0L) {
        val entry = pending[callId]
        if (entry == null || entry.generation != generation || entry.token != token) {
            // A newer lookup superseded this one, a different token+generation
            // pair owns the slot, or the call ended: stale.
            logCategory("discarded_stale_or_wrong_call")
            return
        }
        // Generation+token CAS remove-winner: only this callback's own
        // generation AND token pair is taken; a newer winner bound to a
        // different token+generation that replaced the pending entry between
        // the check and here is never removed by this older callback.
        pending.compute(callId) { _, current ->
            if (current?.generation == generation && current?.token == token) null else current
        }
        val queued = pending[callId]
        if (queued != null && (queued.generation != generation || queued.token != token)) {
            // A newer lookup superseded this one before delivery: stale.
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
