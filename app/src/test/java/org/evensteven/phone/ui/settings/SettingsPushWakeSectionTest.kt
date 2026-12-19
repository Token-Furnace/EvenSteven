package org.evensteven.phone.ui.settings

import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the pure JVM wake-choice logic (no Compose, no Android, no Robolectric):
 * [pushWakeChoiceStatus], [pushWakeFallback], [PushWakeChoice.fromLegacy], and the
 * [PushConfigHelper.buildDirectNtfyEndpoint] interaction that drives NTFY status/fallback.
 */
class SettingsPushWakeSectionTest {

    private fun state(
        selected: PushWakeChoice = PushWakeChoice.ALWAYS_ON,
        distributorLabel: String = "",
        unifiedPushEndpoint: String = "",
        ntfyServerUrl: String = "",
        ntfyTopic: String = "",
        runtimeConnected: Boolean = false,
        runtimeDetail: String = "",
        googleAvailable: Boolean = false,
        sipRegisteredAccounts: Int = 0,
        lastWakeAtMs: Long = 0L
    ) = PushWakeChoiceState(
        selected = selected,
        distributorLabel = distributorLabel,
        unifiedPushEndpoint = unifiedPushEndpoint,
        ntfyServerUrl = ntfyServerUrl,
        ntfyTopic = ntfyTopic,
        runtimeConnected = runtimeConnected,
        runtimeDetail = runtimeDetail,
        googleAvailable = googleAvailable,
        sipRegisteredAccounts = sipRegisteredAccounts,
        lastWakeAtMs = lastWakeAtMs
    )

    // -----------------------------------------------------------------------------------------
    // pushWakeChoiceStatus
    // -----------------------------------------------------------------------------------------

    @Test
    fun status_alwaysOn_isActiveWhenSelected() {
        val s = state(selected = PushWakeChoice.ALWAYS_ON)
        assertEquals(PushWakeChoiceStatus.ACTIVE, pushWakeChoiceStatus(PushWakeChoice.ALWAYS_ON, s))
    }

    @Test
    fun status_alwaysOn_isReadyWhenNotSelected() {
        val s = state(selected = PushWakeChoice.NTFY)
        assertEquals(PushWakeChoiceStatus.READY, pushWakeChoiceStatus(PushWakeChoice.ALWAYS_ON, s))
    }

