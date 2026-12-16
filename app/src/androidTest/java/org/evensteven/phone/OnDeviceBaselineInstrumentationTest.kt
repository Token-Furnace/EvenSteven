package org.evensteven.phone

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.ui.MainActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device baseline regressions (silent: no calls, no audio, no role grants).
 *
 * 1. The dialer cold-launches to RESUMED on a real Android runtime (the device
 *    is woken and its keyguard dismissed first, as a person picking up the
 *    phone would).
 * 2. Merely launching never claims the default-dialer role: the app must keep
 *    asking through the visible role flow, so a clean install cannot silently
 *    take over the phone role (matches the install-test discipline).
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceBaselineInstrumentationTest {

    private fun wakeAndDismissKeyguard() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        automation.executeShellCommand("wm dismiss-keyguard").close()
        Thread.sleep(500)
    }

    /** Pre-grants the runtime permissions the cold launch asks for, so no
     *  permission dialog can sit on top of the activity under test. */
    private fun grantLaunchPermissions() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val target = "org.evensteven.phone"
        val permissions = listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_CONTACTS",
            "android.permission.READ_PHONE_STATE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.NEARBY_WIFI_DEVICES",
        )
        for (permission in permissions) {
            automation
                .executeShellCommand("pm grant $target $permission")
                .close()
        }
    }

    @Test
    fun mainActivityColdLaunchesToResumed() {
        wakeAndDismissKeyguard()
        grantLaunchPermissions()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(
                "activity should reach RESUMED after cold launch",
                scenario.state.isAtLeast(Lifecycle.State.RESUMED)
            )
        }
    }

    @Test
    fun launchingNeverClaimsTheDefaultDialerRole() {
        wakeAndDismissKeyguard()
        grantLaunchPermissions()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(
                    "a clean launch must not silently hold the default dialer role",
                    DefaultDialerHelper.isDefaultDialer(activity)
                )
            }
        }
    }
}
