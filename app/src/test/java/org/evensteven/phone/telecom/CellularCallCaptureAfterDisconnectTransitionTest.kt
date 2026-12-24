package org.evensteven.phone.telecom

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 svc-e seat C: pin capture-after-disconnect-transition - the refused-case
 * chain must not be lost when Telecom delivers DISCONNECTED while
 * details.disconnectCause is still null (comment 7938725665 control datum,
 * s25-coord SIM probe): the app must not retire/release there and lose the
 * cause that becomes readable on the next Telecom callbacks (onStateChanged
 * DISCONNECTED ~2ms later). The publish (onCellularCallFailure / the CauseChain
 * the coordinator slot would receive) must happen exactly once with the
 * refused-case fields, including the late-onDetailsChanged-after-retire window
 * and the defensive re-read window; no double publish.
 *
 * CellularCallManager needs an Android runtime, so this is a source-inspection
 * regression test in the style of CellularCallLifecycleOrderingTest.kt: it
 * reads CellularCallManager.kt and asserts the capture wiring - fallback
 * capture outside owns() when binding valid, late-capture-after-retire path,
 * re-read window bounded - with the refused-case field mappings present in the
 * pinned path. Public disconnect cause getters only plus the existing
 * reflection tiers; never the listener route.
 */
class CellularCallCaptureAfterDisconnectTransitionTest {
    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        runCatching { source.substringAfter(start).substringBefore(end) }.getOrDefault("")

    private fun order(body: String, first: String, second: String): Boolean {
        val a = body.indexOf(first)
        val b = body.indexOf(second)
        return a >= 0 && b >= 0 && a < b
    }

    // onCallAdded registers the main callback object (lines 212-253).
    private val mainCallbackOnStateChanged: String
        get() = section(
            "override fun onStateChanged(c: Call, state: Int) {",
            "override fun onDetailsChanged"
        )

    private val mainCallbackOnDetailsChanged: String
        get() = section(
            "override fun onDetailsChanged(c: Call, details: Call.Details) {",
            "override fun onChildrenChanged"
        )

    private val onCallAddedBody: String
        get() = section("fun onCallAdded(service: InCallService, call: Call) {", "\n    fun onCallRemoved(service")

    private val removalBody: String
        get() = section(
            "fun onCallRemoved(service: InCallService, call: Call) {",
            "\n    private fun releaseCall"
        )

    private val singleArgRemovalBody: String
        get() = section("fun onCallRemoved(call: Call) {", "\n    @Suppress")

    private val releaseBody: String
        get() = section(
            "private fun releaseCall(call: Call): Boolean {",
            "\n    // ---------------------------------------------------------------- Cause capture"
        )

    private val captureBody: String
        get() = section(
            "private fun captureDisconnectCause(call: Call, details: android.telecom.Call.Details): Boolean {",
            "\n    /**\n     * #833 svc-e: defensive capture at the retired loop"
        )

    private val retiredCaptureBody: String
        get() = section(
            "private fun captureRetiredDisconnectCause(call: Call, removed: Call?) {",
            "\n    /** #833 svc-e R1: exactly-once latch"
        )

    private val latchBody: String
        get() = section(
            "private fun alreadyCaptured(call: Call): Boolean =",
            "\n    /**\n     * #833 svc-e R1 realness gate"
        )

    private val realnessBody: String
        get() = section(
            "private fun isRealDisconnectChain(chain: CauseChain): Boolean =",
            "\n    /**\n     * #833 svc-e R4 bound"
        )

    private val boundScheduleBody: String
        get() = section(
            "private fun scheduleFinalCaptureAttempt(call: Call): Boolean {",
            "\n    private fun cancelFinalCaptureAttempt"
        )

    private val releaseBoundCancel: String
        get() = section(
            "private fun cancelFinalCaptureAttempt(call: Call) {",
            "\n    private fun cancelBoundTasks() {"
        )

    private val lingerBody: String
        get() = section(
            "private fun registerCaptureLinger(call: Call) {",
            "\n    private fun attemptLateCapture"
        )