    @Test
    fun status_unifiedPush_isUnavailableWhenDistributorLabelBlank() {
        val s = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "",
            unifiedPushEndpoint = ""
        )
        assertEquals(
            PushWakeChoiceStatus.UNAVAILABLE,
            pushWakeChoiceStatus(PushWakeChoice.UNIFIED_PUSH, s)
        )
    }

    @Test
    fun status_unifiedPush_isNeedsSetupWhenLabelPresentButEndpointBlank() {
        val s = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = ""
        )
        assertEquals(
            PushWakeChoiceStatus.NEEDS_SETUP,
            pushWakeChoiceStatus(PushWakeChoice.UNIFIED_PUSH, s)
        )
    }

    @Test
    fun status_unifiedPush_isReadyWhenLabelAndEndpointPresent() {
        val s = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = "https://push.example/UPtoken"
        )
        assertEquals(
            PushWakeChoiceStatus.READY,
            pushWakeChoiceStatus(PushWakeChoice.UNIFIED_PUSH, s)
        )
    }

    @Test
    fun status_ntfy_isNeedsSetupWhenServerAndTopicBlank() {
        val s = state(selected = PushWakeChoice.NTFY, ntfyServerUrl = "", ntfyTopic = "")
        assertEquals(PushWakeChoiceStatus.NEEDS_SETUP, pushWakeChoiceStatus(PushWakeChoice.NTFY, s))
    }

    @Test
    fun status_ntfy_isReadyWhenEndpointConfiguredButNotConnected() {
        val s = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            runtimeConnected = false
        )
        // Sanity: the endpoint is actually built, so this is the "configured but not connected" case.
        assertEquals(
            "https://ntfy.example/mytopic",
            PushConfigHelper.buildDirectNtfyEndpoint(s.ntfyServerUrl, s.ntfyTopic)
        )
        assertEquals(PushWakeChoiceStatus.READY, pushWakeChoiceStatus(PushWakeChoice.NTFY, s))
    }

    @Test
    fun status_ntfy_isActiveWhenEndpointConfiguredAndConnected() {
        val s = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            runtimeConnected = true
        )
        assertEquals(PushWakeChoiceStatus.ACTIVE, pushWakeChoiceStatus(PushWakeChoice.NTFY, s))
    }

    @Test
    fun status_google_isReadyWhenAvailable() {
        val s = state(selected = PushWakeChoice.GOOGLE, googleAvailable = true)
        assertEquals(PushWakeChoiceStatus.READY, pushWakeChoiceStatus(PushWakeChoice.GOOGLE, s))
    }

    @Test
    fun status_google_isUnavailableWhenNotAvailable() {
        val s = state(selected = PushWakeChoice.GOOGLE, googleAvailable = false)
        assertEquals(
            PushWakeChoiceStatus.UNAVAILABLE,
            pushWakeChoiceStatus(PushWakeChoice.GOOGLE, s)
        )
    }

    // -----------------------------------------------------------------------------------------
    // pushWakeFallback (same matrix)
    // -----------------------------------------------------------------------------------------

    @Test
    fun fallback_alwaysOn_isNullWhenSelected() {
        val s = state(selected = PushWakeChoice.ALWAYS_ON)
        assertNull(pushWakeFallback(PushWakeChoice.ALWAYS_ON, s))
    }

    @Test
    fun fallback_alwaysOn_isNullWhenNotSelected() {
        val s = state(selected = PushWakeChoice.NTFY)
        assertNull(pushWakeFallback(PushWakeChoice.ALWAYS_ON, s))
    }

    @Test
    fun fallback_unifiedPush_isNoDistributorOnlyWhenLabelBlank() {
        val blankLabel = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "",
            unifiedPushEndpoint = ""
        )
        assertEquals(
            PushWakeFallback.NO_DISTRIBUTOR,
            pushWakeFallback(PushWakeChoice.UNIFIED_PUSH, blankLabel)
        )

        val labelButNoEndpoint = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = ""
        )
        assertNull(pushWakeFallback(PushWakeChoice.UNIFIED_PUSH, labelButNoEndpoint))

        val labelAndEndpoint = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = "https://push.example/UPtoken"
        )
        assertNull(pushWakeFallback(PushWakeChoice.UNIFIED_PUSH, labelAndEndpoint))
    }

    @Test
    fun fallback_ntfy_isNotConfiguredOnlyWhenBuiltEndpointBlank() {
        val blankConfig = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "",
            ntfyTopic = ""
        )
        assertEquals(
            PushWakeFallback.NTFY_NOT_CONFIGURED,
            pushWakeFallback(PushWakeChoice.NTFY, blankConfig)
        )

        val configuredNotConnected = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            runtimeConnected = false
        )
        assertNull(pushWakeFallback(PushWakeChoice.NTFY, configuredNotConnected))

        val configuredAndConnected = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            runtimeConnected = true
        )
        assertNull(pushWakeFallback(PushWakeChoice.NTFY, configuredAndConnected))
    }

    @Test
    fun fallback_google_isUnavailableOnlyWhenNotAvailable() {
        val unavailable = state(selected = PushWakeChoice.GOOGLE, googleAvailable = false)
        assertEquals(
            PushWakeFallback.GOOGLE_UNAVAILABLE,
            pushWakeFallback(PushWakeChoice.GOOGLE, unavailable)
        )

        val available = state(selected = PushWakeChoice.GOOGLE, googleAvailable = true)
        assertNull(pushWakeFallback(PushWakeChoice.GOOGLE, available))
    }

    // -----------------------------------------------------------------------------------------
    // PushWakeChoice.fromLegacy
    // -----------------------------------------------------------------------------------------

    @Test
    fun fromLegacy_disabledMapsToAlwaysOn() {
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            PushWakeChoice.fromLegacy(pushEnabled = false, mode = PushMode.UNIFIED_PUSH)
        )
        // Mode does not matter when disabled.
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            PushWakeChoice.fromLegacy(pushEnabled = false, mode = PushMode.DIRECT_NTFY)
        )
    }

    @Test
    fun fromLegacy_enabledUnifiedPushMapsToUnifiedPush() {
        assertEquals(
            PushWakeChoice.UNIFIED_PUSH,
            PushWakeChoice.fromLegacy(pushEnabled = true, mode = PushMode.UNIFIED_PUSH)
        )
    }

    @Test
    fun fromLegacy_enabledDirectNtfyMapsToNtfy() {
        assertEquals(
            PushWakeChoice.NTFY,
            PushWakeChoice.fromLegacy(pushEnabled = true, mode = PushMode.DIRECT_NTFY)
        )
    }

    // -----------------------------------------------------------------------------------------
    // PushConfigHelper.buildDirectNtfyEndpoint interaction
    // -----------------------------------------------------------------------------------------

    @Test
    fun blankTopicMakesNtfyEndpointBlank_statusNeedsSetup_andFallbackNotConfigured() {
        // A real server but a blank topic: the endpoint builder rejects it.
        val server = "https://ntfy.example"
        val blankTopic = "   "
        assertEquals("", PushConfigHelper.buildDirectNtfyEndpoint(server, blankTopic))

        val s = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = server,
            ntfyTopic = blankTopic,
            runtimeConnected = true // even "connected" must not hide a blank endpoint
        )
        assertEquals(PushWakeChoiceStatus.NEEDS_SETUP, pushWakeChoiceStatus(PushWakeChoice.NTFY, s))
        assertEquals(
            PushWakeFallback.NTFY_NOT_CONFIGURED,
            pushWakeFallback(PushWakeChoice.NTFY, s)
        )
    }
}
