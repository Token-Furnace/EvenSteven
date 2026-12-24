package org.evensteven.phone.scamcheck

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 REVOCATION-FOLD re-apply wiring pins (JVM source): both managers
 * recheck the stored verdict on every snapshot rebuild re-apply before it
 * resurfaces (live consent, token, line, digits binding) and drop the verdict
 * for the call instance when the recheck fails - revoked/unclear consent, a
 * superseding re-arm or a refined line/digits resurfaces NOTHING, the display
 * state clears, a re-enabled line never re-shows it, and a new call still
 * lookups and displays once on its own.
 */
class ScamCallCheckReapplyFoldWiringTest {

    private fun src(rel: String): String = listOf(
        File("src/main/java/$rel"),
        File("app/src/main/java/$rel"),
        File("../screening-core/src/main/kotlin/$rel"),
        File("screening-core/src/main/kotlin/$rel"),
        File("../core-model/src/main/kotlin/$rel"),
        File("core-model/src/main/kotlin/$rel")
    ).first { it.exists() }.readText()

    @Test
    fun facadeReapplyRecheckBindsConsentTokenLineDigits() {
        val facade = src("org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        assertTrue(facade.contains("fun reapplyVerdictStill"))
        assertTrue(facade.contains("consentStill(carry.consentLine)"))
        assertTrue(facade.contains("gate.token != carry.lifetimeToken"))
        assertTrue(facade.contains("gate.identity != carry.resolvedLineKey"))
        assertTrue(facade.contains("gate.consentLine != carry.consentLine"))
        assertTrue(facade.contains("carryDigits != gate.digits"))
        assertTrue(facade.contains("ScamCallCheckNumbers.lookupDigits"))
    }

    @Test
    fun carryDigitsRidesEvenStevenAppDelivery() {
        val app = src("org/evensteven/phone/EvenStevenApp.kt")
        assertTrue(app.contains("digits = lookup.requestedDigits"))
        val parse = src("org/evensteven/phone/screening/scamcallcheck/ScamCallCheckParse.kt")
        assertTrue(parse.contains("requestedDigits = requestedDigits"))
    }

    @Test
    fun cellularReapplyRecheckBeforeResurfaceDropsStale() {
        val m = src("org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(m.contains("scamReapplyStill(call, id)"))
        assertTrue(m.contains("scamCarries[callId] = carry"))
        assertTrue(m.contains("scamCarries.remove(callKey)"))
        val reapply = m.substringAfter("private fun scamReapplyStill")
        assertTrue(reapply.contains("reapplyVerdictStill("))
        assertTrue(reapply.contains("scamVerdicts.remove(id)"))
        assertTrue(reapply.contains("scamCarries.remove(id)"))
    }

    @Test
    fun sipReapplyRecheckWiredIntoPublishedLeg() {
        val coord = src("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue(coord.contains("sipScamCarries[callId] = carry"))
        assertTrue(coord.contains("sipScamCarries.remove(callKey)"))
        assertTrue(coord.contains("sipCall?.let(::sipScamVerdictLive)"))
        val live = coord.substringAfter("private fun sipScamVerdictLive")
        assertTrue(live.contains("reapplyVerdictStill("))
        assertTrue(live.contains("sipScamCarries.remove(info.callId)"))
        assertTrue(live.contains("showIncomingCallNotification(appContext, cleared)"))
    }
}