    private val attemptLateCaptureBody: String
        get() = section(
            "private fun attemptLateCapture(c: Call, details: Call.Details? = null) {",
            "\n    /**\n     * #833 svc-e R5 binding-lifecycle capture"
        )

    private val teardownCaptureBody: String
        get() = section(
            "private fun captureTrackedCallsAtTeardown() {",
            "\n    /**\n     * Builds a primitive-only"
        )

    private val buildBody: String
        get() = section(
            "private fun buildCauseChain(cause: android.telecom.DisconnectCause): CauseChain {",
            "\n\n    /** API 34+: DisconnectCause.getTelephonyDisconnectCause"
        )

    private val serviceDestroyedBody: String
        get() = section("fun onServiceDestroyed() {", "\n    private fun clearServiceState")

    private val refreshBody: String
        get() = section(
            "private fun refreshState(removed: Call? = null) {",
            "\n    private fun syncRingbackAndGlyph"
        )

    // ------------------------------------------------------------------
    // Refused sequence wiring: DISCONNECTED delivered via onDetailsChanged
    // while details.disconnectCause is still null must not lose the cause
    // that becomes readable at/after the disconnected transition.
    // ------------------------------------------------------------------

    @Test
    fun nullCauseDisconnectedDetailsStillCapturesCauseReadableAtTransition() {
        // The main onDetailsChanged callback captures while disconnected,
        // before refreshState() retires the call.
        assertTrue(
            "onDetailsChanged must capture the disconnect cause while disconnected",
            mainCallbackOnDetailsChanged.contains("captureDisconnectCause(c, details)")
        )
        val detailsCaptureIdx = mainCallbackOnDetailsChanged.indexOf("captureDisconnectCause(c, details)")
        assertTrue(
            "capture must precede refreshState in onDetailsChanged",
            detailsCaptureIdx >= 0 &&
                mainCallbackOnDetailsChanged.indexOf("refreshState()", detailsCaptureIdx) >= 0
        )
        // A null observation is not a capture: it schedules the bound re-read
        // window instead of retiring silently, so a later cause-fill still
        // publishes before retire.
        val nullBranch =
            runCatching { captureBody.substringAfter("if (cause == null)").substringBefore("val chain = buildCauseChain(cause)") }
                .getOrDefault("")
        assertTrue(
            "null cause must schedule the bound final-capture window",
            nullBranch.contains("scheduleFinalCaptureAttempt(call)") && nullBranch.contains("return false")
        )
        // The retired loop must keep tracking a DISCONNECTED call whose cause
        // is not yet really captured (deferred retire) so the late
        // cause-fill callback still captures.
        assertTrue(
            "retired loop must defer release until really captured or terminal removal",
            refreshBody.contains("callDisconnectCauses.containsKey(call) || call === removed")
        )
        assertTrue(
            "deferred retire must still release when captured",
            refreshBody.contains("releaseCall(call)")
        )
    }

    @Test
    fun causeReadableAtDisconnectedTransitionCapturedExactlyOnce() {
        // The main onStateChanged DISCONNECTED callback captures before the
        // refresh retires the call (existing path, busy contrast keeps it).
        assertTrue(
            "onStateChanged must capture the disconnect cause at DISCONNECTED",
            mainCallbackOnStateChanged.contains("captureDisconnectCause(c, it)")
        )
        assertTrue(
            "capture must precede refreshIfCurrent in onStateChanged",
            order(mainCallbackOnStateChanged, "captureDisconnectCause(c, it)", "refreshIfCurrent()")
        )
        // Exactly-once latch guards every capture entry before reading cause.
        assertTrue(
            "capture must latch before reading the cause",
            order(captureBody, "alreadyCaptured(call)", "val cause = details.disconnectCause")
        )
        assertTrue(
            "latch must cover latched map entry or surviving published identity",
            latchBody.contains("callDisconnectCauses.containsKey(call)") &&
                latchBody.contains("publishedCallIdentities.contains(call)")
        )
        // Single publish site, only on the real latch branch.
        assertEquals(
            "onCellularCallFailure(chain) must have exactly one invocation site",
            1,
            source.split("onCellularCallFailure(chain, ").size - 1
        )
        assertTrue(
            "publish must follow the latch",
            order(captureBody, "callDisconnectCauses[call] = chain", "onCellularCallFailure(chain, ")
        )
        // The published identity survives releaseCall and teardown so late
        // re-reads cannot double-publish.
        assertFalse(
            "releaseCall must not clear the published identity latch",
            releaseBody.contains("publishedCallIdentities")
        )
        assertTrue(
            "teardown clears the latched chain entries",
            serviceDestroyedBody.contains("callDisconnectCauses.clear()")
        )
        assertFalse(
            "teardown must keep the published identity latch",
            serviceDestroyedBody.contains("publishedCallIdentities.clear()")
        )
    }

