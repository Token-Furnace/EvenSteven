package org.evensteven.phone

import android.content.Intent
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.service.CallNotices
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.testing.CellularPlacementSeam
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.DEFAULT_NUMBER
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.EXTRA_MODE
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.EXTRA_NUMBER
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.MODE_EXACT
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.MODE_MISSING
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.MODE_NONE
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.MODE_WRONG_PACKAGE
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Companion.MODE_WRONG_USER
import org.evensteven.phone.testing.ExplicitHandleHarnessActivity.Fired
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicit-handle placement half of the #28/#334 device leg.
 *
 * [CallIntentRoutingTest] covers the wrong-package rejection without a
 * placement seam. This test installs the coordinator's test-only cellular
 * placement hook ([CellularPlacementSeam]) so the Exact case can assert the
 * exact [PhoneAccountHandle] (component + id + user) the app passes to
 * Telecom, without ever placing a real call: while the hook is installed the
 * app records the placement instead of calling TelecomManager.
 *
 * The harness activity lives in the debug source set because an androidTest
 * APK activity runs in the test APK's process, which Instrumentation refuses
 * to launch (see [ExplicitHandleHarnessActivity]).
 *
 * Prerequisites: device idle (no active call), SIM present for the
 * handle-copying cases, keyguard dismissable. Rejection cases open MainActivity
 * (existing product behavior); dismiss it after the run.
 */
