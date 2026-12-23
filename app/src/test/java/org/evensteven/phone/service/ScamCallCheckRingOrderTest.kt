package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 RING-FOLD ring-regression pins (ed55 wt-base fold): the SIP incoming
 * path must never wait on budget/identity before publish/FGS/glyph, the lookup
 * starts only after the active leg is published, consent gates FIRST so a
 * lookup OFF/unknown/unreadable call builds no LookupBudget and resolves no
 * identityOf (zero pre-ring wait), and the fetch-time gate requires the
 * published leg identity match (leg == null pre-publish opens nothing).
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime (precedent: CrossTransportCoordinatorOrderingTest); the
 * queued-cancel pins themselves stay covered by ScamCallCheckRepairTest.
 */
class ScamCallCheckRingOrderTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    /** handleIncomingSip: from the screening call to the silenced/refuse returns and the publish. */
    private fun incomingSip(): String =
        source.substringAfter("override fun onIncomingCall(").substringBefore("private fun leaveQuietSipCall(")

    @Test
    fun lookupStartsOnlyAfterPublishFgsGlyph() {
        val sip = incomingSip()
        assertBefore(sip, "_sipActiveCall.value = callInfo", "ScamCallCheckLookups.start(", "publish before lookup start")
        assertBefore(sip, "SipForegroundService.start(appContext)", "ScamCallCheckLookups.start(", "FGS before lookup start")
        assertBefore(sip, "glyphManager.startIncomingRing", "ScamCallCheckLookups.start(", "glyph before lookup start")
        // caption preload, incoming UI and the Telecom report all precede the lookup start
        assertBefore(sip, "prepareCaptionPipeline(callKey)", "ScamCallCheckLookups.start(", "caption preload before lookup start")
        assertBefore(sip, "showSipIncomingCallUi(callKey)", "ScamCallCheckLookups.start(", "incoming UI before lookup start")
        assertBefore(sip, "reportIncomingSipCall(callKey", "ScamCallCheckLookups.start(", "telecom report before lookup start")
    }

    @Test
    fun noLookupWorkBetweenScreeningAndPublish() {
        val sip = incomingSip()
        val prePublish = sip.substringBefore("_sipActiveCall.value = callInfo")
        assertFalse(
            "no lookup start may precede publish",
            prePublish.contains("ScamCallCheckLookups.start(")
        )
        assertFalse(
            "no caller budget may precede publish in the incoming path",
            prePublish.contains("LookupBudget()")
        )
        assertFalse(
            "no contact identity resolution may precede publish",
            prePublish.contains("screeningIdentity(")
        )
    }

    @Test
    fun consentGateFirstBeforeBudgetAndIdentity() {
        val fold = source.substringAfter("ES-PEI23 RING-FOLD").substringBefore("private fun leaveQuietSipCall(")
        assertBefore(fold, "ScamCallCheckLineConsent.forLine(", "LookupBudget()", "consent gate before caller budget")
        assertBefore(fold, "ScamCallCheckLineConsent.forLine(", "screeningIdentity(", "consent gate before identityOf")
        assertBefore(fold, "LineLookupConsent.ENABLED", "ScamCallCheckLookups.start(", "consent verdict before lookup start")
    }

    @Test
    fun offUnknownUnreadableBranchZeroWait() {
        val fold = source.substringAfter("ES-PEI23 RING-FOLD").substringBefore("private fun leaveQuietSipCall(")
        val offBranch = fold.substringAfter("} else {").substringBefore("ScamCallCheckLookups.start(")
        assertTrue("off branch present", offBranch.isNotBlank())
        assertFalse("off branch must build no LookupBudget", offBranch.contains("LookupBudget()"))
        assertFalse("off branch must resolve no identityOf", offBranch.contains("screeningIdentity("))
        assertFalse("off branch must not touch contacts identity capture", offBranch.contains("CallerIdentity.Saved"))
    }

    @Test
    fun consentedBranchCapturesIdentityAtStart() {
        val fold = source.substringAfter("ES-PEI23 RING-FOLD").substringBefore("private fun leaveQuietSipCall(")
        val onBranch = fold.substringAfter("if (sccConsented) {").substringBefore("} else {")
        assertTrue("consented branch resolves the caller identity at start", onBranch.contains("screeningIdentity(appContext, it)"))
        assertTrue("consented branch keeps the bounded caller budget", onBranch.contains("LookupBudget()"))
        assertTrue("consented branch keeps exactly-once single gate site", fold.contains("ScamCallCheckLookups.start("))
    }

    @Test
    fun fetchTimeGateRequiresPublishedLegIdentityMatch() {
        val fold = source.substringAfter("ES-PEI23 RING-FOLD").substringBefore("private fun leaveQuietSipCall(")
        val gate = fold.substringAfter("stillRinging = {").substringBefore("},")
        assertTrue("gate must require the published leg", gate.contains("leg != null && leg.isIncoming"))
        assertTrue("gate must require the ringing phase", gate.contains("leg.phase == CallPhase.INCOMING"))
        assertTrue("gate must scope to the published leg identity", gate.contains("it.callId == callKey"))
        assertFalse("pre-publish leg == null must not open the transmission path", gate.contains("leg == null ||"))
        assertFalse("unattributable legs must not pass", gate.contains("leg == null || (leg.isIncoming"))
    }

    @Test
    fun queuedCancelPinsIntactAtFetch() {
        val lookups = listOf(
            File("src/main/java/org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt"),
            File("app/src/main/java/org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        ).first { it.exists() }.readText()
        assertTrue("fetch rechecks generation+consent+ringing before the GET", lookups.contains("consentStill(resolvedConsentLine(callId) ?: consentLine) && gateStillCurrent(callId, stillRinging)"))
        assertTrue("gate still requires started+ringing", lookups.contains("gate != null && gate.started && gate.ringing"))
        val engine = listOf(
            File("../screening-core/src/main/kotlin/org/evensteven/phone/screening/scamcallcheck/ScamCallCheckEngine.kt"),
            File("screening-core/src/main/kotlin/org/evensteven/phone/screening/scamcallcheck/ScamCallCheckEngine.kt"),
            File("src/main/kotlin/org/evensteven/phone/screening/scamcallcheck/ScamCallCheckEngine.kt")
        ).first { it.exists() }.readText()
        assertTrue("engine rechecks before the GET", engine.contains("recheck() && pending[callId]?.generation == generation && clockMs() < deadline"))
    }
}