    @Test
    fun lateOnDetailsChangedAfterRetireWindowCapturesExactlyOnce() {
        // Capture-linger per tracked call, registered at onCallAdded after the
        // main callback.
        assertTrue(
            "onCallAdded must register the capture-linger for tracked calls",
            onCallAddedBody.contains("registerCaptureLinger(call)")
        )
        assertTrue(
            "linger registration must follow the main callback registration",
            order(onCallAddedBody, "call.registerCallback(callback)", "registerCaptureLinger(call)")
        )
        // The linger only attempts capture on late callbacks, never refreshes
        // UI/snapshot.
        assertTrue(
            "linger must attempt late capture on DISCONNECTED state change",
            lingerBody.contains("if (state == Call.STATE_DISCONNECTED) attemptLateCapture(c)")
        )
        assertTrue(
            "linger must attempt late capture on disconnected details change",
            lingerBody.contains(
                "if (c.stateCompat() == Call.STATE_DISCONNECTED) attemptLateCapture(c, details)"
            )
        )
        assertTrue(
            "linger must attempt late capture on call destroyed",
            lingerBody.contains("attemptLateCapture(c)")
        )
        assertTrue(
            "linger must never refresh the snapshot",
            !lingerBody.contains("refreshState()")
        )
        // The linger survives releaseCall (releaseCall unregisters only its
        // own callback object) and is unregistered only at service teardown.
        assertFalse(
            "releaseCall must not unregister the capture-linger",
            releaseBody.contains("captureLingerCallbacks")
        )
        assertTrue(
            "teardown must unregister the capture-linger callbacks",
            serviceDestroyedBody.contains("captureLingerCallbacks.clear()") &&
                serviceDestroyedBody.contains("unregisterCallback(cb)")
        )
        // Late capture goes through the exactly-once latch.
        assertTrue(
            "late capture must delegate to the latched capture",
            attemptLateCaptureBody.contains("captureDisconnectCause(c, d)")
        )
        assertTrue(
            "late capture must read the delivered details first",
            order(attemptLateCaptureBody, "val d = details ?: c.details ?: return", "captureDisconnectCause(c, d)")
        )
    }

    @Test
    fun defensiveReReadWindowIsBoundedAndCancelledWithRelease() {
        // One bound window per call, first observation only.
        assertTrue(
            "bound window must be first-observation only",
            boundScheduleBody.contains("if (finalCaptureTasks.containsKey(call)) return false")
        )
        assertTrue(
            "bound window must be seconds-scale delayed",
            source.contains("FINAL_CAPTURE_DELAY_MS")
        )
        // At expiry: re-attempt real capture, release tracking regardless,
        // publish nothing extra when still dummy.
        assertTrue(
            "expiry must re-attempt capture from current details",
            boundScheduleBody.contains("call.details?.let { captureDisconnectCause(call, it) }")
        )
        assertTrue(
            "expiry must release tracking regardless",
            boundScheduleBody.contains("releaseCall(call)")
        )
        assertTrue(
            "expiry must refresh after release",
            boundScheduleBody.contains("refreshState()")
        )
        // The window ends with release and teardown, before unregistering.
        assertTrue(
            "release must cancel the bound window before unregistering",
            order(releaseBody, "cancelFinalCaptureAttempt(call)", "unregisterCallback(callback)")
        )
        assertTrue(
            "teardown must cancel bound tasks before the unregister loop",
            order(serviceDestroyedBody, "cancelBoundTasks()", "unregisterCallback(callback)")
        )
        assertTrue(
            "bound cancel helper must remove pending callbacks",
            releaseBoundCancel.contains("mainHandler.removeCallbacks(it)")
        )
    }

