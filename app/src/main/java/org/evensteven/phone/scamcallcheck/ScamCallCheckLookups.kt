package org.evensteven.phone.scamcallcheck

import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckEngine
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckNumbers

/**
 * App-side ScamCallCheck lookup facade (ES-PEI23 ENGINE integration points).
 *
 * start(callId, caller) computes eligibility via the shared utils, then starts
 * the callId-bound async lookup. It returns immediately; nothing here blocks
 * ring or answer. The UI slice registers [listener] to consume results while
 * the same callId rings; attribution fields ride inside [ScamCallCheckLookup].
 *
 * Gate (superseding decision): opt-in switch itself AND the line's lookup
 * consent ENABLED; unknown/unclear consent never sends (fail-closed).
 */
object ScamCallCheckLookups {

    private val lock = Any()
    private val startedLines = mutableMapOf<String, MutableSet<String>>()
    private val startedCalls = mutableMapOf<String, CallGate>()
    private val consentSeq = java.util.concurrent.atomic.AtomicLong()
    private class CallGate(
        var started: Boolean,
        var identity: String?,
        var generation: Long = 0L,
        var ringing: Boolean = true,
        var consentLine: String? = null,
        var token: Long = 0L,
        var callerClass: String? = null,
        var consentGen: Long = -1L,
        var digits: String? = null,
        var homeCountry: String? = null,
        var contentGen: Long = 0L,
    )

    /**
     * ENGINE RACE FIX full-stamp gate identity: token + content generation +
     * content fields captured together, so a same-object same-token in-place
     * refinement (digits/consentGen changed) is a DIFFERENT stamp - a stale
     * resume can never pass on object identity and token alone.
     */
    private data class GateStamp(
        val token: Long,
        val contentGen: Long,
        val generation: Long,
        val digits: String?,
        val consentGen: Long,
        val identity: String?,
        val consentLine: String?,
        val callerClass: String?,
        val homeCountry: String?,
    )

    private fun stampOf(gate: CallGate): GateStamp = GateStamp(
        token = gate.token,
        contentGen = gate.contentGen,
        generation = gate.generation,
        digits = gate.digits,
        consentGen = gate.consentGen,
        identity = gate.identity,
        consentLine = gate.consentLine,
        callerClass = gate.callerClass,
        homeCountry = gate.homeCountry,
    )

    private fun stampMatches(gate: CallGate, stamp: GateStamp, includeGeneration: Boolean = true): Boolean = synchronized(lock) {
        gate.token == stamp.token && gate.contentGen == stamp.contentGen &&
            gate.digits == stamp.digits && (!includeGeneration || gate.generation == stamp.generation)
    }

    private data class GateSnapshot(
        val identity: String?,
        val consentLine: String?,
        val callerClass: String?,
        val token: Long,
        val digits: String?,
        val consentGen: Long,
    )

    /**
     * Owner-store read for the pre-GET consent recheck. Prod leaves it null and
     * reads the live app store; a harness points it at a fake owner store (the
     * store itself, never a consent override) so the fail-closed recheck runs
     * without an Android app instance.
     */
    internal var ownerStore: (() -> ScreeningConfig?)? = null

    /** Test seam: fake transport counts GETs without network (mock synthetic only). */
    internal var testTransport: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport? = null

    /**
     * Test-isolation seam: clears any cached engine so the next synthetic case
     * rebinds the fake transport BEFORE engine init. Production path unchanged
     * (single cached engine in prod). Synthetic cases must install the fake
     * BEFORE any start; assertSyntheticIsolated fails loudly if a production
     * transport could still be cached into a synthetic case.
     */
    internal fun resetEngineForTest() {
        engineInit = null
    }

    /**
     * Test-only harness reset: clears every standing gate and line registry so
     * reused call ids between tests cannot pollute the next case (order-dependent
     * false results). Production duplicate suppression is untouched - same-call
     * duplicate verdicts stay suppressed by the gate's started flag.
     */
    internal fun resetGatesForTest() {
        synchronized(lock) {
            startedCalls.clear()
            startedLines.clear()
        }
        resetEngineForTest()
    }

    /** Test-only pause seam between the preGate capture and the engine write (null in production). */
    internal var testPauseBeforeStartLookup: (() -> Unit)? = null

