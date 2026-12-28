package org.evensteven.phone.network

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SipAccountRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Absent-bridge contract for [EmbeddedTailscaleManager] (#23): with no
 * gomobile bridge delivered (null factory, as in AAR-less builds), every
 * entry point must fail closed - never start, never throw, tokens/relays
 * null. Instrumented because the manager touches Handler/Looper/SharedPreferences
 * (host JVM cannot construct it without Robolectric, which this repo bans).
 *
 * Run: gradle :app:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=org.evensteven.phone.network.EmbeddedTailscaleManagerAbsentTest
 */
@RunWith(AndroidJUnit4::class)
class EmbeddedTailscaleManagerAbsentTest {

    private lateinit var settings: SettingsRepository
    private lateinit var manager: EmbeddedTailscaleManager

    @Before
    fun setUp() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        settings = SettingsRepository(context)
        manager = EmbeddedTailscaleManager(
            context = context,
            settingsRepository = settings,
            sipAccountRepository = SipAccountRepository(context),
            logSink = {},
            onRunningChanged = {},
            bridgeFactory = null,
            bridgePresent = false,
        )
        settings.setEmbeddedTailscaleEnabled(false)
    }

    @Test
    fun startIfEnabled_isNoOpWhenDisabled() {
        manager.startIfEnabled()
        assertEquals(EmbeddedTailscaleState.STOPPED, manager.status.value.state)
    }

    @Test
    fun enable_reportsUnavailableAndNeverRuns() {
        manager.enable()
        assertEquals(EmbeddedTailscaleManager.UNAVAILABLE_DETAIL, manager.status.value.detail)
        assertNotEquals(EmbeddedTailscaleState.RUNNING, manager.status.value.state)
        manager.disable() // cleanup: persist disabled + absent-safe stop
    }

    @Test
    fun relayTokensAndEnsureAreNullWhenAbsent() {
        assertNull(manager.sipRelayToken("198.51.100.1", 5060, "UDP"))
        assertNull(
            manager.socksRelayToken("198.51.100.2", 1080, "user", true, "198.51.100.1", 5060)
        )
        assertNull(
            manager.socksTurnRelayToken(
                "198.51.100.3", 1080, "user", true,
                "198.51.100.1", 5060,
                "198.51.100.4", 3478, "UDP",
            )
        )
        assertNull(manager.ensureSipRelay("198.51.100.1", 5060, "UDP"))
    }

    @Test
    fun stopAndLogout_areSafeWhenAbsent() {
        manager.stop()
        manager.logout()
        assertNotEquals(EmbeddedTailscaleState.RUNNING, manager.status.value.state)
    }
}