    @Test
    fun dummyObservationNeverPublishesAndStillDefers() {
        // Realness gate: all-default ctor-dummy shape latches/publishes nothing.
        val notRealBranch =
            runCatching {
                captureBody.substringAfter("if (!isRealDisconnectChain(chain))").substringBefore("callDisconnectCauses[call] = chain")
            }.getOrDefault("")
        assertTrue(
            "realness gate must reject the all-default dummy shape",
            realnessBody.contains("chain.telecomCode == 0 &&")
        )
        assertTrue(
            "not-real observation must schedule the bound window once and publish nothing",
            captureBody.contains("if (!isRealDisconnectChain(chain))") &&
                captureBody.contains("scheduleFinalCaptureAttempt(call)") &&
                notRealBranch.contains("return false")
        )
        assertTrue(
            "dummy observation must not reach the publish branch",
            order(captureBody, "callDisconnectCauses[call] = chain", "onCellularCallFailure(chain, ") &&
                !notRealBranch.contains("onCellularCallFailure")
        )
        // Ctor-default telephony values are flagged so a terminal fallback
        // cannot misread them as real.
        assertTrue(
            "ctor-default telephony cause must be flagged",
            buildBody.contains("telephonyCauseDefaulted = telephonyCause == null || telephonyCause == 36")
        )
        assertTrue(
            "ctor-default precise cause must be flagged",
            buildBody.contains("preciseCauseDefaulted = preciseCause == null || preciseCause == 65535")
        )
    }

    @Test
    fun refusedCaseFieldsCarriedInPinnedPathNetworkSaidNotAppStated() {
        // Every refused-case field mapping is present in the pinned capture
        // path, read through public getters only plus the existing reflection
        // tiers (never app-stated carrier text).
        assertTrue("chain must carry telecomCode from cause.code", buildBody.contains("telecomCode = cause.code"))
        assertTrue("chain must carry telecomLabel from cause.label", buildBody.contains("telecomLabel = cause.label?.toString()"))
        assertTrue("chain must carry telecomDescription from cause.description", buildBody.contains("telecomDescription = cause.description?.toString()"))
        assertTrue("chain must carry telecomReason from cause.reason verbatim", buildBody.contains("telecomReason = cause.reason"))
        assertTrue("chain must carry telephonyCause tier", buildBody.contains("telephonyCause = telephonyCause"))
        assertTrue("chain must read telephony cause via the reflection tier", buildBody.contains("val telephonyCause = telephonyDisconnectCause(cause)"))
        assertTrue("chain must carry preciseCause tier", buildBody.contains("preciseCause = preciseCause"))
        assertTrue("chain must read precise cause via the reflection tier", buildBody.contains("val preciseCause = preciseDisconnectCause(cause)"))
        assertTrue("chain must carry imsCode tier", buildBody.contains("imsCode = imsCodeOf(cause)"))
        assertTrue("chain must carry imsExtra tier", buildBody.contains("imsExtra = imsExtraOf(cause)"))
        assertTrue("chain must carry imsExtraText tier", buildBody.contains("imsExtraText = imsExtraTextOf(cause)"))
        assertTrue("chain must read ims reason info via the reflection tier", buildBody.contains("imsAbsent = imsReasonInfo(cause) == null"))
        // Carrier rewrite text stays network-said: the capture path copies the
        // getters and never states carrier/app text itself.
        assertFalse("capture path must not app-state the refused label", source.contains("\"Number not valid\""))
        assertFalse("capture path must not app-state the busy label", source.contains("\"Line busy.\""))
        assertFalse("capture path must not app-state carrier reason text", source.contains("\"404, UNOBTAINABLE_NUMBER\""))
        assertFalse("capture path must not app-state carrier reason text busy", source.contains("\"486, BUSY\""))
        assertFalse("capture path must not app-state ims message text", source.contains("\"Not Found\""))
        assertFalse("capture path must not app-state ims message text busy", source.contains("\"Busy Here\""))
    }