    internal fun assertSyntheticIsolated() {
        if (engineInit != null && testTransport == null) {
            error("production transport cached into synthetic test setup - refusing")
        }
    }
    var listener: ScamCallCheckListener = object : ScamCallCheckListener {
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
        override fun onLookupUnavailable(callId: String) = Unit
    }

    private var engineInit: ScamCallCheckEngine? = null

    private fun engine(): ScamCallCheckEngine {
        val existing = engineInit
        if (existing != null) return existing
        synchronized(this) {
            engineInit?.let { return it }
            val created = ScamCallCheckEngine(
                transport = testTransport ?: ScamCallCheckHttpTransport(),
                // Gate enforced once in start() below (single gate site, line-aware);
                // the engine core's own transmission default stays false standalone.
                transmission = { true },
                logCategory = { msg -> try { Log.i("ScamCallCheck", msg) } catch (t: Throwable) { } },
            )
            engineInit = created
            return created
        }
    }

    /**
     * [resolveIdentity] looks the number up in the contacts once more right before
     * the GET. Both call paths pass it; without it the identity in [caller] counts.
     */
    fun start(
        callId: String,
        caller: ScamCallCheckCaller,
        screeningConfig: ScreeningConfig? = null,
        lineKey: String? = null,
        stillRinging: (() -> Boolean)? = null,
        token: Long = 0L,
        resolveIdentity: ((String) -> CallerIdentity)? = null,
    ) {
        // Consent resolution first (synchronous-cheap, never blocking ring):
        // unknown/unclear or OFF => silent resolve-and-return, no lookup, no
        // one-shot consumed (unknown-first must not burn it), no unavailable.
        val consent = ScamCallCheckLineConsent.forLine(lineKey, screeningConfig)
        if (consent != LineLookupConsent.ENABLED) {
            // Consent revoked or unclear: any lookup already queued for this
            // callId is cancelled - zero transmission, zero display - whatever
            // the earlier lineKey was; a late identity refinement that resolves
            // to a line whose lookup consent is OFF must not keep a queued
            // verdict either.
            cancelQueued(callId, token)
            return
        }
        val consentLine = lineKey
        val callerClass = caller.identity?.let { it.javaClass.simpleName }
        val skip = ScamCallCheckNumbers.skip(caller, screeningConfig)
        if (skip != null) {
            // The caller became protected (e.g. unsaved -> saved recheck): any
            // lookup already queued for this callId is cancelled - zero
            // transmission, zero display - while the response Handler is held.
            cancelQueued(callId, token)
            return
        }
        val digits = ScamCallCheckNumbers.lookupDigits(caller.number, caller.homeCountry)
        if (digits == null) {
            cancelQueued(callId, token)
            return
        }
        val oldSnap = synchronized(lock) {
            startedCalls[callId]?.let { g ->
                GateSnapshot(
                    identity = g.identity,
                    consentLine = g.consentLine,
                    callerClass = g.callerClass,
                    token = g.token,
                    digits = g.digits,
                    consentGen = g.consentGen,
                )
            }
        }
        val identicalDuplicate = oldSnap != null &&
            oldSnap.identity == lineKey &&
            oldSnap.consentLine == consentLine &&
            oldSnap.callerClass == callerClass &&
            oldSnap.token == token &&
            oldSnap.digits == digits
        val consentGeneration = if (identicalDuplicate) {
            oldSnap?.consentGen ?: consentSeq.incrementAndGet()
        } else {
            consentSeq.incrementAndGet()
        }
        // Exactly-once per callId AFTER consent, atomic check-and-start: the
        // first eligible start sends; concurrent duplicate callbacks, concurrent
        // snapshot refreshes and late identity refinement (handle -> subscription
        // resolution mid-call) share the single result - identity refinement
        // must NOT start a second GET (gate stored by callId, identity upgraded
        // in place). No second GET, no spurious unavailable.
        var captured: Pair<CallGate, GateStamp>? = null
        synchronized(lock) {
            val gate = startedCalls[callId]
            if (gate != null && gate.token == token) {
                // identity refinement mid-call upgrades the gate in place and
                // still shares the single result - never a second GET.
                gate.identity = lineKey
                gate.consentLine = lineKey
                gate.callerClass = caller.identity?.let { it.javaClass.simpleName }
                gate.consentGen = consentGeneration
                val digitsUnchanged = gate.digits == digits
                gate.digits = digits
                gate.homeCountry = caller.homeCountry
                // ENGINE RACE FIX token-published-before-start: the owner token
                // is current in the gate BEFORE engine startLookup in every
                // branch, so early cleanup between here and the post-start stamp
                // can never see an unpublished (0L or foreign) owner.
                gate.token = token
                if (gate.started) {
                    if (digitsUnchanged) return // same digits: share the single result (identity refinement pin, never a second GET)
                    // changed digits under the same token supersedes the queued
                    // lookup: drop the old same-token pending (zero transmission)
                    // and proceed with exactly one lookup under the new digits.
                    // ENGINE RACE FIX refinement advances the content stamp only on
                    // a supersede: every in-place upgrade is a new gate identity,
                    // so a stale resume captured before it can never pass the
                    // full-stamp compare (same-digits share refinements leave the
                    // starter's stamp intact - one GET, one verdict pin).
                    gate.contentGen++
                    engine().endCall(callId, token)
                } else {
                    gate.started = true
                }
                // creation-time stamp captured WITHIN this critical section
                captured = gate to stampOf(gate)
            } else if (gate != null) {
                // FOREIGN standing gate (the id was reused while the old call's
                // gate never ended cleanly): this call instance owns the id now -
                // replace it with its own gate, never upgrade the old one in
                // place and never share the old call's single result.
                val fresh = CallGate(started = true, identity = lineKey).also {
                    it.consentLine = lineKey
                    it.callerClass = caller.identity?.let { c -> c.javaClass.simpleName }
                    it.consentGen = consentGeneration
                    it.digits = digits
                    it.homeCountry = caller.homeCountry
                    it.token = token
                }
                startedCalls[callId] = fresh
                captured = fresh to stampOf(fresh)
            } else {
                startedCalls[callId] = CallGate(started = true, identity = lineKey).also {
                    it.consentLine = lineKey
                    it.callerClass = caller.identity?.let { c -> c.javaClass.simpleName }
                    it.consentGen = consentGeneration
                    it.digits = digits
                    it.homeCountry = caller.homeCountry
                    // ENGINE RACE FIX: the owner token is published atomically at
                    // gate creation, BEFORE engine startLookup - early cleanup
                    // between creation and the post-start stamp can never see an
                    // unpublished (0L) owner and mis-remove or miss the remove.
                    it.token = token
                }
                captured = (startedCalls[callId] as CallGate) to stampOf(startedCalls[callId] as CallGate)
            }
        }
        val preGate = captured?.first
        val preStamp = captured?.second
        // Queue-cancel recheck handed to the transport: consent (live owner
        // store, fail-closed) must still hold, the call must still be ringing
        // and its gate current when the GET fires. The executor fetch rechecks
        // generation + consent + ringing + deadline immediately before the GET;
        // end/remove callbacks alone are never sufficient.
        val buffered = java.util.Collections.synchronizedList(mutableListOf<Pair<String, ScamCallCheckLookup>>())
        val flushed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun processNow(cid: String, lk: ScamCallCheckLookup) {
            // ENGINE RACE FIX dispatch reads the CURRENT gate facts (an
            // in-place share refinement upgraded identity/consent in the
            // meantime) so the shared single result carries the refined
            // gate and still passes the full binding revalidation.
            val facts = gateFactsAt(cid)
            val shown = lk.copy(
                resolvedLineKey = facts?.identity ?: lineKey,
                callerIdentityClass = facts?.callerClass ?: caller.identity?.let { it.javaClass.simpleName },
                consentLine = facts?.consentLine ?: consentLine,
                consentGeneration = facts?.consentGen ?: consentGeneration,
            )
            // ES-PEI23 ENGINE RACE FIX presentation gate at dispatch: the
            // chip render moves forward only while the gate is still this
            // call instance's - token-current AND call-active (ringing) AND
            // not-ended (the gate still stands, checked atomically under
            // one lock) at this render moment. A late response after the
            // end (or a stale reused-id result) is dropped here with zero
            // presentation frames; log category only, no numbers.
            val carry = org.evensteven.phone.model.ScamCallCheckCarry(
                lifetimeToken = shown.lifetimeToken,
                generation = shown.lookupGeneration,
                resolvedLineKey = shown.resolvedLineKey,
                callerIdentity = shown.callerIdentityClass,
                consentGeneration = shown.consentGeneration,
                consentLine = shown.consentLine,
                digits = shown.requestedDigits,
            )
            if (!verifyCarry(cid, carry)) {
                logPresentationDropped()
                return
            }
            listener.onLookupResult(cid, shown)
        }
        val carryWrapper = object : ScamCallCheckListener {
            override fun onLookupResult(cid: String, lk: ScamCallCheckLookup) {
                // ENGINE RACE FIX: deliveries that arrive synchronously inside
                // startLookup (before the post-start stamp) are buffered and
                // re-gated once the stamp stands; later arrivals gate inline.
                if (flushed.get()) processNow(cid, lk) else buffered.add(cid to lk)
            }
            override fun onLookupUnavailable(cid: String) = listener.onLookupUnavailable(cid)
        }
        // ENGINE RACE FIX atomicity rework: the gate reference and its FULL stamp
        // (token + content generation + content fields) are captured BEFORE
        // engine startLookup - an end, a reused id or a same-object same-token
        // in-place refinement between capture and the engine write can never
        // pass the resume compare, and the post-start stamp CASes on the stamp
        // instead of blind-restoring.
        // ENGINE RACE FIX pending-overwrite ownership: a stale start that pauses
        // between the preGate capture and the engine write must abort BEFORE the
        // write when another call instance owns the id now (foreign gate, foreign
        // token, or a refined stamp) - the owner check is re-evaluated atomically
        // with the pending write inside startLookup.
        val stillOursBeforeStart: () -> Boolean = {
            synchronized(lock) {
                val g = startedCalls[callId]
                g != null && g === preGate && preStamp != null && stampMatches(g, preStamp)
            }
        }
        testPauseBeforeStartLookup?.invoke()
        if (!stillOursBeforeStart()) return
        val generation = engine().startLookup(
            callId, digits, carryWrapper,
            recheck = {
                // The contacts first: reading them can take a moment, and everything
                // after it must still hold when they have answered.
                localListStill(currentIdentity(caller, resolveIdentity)) && consentStill(resolvedConsentLine(callId) ?: consentLine) && gateStillCurrent(callId, stillRinging) && gateStampCurrent(callId, preStamp)
            },
            token = token,
            ownerNow = stillOursBeforeStart,
        )
        synchronized(lock) {
            val gate = startedCalls[callId]
            // post-stamp CAS: forward only while the gate still carries exactly
            // the captured stamp - a same-object same-token refinement in the
            // window never gets blind-restored by this stale writer.
            if (generation >= 0L && gate != null && preGate != null && preStamp != null &&
                gate === preGate && stampMatches(gate, preStamp)
            ) {
                gate.generation = generation
                gate.ringing = true
                // token never re-stamped here: it was published before
                // startLookup, and a reused id's new gate must keep its own.
                gate.callerClass = caller.identity?.let { it.javaClass.simpleName }
                gate.consentGen = consentGeneration
                gate.digits = digits
            }
        }
        // ENGINE RACE FIX flush: deliveries buffered before the post-start stamp
        // stood are re-gated now that generation/ringing are stamped.
        flushed.set(true)
        for (pair in buffered.toList()) processNow(pair.first, pair.second)
        buffered.clear()
    }

