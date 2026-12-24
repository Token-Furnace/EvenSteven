package org.evensteven.phone

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.service.CallNotices
import org.evensteven.phone.ui.CallIntentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicit-handle gate in CallIntentActivity, wrong-package half only
 * (issue #28 residual scaffolding).
 *
 * A handle copying a real SIM's class+id under a different package is not
 * an Exact full-identity match, so CallIntentActivity must make zero
 * placement attempts and surface the SIM-unavailable error
 * (shown once by CallNotices) before opening
 * MainActivity on the dialer. The fake handle can
 * never place even if the gate regresses: the router rejects the unknown
 * identity before TelecomManager is touched, and the dialed number is
 * fictional. Skips (Assumption) on a device with no SIM line to copy.
 *
 * The exact-placement half is intentionally NOT automated here: there is
 * no injection seam (CallIntentActivity/UnifiedCallCoordinator are
 * concrete singletons over the system TelecomManager, and no Robolectric
 * is allowed), so an Exact case would place a real cellular call.
 * Exact-match placement is covered by the pure matchExplicit unit tests;
 * coordinator S25 manual proof: ACTION_CALL with a real SIM handle places
 * on that SIM only, wrong-package handle places nothing and shows the
 * SIM-unavailable inline notice.
 *
 * Prerequisites: device idle (no active call), SIM present. MainActivity
 * is opened by the activity under test and left running; dismiss it
 * manually after the run.
 */
@RunWith(AndroidJUnit4::class)
class CallIntentRoutingTest {

    private fun wakeAndDismissKeyguard() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        automation.executeShellCommand("wm dismiss-keyguard").close()
        Thread.sleep(500)
    }

    private fun grantReadPhoneState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation
            .executeShellCommand("pm grant ${context.packageName} android.permission.READ_PHONE_STATE")
            .close()
    }

    // The call entry requires CALL_PHONE from the caller (AndroidManifest); grant it the
    // same way CallIntentExactHandleTest does, so the launch does not depend on a grant
    // the device happened to keep from an earlier interactive run.
    private fun grantCallPhone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation
            .executeShellCommand("pm grant ${context.packageName} android.permission.CALL_PHONE")
            .close()
        automation
            .executeShellCommand("appops set ${context.packageName} CALL_PHONE allow")
            .close()
    }

    @Test
    fun wrongPackageExplicitHandleSurfacesStrictErrorAndPlacesNothing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        wakeAndDismissKeyguard()
        grantReadPhoneState()
        grantCallPhone()

        val app = EvenStevenApp.instance
        val realLine = app.simRepository.refreshSims().lines.firstOrNull()
        Assume.assumeTrue(
            "device has no SIM line; wrong-profile case needs a real class+id to copy",
            realLine != null
        )
        val line = checkNotNull(realLine)

        app.callCoordinator.consumeCallError()
        CallNotices.lastShown.value = null
        val fakeHandle = PhoneAccountHandle(
            ComponentName("com.example.wrongprofile", line.id.componentClassName),
            line.id.handleId
        )
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:+15550100"))
            .setComponent(ComponentName(context, CallIntentActivity::class.java))
            .putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, fakeHandle)
        val expected = context.getString(R.string.route_err_sim_unavailable, line.id.handleId)

        try {
            ActivityScenario.launch<CallIntentActivity>(intent).use { }

            val deadline = System.nanoTime() + 5_000_000_000L
            while (CallNotices.lastShown.value == null && System.nanoTime() < deadline) {
                Thread.sleep(100)
            }
            assertEquals(
                "wrong-package explicit handle must show the SIM-unavailable error",
                expected,
                CallNotices.lastShown.value
            )
            assertNull(
                "wrong-package explicit handle must place nothing",
                app.callCoordinator.callState.value.primaryCall
            )
        } finally {
            app.callCoordinator.consumeCallError()
        }
    }
}