    @Test
    fun busyContrastKeepsExistingOnStateChangedCapture() {
        // Busy keeps capturing through the existing onStateChanged path: the
        // DISCONNECTED capture branch and its ordering are intact, and the
        // realness gate admits a busy-shaped chain (nonzero code) so the first
        // observation publishes exactly once through the same latch.
        assertTrue(
            "onStateChanged must still gate capture on DISCONNECTED and current callback",
            mainCallbackOnStateChanged.contains("state == Call.STATE_DISCONNECTED") &&
                mainCallbackOnStateChanged.contains("callbacks[call] === this")
        )
        assertTrue(
            "realness gate must admit a busy-shaped real chain",
            realnessBody.contains("chain.telecomCode == 0 &&")
        )
        assertTrue(
            "retired-loop capture must run before release unregisters",
            order(refreshBody, "captureRetiredDisconnectCause(call, removed)", "releaseCall(call)")
        )
    }

    @Test
    fun fallbackCaptureOutsideOwnsWhenBindingValid() {
        // Terminal removal captures first, outside the owns() early return,
        // while binding valid: the stale-instance ignore stays first, the
        // capture-first fallback runs before the membership skip can lose it.
        assertTrue(
            "removal must keep the stale-binding ignore first",
            removalBody.contains("if (!binding.owns(service)) return")
        )
        assertTrue(
            "removal must capture before the membership skip",
            order(removalBody, "captureRetiredDisconnectCause(call, call)", "if (call !in calls) return")
        )
        assertTrue(
            "removal must still refresh after capture-first",
            removalBody.contains("refreshState(removed = call)")
        )
        // The fallback removal route captures before release without an owns()
        // gate before the capture attempt.
        assertTrue(
            "fallback removal must capture before release",
            order(singleArgRemovalBody, "captureRetiredDisconnectCause(call, call)", "releaseCall(call)")
        )
        assertFalse(
            "fallback capture must run outside an owns() early return",
            singleArgRemovalBody.substringBefore("captureRetiredDisconnectCause(call, call)").contains("owns(")
        )
        // Retired-loop defensive capture: terminal removal may capture a call
        // that never saw DISCONNECTED.
        assertTrue(
            "retired capture must allow terminal removal without DISCONNECTED",
            retiredCaptureBody.contains("call.stateCompat() != Call.STATE_DISCONNECTED && call !== removed")
        )
        assertTrue(
            "retired capture must delegate to the latched capture",
            retiredCaptureBody.contains("captureDisconnectCause(call, details)")
        )
        assertTrue(
            "retired capture must latch before reading",
            order(retiredCaptureBody, "alreadyCaptured(call)", "val details = call.details")
        )
    }

    @Test
    fun bindingLifecycleCaptureAttemptsOncePerTrackedCall() {
        // Service teardown: one real-aware capture attempt per tracked call
        // before the unregister loop, publish only if real.
        assertTrue(
            "teardown must attempt capture per tracked call before unregistering",
            order(serviceDestroyedBody, "captureTrackedCallsAtTeardown()", "unregisterCallback(callback)")
        )
        assertTrue(
            "teardown capture must read call details",
            teardownCaptureBody.contains("call.details?.let { captureDisconnectCause(call, it) }")
        )
        assertTrue(
            "teardown capture must iterate tracked calls",
            teardownCaptureBody.contains("for (call in calls.toList())")
        )
    }
}