    /**
     * Consent re-read immediately before the GET: revoked => zero transmission.
     * The live owner store decides; unreadable, error or null consent fails
     * closed with ZERO transmission - the start-time snapshot never falls back
     * anywhere in this chain (even when the owner store throws).
     */
    private fun consentStill(consentLine: String?): Boolean {
        val live: ScreeningConfig? = try {
            val read = ownerStore ?: { EvenStevenApp.instance.settingsRepository.current.screeningConfig }
            read()
        } catch (t: Throwable) {
            null
        }
        if (live == null) return false
        return ScamCallCheckLineConsent.forLine(consentLine, live) == LineLookupConsent.ENABLED
    }

    private fun gateStillCurrent(callId: String, stillRinging: (() -> Boolean)?): Boolean = synchronized(lock) {
        val gate = startedCalls[callId]
        gate != null && gate.started && gate.ringing && (stillRinging ?: { true })()
    }

    /**
     * ENGINE RACE FIX stamp identity, not id presence: the fetch recheck verifies
     * the standing gate still carries exactly this start's captured stamp
     * (token + content generation + content fields, generation excluded - it is
     * stamped in flight) - a reused id owned by another call instance, or a
     * same-object same-token refinement superseding this capture, cancels with
     * zero transmission even when a same-id gate stands.
     */
    private fun gateStampCurrent(callId: String, stamp: GateStamp?): Boolean = synchronized(lock) {
        val gate = startedCalls[callId]
        gate != null && stamp != null && stampMatches(gate, stamp, includeGeneration = false) && gate.started && gate.ringing
    }

