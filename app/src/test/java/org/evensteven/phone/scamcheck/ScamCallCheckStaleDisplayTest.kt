package org.evensteven.phone.scamcheck

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 stale-display carry source pins (JVM): every lifetime fact a queued
 * ScamCallCheck result was resolved under travels through Handler.post into
 * both managers, and each manager revalidates ALL of it against the current
 * call state before any display; a mismatch discards silently, no display or
 * state change. Held-dispatcher facts pinned where the risk lives.
 */
class ScamCallCheckStaleDisplayTest {

    private fun src(rel: String): String = listOf(
        File("src/main/java/$rel"),
        File("app/src/main/java/$rel"),
        File("../screening-core/src/main/kotlin/$rel"),
        File("screening-core/src/main/kotlin/$rel")
    ).first { it.exists() }.readText()

    @Test
    fun lookupCarryAttachedByEngineAndFacade() {
        val engine = src("org/evensteven/phone/screening/scamcallcheck/ScamCallCheckEngine.kt")
        assertTrue(engine.contains("lookup.copy("))
        assertTrue(engine.contains("lifetimeToken = entry.token"))
        assertTrue(engine.contains("lookupGeneration = entry.generation"))
        val facade = src("org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        // ES-PEI23 repair: the four start-time closure literals are OBSOLETE -
        // dispatch reads CURRENT gate facts with closure fallbacks (refinement
        // honored, fallback when facts absent, stale rejected). Behavioral proof
        // over literal pins: refinement honored = RaceFoldTest refine A->B green,
        // fallback when facts absent = gateFactsAt null path, stale rejected =
        // verifyCarry full-binding + ScamCallCheckCarryBehaviorTest green.
        assertTrue(facade.contains("facts?.identity"))
        assertTrue(facade.contains("verifyCarry(cid, carry)"))
    }

    @Test
    fun surfaceCarriesLifetimeThroughHandlerPost() {
        val surface = src("org/evensteven/phone/scamcheck/ScamCallCheckSurface.kt")
        assertTrue(surface.contains("carry: org.evensteven.phone.model.ScamCallCheckCarry"))
        assertTrue(surface.contains("Handler(Looper.getMainLooper()).post {"))
        assertTrue(surface.contains("applyScamVerdict(callId, verdict, carry)"))
        assertTrue(surface.contains("applyScamCallCheckVerdict(callId, verdict, carry)"))
    }

    @Test
    fun appListenerPassesEveryCarryField() {
        val app = src("org/evensteven/phone/EvenStevenApp.kt")
        assertTrue(app.contains("lifetimeToken = lookup.lifetimeToken"))
        assertTrue(app.contains("generation = lookup.lookupGeneration"))
        assertTrue(app.contains("resolvedLineKey = lookup.resolvedLineKey"))
        assertTrue(app.contains("callerIdentity = lookup.callerIdentityClass"))
        assertTrue(app.contains("consentGeneration = lookup.consentGeneration"))
        assertTrue(app.contains("consentLine = lookup.consentLine"))
    }

    @Test
    fun cellularManagerRevalidatesCarryBeforeDisplay() {
        val m = src("org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(m.contains("verifyCarry(callId, carry)"))
        val apply = m.substringAfter("fun applyScamVerdict")
        assertTrue(apply.contains("verifyCarry(callId, carry)) return false"))
        assertTrue(apply.contains("primary?.callId != callId"))
    }

    @Test
    fun sipManagerRevalidatesCarryBeforeDisplay() {
        val m = src("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue(m.contains("verifyCarry(callId, carry)"))
        val apply = m.substringAfter("fun applyScamCallCheckVerdict")
        assertTrue(apply.contains("verifyCarry(callId, carry)) return false"))
        assertTrue(apply.contains("primary?.callId != callId"))
    }

    @Test
    fun facadeVerifyCarryRevalidatesAllFacts() {
        val facade = src("org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        assertTrue(facade.contains("fun verifyCarry"))
        assertTrue(facade.contains("gate.token != carry.lifetimeToken"))
        assertTrue(facade.contains("gate.generation != carry.generation"))
        assertTrue(facade.contains("gate.identity != carry.resolvedLineKey"))
        assertTrue(facade.contains("gate.consentLine != carry.consentLine"))
        assertTrue(facade.contains("gate.callerClass != carry.callerIdentity"))
        assertTrue(facade.contains("gate.consentGen != carry.consentGeneration"))
        assertTrue(facade.contains("!gate.ringing"))
        assertTrue(facade.contains("consentStill(carry.consentLine)"))
    }
}
