package org.evensteven.phone.scamcallcheck

import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.screening.IncomingCall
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
    )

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

    /**
     * ES-PEI23 obs3 privacy recheck seam (kept for existing harness use; the
     * deny real-check always runs before it, so a true result never bypasses
     * the deny production check).
     */
    internal var localListStillSeam: (() -> Boolean)? = null

    /**
     * ES-PEI23 obs3 real-store seam: points the fetch-time decision at a real
     * SpamListStore instance (test source only) so contention/lifecycle tests
     * exercise the actual store; production leaves it null and reads the app store.
     */
    internal var localListStillStore: (() -> org.evensteven.phone.spamlist.SpamListStore?)? = null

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

    fun start(
        callId: String,
        caller: ScamCallCheckCaller,
        screeningConfig: ScreeningConfig? = null,
        lineKey: String? = null,
        stillRinging: (() -> Boolean)? = null,
        token: Long = 0L,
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
            synchronized(lock) {
                startedCalls.remove(callId)
            }
            engineInit?.endCall(callId)
            return
        }
        val consentLine = lineKey
        val callerClass = caller.identity?.let { it.javaClass.simpleName }
        val skip = ScamCallCheckNumbers.skip(caller, screeningConfig)
        if (skip != null) {
            // The caller became protected (e.g. unsaved -> saved recheck): any
            // lookup already queued for this callId is cancelled - zero
            // transmission, zero display - while the response Handler is held.
            synchronized(lock) {
                startedCalls.remove(callId)
            }
            engineInit?.endCall(callId)
            return
        }
        val digits = ScamCallCheckNumbers.lookupDigits(caller.number, caller.homeCountry)
        if (digits == null) {
            synchronized(lock) {
                startedCalls.remove(callId)
            }
            engineInit?.endCall(callId)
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
        synchronized(lock) {
            val gate = startedCalls[callId]
            if (gate != null) {
                // identity refinement mid-call upgrades the gate in place and
                // still shares the single result - never a second GET.
                gate.identity = lineKey
                gate.consentLine = lineKey
                gate.callerClass = caller.identity?.let { it.javaClass.simpleName }
                gate.consentGen = consentGeneration
                gate.digits = digits
                gate.homeCountry = caller.homeCountry
                if (gate.started) return
                gate.started = true
            } else {
                startedCalls[callId] = CallGate(started = true, identity = lineKey).also {
                    it.consentLine = lineKey
                    it.callerClass = caller.identity?.let { c -> c.javaClass.simpleName }
                    it.consentGen = consentGeneration
                    it.digits = digits
                    it.homeCountry = caller.homeCountry
                }
            }
        }
        // Queue-cancel recheck handed to the transport: consent (live owner
        // store, fail-closed) must still hold, the call must still be ringing
        // and its gate current when the GET fires. The executor fetch rechecks
        // generation + consent + ringing + deadline immediately before the GET;
        // end/remove callbacks alone are never sufficient.
        val carryWrapper = object : ScamCallCheckListener {
            override fun onLookupResult(cid: String, lk: ScamCallCheckLookup) {
                listener.onLookupResult(
                    cid,
                    lk.copy(
                        resolvedLineKey = lineKey,
                        callerIdentityClass = caller.identity?.let { it.javaClass.simpleName },
                        consentLine = consentLine,
                        consentGeneration = consentGeneration,
                    ),
                )
            }
            override fun onLookupUnavailable(cid: String) = listener.onLookupUnavailable(cid)
        }
        val generation = engine().startLookup(
            callId, digits, carryWrapper,
            recheck = {
                val localOk = localListStill(caller)
                localOk && consentStill(resolvedConsentLine(callId) ?: consentLine) && gateStillCurrent(callId, stillRinging)
            },
            token = token,
        )
        val preGate = synchronized(lock) { startedCalls[callId] }
        synchronized(lock) {
            val gate = startedCalls[callId]
            if (gate != null && preGate != null && gate === preGate) {
                gate.generation = generation
                gate.ringing = true
                gate.token = token
                gate.callerClass = caller.identity?.let { it.javaClass.simpleName }
                gate.consentGen = consentGeneration
                gate.digits = digits
            }
        }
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
     * ES-PEI23 obs3 privacy recheck immediately before the GET: the CURRENT
     * local deny-list state and the live spam-list store decide, not the
     * start snapshot - a number blocked or listed while the lookup was queued
     * cancels with zero transmission, and a list store that is not ready
     * (cold load still pending) fails closed with zero GET until it is ready
     * and known. In-memory reads only, never awaited at ring/publish time.
     */
    private fun localListStill(caller: ScamCallCheckCaller): Boolean {
        // Deny list: real-check always, live owner store, fail-closed; a seam
        // result never bypasses it.
        val live = runCatching {
            val read = ownerStore ?: { EvenStevenApp.instance.settingsRepository.current.screeningConfig }
            read()
        }.getOrNull() ?: return false
        if (ScamCallCheckNumbers.locallyBlocked(caller, live)) return false
        // Spam-list store readiness/hits: existing Boolean seam (deny already
        // rechecked above; it never bypasses the deny production check), else
        // an explicitly supplied store is authoritative and consulted regardless
        // of app-instance presence; with no supplied store the live app store
        // decides and a missing app context fails closed without claiming a
        // store was consulted.
        val seam = localListStillSeam
        if (seam != null) return runCatching { seam() }.getOrDefault(false)
        val supplied = localListStillStore?.invoke()
        val app = runCatching { EvenStevenApp.instance }.getOrNull()
        val store = supplied ?: app?.spamLists ?: return false
        val code = caller.homeCountry?.let(org.evensteven.phone.screening.CallerCountry::callingCode)
        val hits = try {
            // ES-PEI23 obs3 reload: READY and this generation's hits read together
            // under one lock - null (not READY / loading / degraded) fails closed
            // zero GET even if an older load once completed.
            store.lookupHits(caller.number, code)
        } catch (t: Throwable) {
            return false // lookup decision failure fails closed zero GET
        }
        if (hits == null || hits.isNotEmpty()) return false
        return true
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

    /** The call ended/answered: its gate and pending lookup expire with the call. */
    fun endCall(callId: String) {
        synchronized(lock) { startedCalls.remove(callId) }
        engineInit?.endCall(callId)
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
}