    private data class GateFacts(val identity: String?, val callerClass: String?, val consentLine: String?, val consentGen: Long)

    private fun gateFactsAt(callId: String): GateFacts? = synchronized(lock) {
        startedCalls[callId]?.let { g -> GateFacts(g.identity, g.callerClass, g.consentLine, g.consentGen) }
    }

    /**
     * The contacts answer an online lookup needs. The call already rings and
     * nothing waits for this, so it may take longer than the 500 ms of call
     * screening: right after a cold start the contacts provider is slower than
     * that. No answer in time stays an error, and nothing is sent then.
     */
    internal fun contactsBeforeLookup(stage: String, limitMs: Long, resolve: () -> CallerIdentity): CallerIdentity {
        val from = System.nanoTime()
        val identity = LookupBudget(limitMs).within(CallerIdentity.LookupError, resolve)
        val ms = (System.nanoTime() - from) / 1_000_000
        // Category and time only: never a number or a name.
        val outcome = if (identity == CallerIdentity.LookupError) "not_sent_contacts_not_checked" else identity.javaClass.simpleName
        try { Log.i("ScamCallCheck", "contacts stage=$stage result=$outcome ms=$ms") } catch (t: Throwable) { }
        return identity
    }

    internal const val CONTACTS_FIRST_MS = 5_000L

