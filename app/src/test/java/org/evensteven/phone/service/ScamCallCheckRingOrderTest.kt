package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 SIP-REPAIR ring-regression pins (race db1f35ef97 wt-base fold, SIP
 * side): the SIP incoming callback must publish/FGS/glyph first and then only
 * capture the identity inputs, enqueue the deferred ScamCallCheck capture and
 * return immediately - LookupBudget.within / result.get stay OFF the Linphone
 * callback thread, the capture future is never joined on the callback/UI thread,
 * the continuation gate discards ended/revoked/superseded/mismatched captures
 * before any start (0 GET, no stale verdict), and the fetch-time gate re-resolves
 * the CURRENT line+digits live before the GET.
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime (precedent: CrossTransportCoordinatorOrderingTest); the
 * queued-cancel pins themselves stay covered by ScamCallCheckRepairTest and the
 * measured callback-return proof by ScamCallCheckSipRepairTimingTest.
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

    /** The SIP-REPAIR region of the callback: consent gate, captured inputs, the arm call. */
    private fun fold(): String =
        source.substringAfter("ES-PEI23 SIP-REPAIR").substringBefore("private fun leaveQuietSipCall(")

    /** The deferred arm itself (top-level production function the callback enqueues through). */
    private fun arm(): String = source.substringAfter("fun armSipScamCheckLookup(")

    @Test
    fun lookupStartsOnlyAfterPublishFgsGlyph() {
        val sip = incomingSip()
        assertBefore(sip, "_sipActiveCall.value = callInfo", "armSipScamCheckLookup(", "publish before lookup arm")
        assertBefore(sip, "SipForegroundService.start(appContext)", "armSipScamCheckLookup(", "FGS before lookup arm")
        assertBefore(sip, "glyphManager.startIncomingRing", "armSipScamCheckLookup(", "glyph before lookup arm")
        // caption preload, incoming UI and the Telecom report all precede the arm
        assertBefore(sip, "prepareCaptionPipeline(callKey)", "armSipScamCheckLookup(", "caption preload before lookup arm")
        assertBefore(sip, "showSipIncomingCallUi(callKey)", "armSipScamCheckLookup(", "incoming UI before lookup arm")
        assertBefore(sip, "reportIncomingSipCall(callKey", "armSipScamCheckLookup(", "telecom report before lookup arm")
    }

    @Test
    fun noLookupWorkBetweenScreeningAndPublish() {
        val sip = incomingSip()
        val prePublish = sip.substringBefore("_sipActiveCall.value = callInfo")
        assertFalse(
            "no lookup arm may precede publish",
            prePublish.contains("armSipScamCheckLookup(")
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
        val f = fold()
        assertBefore(f, "ScamCallCheckLineConsent.forLine(", "armSipScamCheckLookup(", "consent gate before the arm")
        assertBefore(f, "LineLookupConsent.ENABLED", "armSipScamCheckLookup(", "consent verdict before the arm")
        val a = arm()
        assertBefore(a, "consentNow() == LineLookupConsent.ENABLED", "ScamCallCheckLookups.start(", "continuation consent recheck before lookup start")
        assertBefore(a, "LookupBudget()", "ScamCallCheckLookups.start(", "budget capture before lookup start")
    }

    @Test
    fun offUnknownUnreadableBranchZeroWait() {
        val a = arm()
        val offBranch = a.substringAfter("} else {").substringBefore("ScamCallCheckLookups.start(")
        assertTrue("off branch present", offBranch.isNotBlank())
        assertFalse("off branch must build no LookupBudget", offBranch.contains("LookupBudget()"))
        assertFalse("off branch must resolve no identityOf", offBranch.contains("resolveIdentity("))
        assertFalse("off branch must not touch contacts identity capture", offBranch.contains("CallerIdentity.Saved"))
    }

    @Test
    fun consentedBranchCapturesIdentityOffCallbackThread() {
        val sip = incomingSip()
        val f = fold()
        assertTrue("callback passes the real contacts identity resolver to the arm", f.contains("resolveIdentity = { screeningIdentity(appContext, it) }"))
        assertTrue("callback captures the identity inputs before the arm", f.contains("capturedDigits = SipCaller.phoneNumber(number)"))
        val a = arm()
        val onBranch = a.substringAfter("if (sccConsented) {").substringBefore("} else {")
        assertTrue("consented branch resolves the caller identity inside the deferred capture", onBranch.contains("resolveIdentity(it)"))
        assertTrue("consented branch keeps the bounded caller budget", onBranch.contains("LookupBudget()"))
        assertTrue("capture is enqueued off the callback thread", onBranch.contains("CompletableFuture.supplyAsync"))
        assertTrue("capture runs on the capture executor", onBranch.contains("executor,"))
        assertFalse("the capture future is never joined on the callback/UI thread", a.contains("future.get()"))
        assertFalse("no blocking join on the arm path", a.contains(".join("))
    }

    @Test
    fun callbackCapturesInputsEnqueuesReturnsImmediately() {
        val f = fold()
        assertBefore(f, "LineLookupConsent.ENABLED", "armSipScamCheckLookup(", "consent verdict before arm")
        val call = f.substringAfter("armSipScamCheckLookup(").substringBefore("\n        )")
        assertTrue("captured line inside the arm call", call.contains("capturedLine = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null"))
        assertTrue("captured digits inside the arm call", call.contains("capturedDigits = SipCaller.phoneNumber(number)"))
        assertTrue("captured home country inside the arm call", call.contains("capturedHome"))
        assertTrue("captured after-emergency inside the arm call", call.contains("capturedAfterEmergency"))
        assertTrue("real contacts identity resolver handed to the arm", call.contains("resolveIdentity = { screeningIdentity(appContext, it) }"))
        val afterArm = f.substringAfter("armSipScamCheckLookup(")
        assertFalse("callback returns immediately after the enqueue: no join after the arm", afterArm.contains(".get("))
        assertFalse("callback returns immediately after the enqueue: no future join after the arm", afterArm.contains("future.get()"))
    }

    @Test
    fun asyncFetchGateDiscardsEndedRevokedSupersededZeroGet() {
        val a = arm()
        val continuation = a.substringAfter("whenCompleteAsync")
        assertBefore(continuation, "stillNow", "ScamCallCheckLookups.start(", "ended gate before lookup start")
        assertBefore(continuation, "bindingStill", "ScamCallCheckLookups.start(", "current line/digits gate before lookup start")
        assertBefore(continuation, "consentStill", "ScamCallCheckLookups.start(", "revoked gate before lookup start")
        assertBefore(continuation, "generationStill", "ScamCallCheckLookups.start(", "superseded gate before lookup start")
        assertTrue("ended gate checks the ringing phase", continuation.contains("CallPhase.INCOMING"))
        assertTrue("revoked gate re-reads consent live", continuation.contains("consentNow() == LineLookupConsent.ENABLED"))
        assertTrue("current line recheck binds the captured line", continuation.contains("legNow.lineId == capturedLine"))
        assertTrue("current digits recheck binds the captured digits", continuation.contains("phoneNumber(legNow.remoteNumber) == capturedDigits"))
    }

    @Test
    fun fetchTimeGateRequiresPublishedLegIdentityMatchAndCurrentLineDigits() {
        val a = arm()
        val gate = a.substringAfter("stillRinging = {").substringBefore("},")
        assertTrue("gate must require the published leg", gate.contains("leg != null && leg.isIncoming"))
        assertTrue("gate must require the ringing phase", gate.contains("leg.phase == CallPhase.INCOMING"))
        assertTrue("gate must scope to the published leg identity", gate.contains("it.callId == callKey"))
        assertTrue("gate must re-resolve the current line live", gate.contains("leg.lineId == capturedLine"))
        assertTrue("gate must re-resolve the current digits live", gate.contains("phoneNumber(leg.remoteNumber) == capturedDigits"))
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