@RunWith(AndroidJUnit4::class)
class CallIntentExactHandleTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = EvenStevenApp.instance
    private var seam: CellularPlacementSeam? = null

    @Before
    fun setUp() {
        wakeAndDismissKeyguard()
        shell("pm grant ${context.packageName} android.permission.READ_PHONE_STATE")
        shell("appops set ${context.packageName} READ_PHONE_STATE allow")
        shell("pm grant ${context.packageName} android.permission.CALL_PHONE")
        shell("appops set ${context.packageName} CALL_PHONE allow")
        app.callCoordinator.consumeCallError()
        CallNotices.lastShown.value = null
        seam = CellularPlacementSeam.install()
    }

    @After
    fun tearDown() {
        seam?.close()
        seam = null
        app.callCoordinator.consumeCallError()
        ExplicitHandleHarnessActivity.last = null
    }

    @Test
    fun exactHandleReachesPlacementSeamWithExactIdentity() {
        val fired = launchHarness(MODE_EXACT)
        Assume.assumeTrue("needs a real eligible SIM account: ${fired.skipReason}", fired.skipReason == null)
        val expected = checkNotNull(fired.handle) { "exact mode must carry a real handle" }

        val attempt = awaitPlacement()

        assertEquals("placed component", expected.componentName, attempt.handle.componentName)
        assertEquals("placed handle id", expected.id, attempt.handle.id)
        assertEquals("placed user", expected.userHandle, attempt.handle.userHandle)
        assertEquals("tel", attempt.uri.scheme)
        assertEquals(
            "placed number",
            CallRouter.normalizeCellularNumber(fired.number),
            attempt.uri.schemeSpecificPart
        )
        @Suppress("DEPRECATION")
        val extra = attempt.extras.getParcelable<PhoneAccountHandle>(
            TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
        )
        assertEquals("EXTRA_PHONE_ACCOUNT_HANDLE", expected, extra)
        assertNull(
            "intercepted exact placement must not leave a real call",
            app.callCoordinator.callState.value.primaryCall
        )
        assertNull(
            "exact placement must not surface a call error",
            app.callCoordinator.lastCallError.value?.message ?: CallNotices.lastShown.value
        )
    }

    @Test
    fun wrongPackageHandlePlacesNothingAndSurfacesStrictError() {
        val fired = launchHarness(MODE_WRONG_PACKAGE)
        Assume.assumeTrue("needs a real eligible SIM account: ${fired.skipReason}", fired.skipReason == null)
        val handle = checkNotNull(fired.handle)

        awaitCallError(context.getString(R.string.route_err_sim_unavailable, handle.id))

        assertEquals("wrong-package handle must make zero placements", 0, recordedPlacements())
        assertNull("wrong-package handle must not start a call", app.callCoordinator.callState.value.primaryCall)
    }

    @Test
    fun missingInventoryHandlePlacesNothingAndSurfacesStrictError() {
        val fired = launchHarness(MODE_MISSING)
        Assume.assumeTrue("needs a real eligible SIM account: ${fired.skipReason}", fired.skipReason == null)
        val handle = checkNotNull(fired.handle)

        awaitCallError(context.getString(R.string.route_err_sim_unavailable, handle.id))

        assertEquals("missing handle must make zero placements", 0, recordedPlacements())
        assertNull("missing handle must not start a call", app.callCoordinator.callState.value.primaryCall)
    }

    @Test
    fun wrongUserHandlePlacesNothingAndSurfacesStrictError() {
        val fired = launchHarness(MODE_WRONG_USER)
        Assume.assumeTrue("wrong-user case skipped: ${fired.skipReason}", fired.skipReason == null)
        val handle = checkNotNull(fired.handle)

        awaitCallError(context.getString(R.string.route_err_sim_unavailable, handle.id))

        assertEquals("wrong-user handle must make zero placements", 0, recordedPlacements())
        assertNull("wrong-user handle must not start a call", app.callCoordinator.callState.value.primaryCall)
    }

    @Test
    fun absentHandleExtraCannotPlaceAnUnroutableNumber() {
        // Without a handle the activity takes the ordinary tel: path, which may
        // legitimately dial a routable number on a configured device (the seam would
        // intercept it, but it is still a placement attempt). A number that both the
        // SIM path (letters are never silently dropped) and the SIP path (illegal '<'
        // in the user part) reject keeps this case deterministic: zero placements.
        val fired = launchHarness(MODE_NONE, number = NON_ROUTABLE_NUMBER)
        assertNull("no-handle mode must not carry a handle", fired.handle)

        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline && recordedPlacements() == 0) {
            Thread.sleep(100)
        }

        assertEquals("no-handle unroutable number must make zero placements", 0, recordedPlacements())
    }

    // ------------------------------------------------------------------ helpers

    private fun wakeAndDismissKeyguard() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        Thread.sleep(500)
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).close()
    }

    private fun launchHarness(mode: String, number: String? = null): Fired {
        val effectiveNumber = number ?: defaultNumber()
        assumeNotEmergency(effectiveNumber)
        ExplicitHandleHarnessActivity.last = null
        val intent = Intent(context, ExplicitHandleHarnessActivity::class.java)
            .putExtra(EXTRA_MODE, mode)
            .putExtra(EXTRA_NUMBER, effectiveNumber)
        ActivityScenario.launch<ExplicitHandleHarnessActivity>(intent).use { }
        return checkNotNull(ExplicitHandleHarnessActivity.last) {
            "harness activity did not record a launch"
        }
    }

    private fun defaultNumber(): String =
        InstrumentationRegistry.getArguments().getString("number") ?: DEFAULT_NUMBER

    private fun assumeNotEmergency(number: String) {
        val candidate = CallRouter.extractEmergencyCandidate(number)
        Assume.assumeFalse(
            "number $number is emergency-like; this harness never routes emergency calls",
            candidate.isNotEmpty() && app.callCoordinator.emergencyDetector.isEmergencyNumber(candidate)
        )
    }

    private fun recordedPlacements(): Int = checkNotNull(seam) { "seam not installed" }.recorded.size

    private fun awaitPlacement(timeoutMs: Long = 5_000): CellularPlacementSeam.Attempt {
        val currentSeam = checkNotNull(seam) { "seam not installed" }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            currentSeam.recorded.firstOrNull()?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("no cellular placement captured within ${timeoutMs}ms")
    }

    // CallNotices shows and consumes a refusal at once.
    private fun awaitCallError(expected: String, timeoutMs: Long = 5_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (CallNotices.lastShown.value != expected && System.nanoTime() < deadline) {
            Thread.sleep(100)
        }
        assertEquals(expected, CallNotices.lastShown.value)
    }

    private companion object {
        /**
         * Rejected by both routing paths: the SIM path refuses letters, the SIP
         * path refuses '<' in the user part (and the emergency candidate
         * "9876543210" is not an emergency number).
         */
        const val NON_ROUTABLE_NUMBER = "9876543210x<"
    }
}