    /** Must leave room for the answer within the engine's own 3 s limit, which includes this check. */
    internal const val CONTACTS_BEFORE_SEND_MS = 2_000L

    /**
     * [caller] with the contacts as they are now, so that somebody saved while the
     * lookup was queued is not sent. Runs on the transport's thread, never where
     * the call rings. No answer within the time limit counts as an error, and
     * [ScamCallCheckNumbers.skip] sends nothing then.
     */
    private fun currentIdentity(
        caller: ScamCallCheckCaller,
        resolveIdentity: ((String) -> CallerIdentity)?,
    ): ScamCallCheckCaller {
        val number = caller.number
        if (resolveIdentity == null || number == null) return caller
        return caller.copy(
            identity = contactsBeforeLookup("before_send", CONTACTS_BEFORE_SEND_MS) { resolveIdentity(number) },
        )
    }

    /**
     * Local rules recheck immediately before the GET: the CURRENT allow and
     * deny lists decide, not the start snapshot - a number allowed or blocked
     * while the lookup was queued is not sent. In-memory read only,
     * never awaited at ring/publish time; unreadable store fails closed with
     * zero GET.
     */
    private fun localListStill(caller: ScamCallCheckCaller): Boolean {
        val live = runCatching {
            val read = ownerStore ?: { EvenStevenApp.instance.settingsRepository.current.screeningConfig }
            read()
        }.getOrNull() ?: return false
        return ScamCallCheckNumbers.skip(caller, live) == null
    }

    /** The gate's resolved lineKey consent binding (refinement upgrades it in place). */
    private fun resolvedConsentLine(callId: String): String? = synchronized(lock) {
        startedCalls[callId]?.consentLine
    }

    /**
     * ES-PEI23 stale-display revalidation: every carried lifetime fact of a
     * queued result must still match this call instance's current gate and live
     * consent, else the result is stale and must display nothing.
     */
    internal fun verifyCarry(callId: String, carry: org.evensteven.phone.model.ScamCallCheckCarry): Boolean = synchronized(lock) {
        val gate = startedCalls[callId] ?: return false
        if (gate.token != carry.lifetimeToken) return false
        if (gate.generation != carry.generation) return false
        if (gate.identity != carry.resolvedLineKey) return false
        if (gate.consentLine != carry.consentLine) return false
        if (gate.callerClass != carry.callerIdentity) return false
        if (gate.consentGen != carry.consentGeneration) return false
        if (!gate.ringing) return false
        true
    } && consentStill(carry.consentLine)

    /**
     * ES-PEI23 REVOCATION-FOLD re-apply recheck: a stored verdict resurfaces on
     * a snapshot rebuild only while it still binds this call instance live with
     * the FULL stale-display carry criteria - every lifetime fact [verifyCarry]
     * revalidates (lifetime token, generation, resolved line, consent line,
     * caller identity class, consent generation, ringing) plus live consent
     * fail-closed, plus the digits binding (the lookup's canonical digits must
     * still be the gate's and still canonicalize from the current caller) and
     * the published leg's line binding. No subset: an A->B->A digits refinement
     * under the same token and line bumps the gate's consent generation and
     * caller class facts, so the old A carry fails the full binding and never
     * resurfaces after the rebuild; unchanged duplicate snapshots keep exactly
     * one display (no over-discard).
     */
    internal fun reapplyVerdictStill(
        callId: String,
        carry: org.evensteven.phone.model.ScamCallCheckCarry,
        currentLineKey: String?,
        currentRawNumber: String?,
    ): Boolean {
        if (!verifyCarry(callId, carry)) return false
        synchronized(lock) {
            val gate = startedCalls[callId] ?: return false
            if (gate.identity != currentLineKey) return false
            val carryDigits = carry.digits ?: return false
            if (carryDigits != gate.digits) return false
            val nowDigits = ScamCallCheckNumbers.lookupDigits(
                currentRawNumber, gate.homeCountry
            )
            if (carryDigits != nowDigits) return false
            return true
        }
    }

    /** Test accessor: gate per callId (internal pin support). */
    internal fun startedIdentities(callId: String): Set<String> =
        startedCalls[callId]?.identity?.let { setOf(it) } ?: emptySet()

    /**
     * The call ended/answered: its gate and pending lookup expire with the call.
     * [token] is the ending call instance's per-call capture token.
     *
     * Compare-before-remove (ENGINE RACE FIX facade layer): the remove goes
     * forward ONLY when the stored gate token equals the caller token - a stale
     * endCall input (old call's token after the id was reused by a new call with
     * its own token) is a counted no-op: it never touches the current entry and
     * never forwards the stale token to the engine removal.
     */
    fun endCall(callId: String, token: Long = 0L) {
        // ONE critical compare-and-remove: owner check and remove share one
        // critical section with no release between check and remove - a delayed
        // cleanup can never pass the check and then erase a successor's new gate.
        var stale = false
        synchronized(lock) {
            val owner = startedCalls[callId]
            stale = owner != null && owner.token != token
            if (!stale) synchronized(lock) { startedCalls.remove(callId) }
        }
        if (stale) return
        engineInit?.endCall(callId, token)
    }

    /**
     * Cancels this call's queued lookup for [callId], fenced by the gate's
     * owner token. Compare-before-remove: forward only when the stored gate
     * token equals the caller token; a stale cancel input is a counted no-op -
     * never touches the current entry, never forwards the stale token to the
     * engine removal.
     */
    private fun cancelQueued(callId: String, token: Long) {
        // ONE critical compare-and-remove (same as endCall): no release between
        // owner check and remove; a stale cancel input is a counted no-op that
        // never touches the current entry and never forwards a stale token.
        var stale = false
        var ownerToken = token
        synchronized(lock) {
            val owner = startedCalls[callId]
            stale = owner != null && owner.token != token
            if (!stale) {
                synchronized(lock) { startedCalls.remove(callId) }
                ownerToken = owner?.token ?: token
            }
        }
        if (stale) return
        engineInit?.endCall(callId, ownerToken)
    }

    /** Pure mapping from the screening boundary's IncomingCall to the lookup caller. */
    fun callerOf(call: IncomingCall, sipAddress: String? = null): ScamCallCheckCaller =
        ScamCallCheckCaller(
            number = call.number,
            presentation = call.presentation,
            identity = call.identity,
            homeCountry = call.homeCountry,
            afterEmergencyCall = call.afterEmergencyCall,
            sipAddress = sipAddress,
            spamLists = call.spamLists,
        )

    /** Presentation-gate drop evidence: category only, no numbers ever. */
    private fun logPresentationDropped() {
        try { Log.i("ScamCallCheck", "presentation_dropped_not_current_or_ended") } catch (t: Throwable) { }
    }
}
