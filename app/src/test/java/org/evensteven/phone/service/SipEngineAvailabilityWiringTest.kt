package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1300 wiring pins: a build without the Baresip native library must
 * not offer a dead Baresip choice.
 *
 * - Discovery withholds providers whose native library does not load
 *   (isConstructible), so availability is one truth for registry,
 *   picker and startup.
 * - Startup: a saved BARESIP choice that cannot be constructed falls
 *   back to the bundled default engine with a visible notice, so the
 *   line registers instead of staying silently offline.
 * - Picker: the Baresip row stays tappable when unavailable, but the
 *   tap only shows the owner popup — the selection never changes.
 * Device proof (emulator: choose Baresip greyed/popup + saved-Baresip
 * startup falls back and registers) is owed via emu coords.
 */
class SipEngineAvailabilityWiringTest {

    private fun source(vararg candidates: String): String =
        candidates.map { File(it) }.first { it.exists() }.readText()

    private val app: String = source(
        "src/main/java/org/evensteven/phone/EvenStevenApp.kt",
        "app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"
    )

    private val coordinator: String = source(
        "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
        "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
    )

    private val picker: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt",
        "app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"
    )

    private val provider: String = source(
        "src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt",
        "app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt",
        "../app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt"
    )

    @Test
    fun discoveryWithholdsNonConstructibleProviders() {
        assertTrue(app.contains("provider.isConstructible()"))
        assertTrue(app.contains("sip engine provider unavailable kind="))
        assertTrue(provider.contains("override fun isConstructible(): Boolean = NativeBaresipPort.libraryLoadable()"))
    }

    @Test
    fun startupFallsBackToDefaultForSavedBaresipWithNotice() {
        assertTrue(coordinator.contains("EngineSelection.fallbackKindAfterUnavailable("))
        assertTrue(coordinator.contains("surfaceBaresipFallbackNotice()"))
        assertTrue(coordinator.contains("R.string.sip_engine_baresip_fallback_notice"))
        assertTrue(coordinator.contains("engine fallback: baresip unavailable, using linphone"))
    }

    @Test
    fun pickerTapShowsPopupWithoutSelecting() {
        assertTrue(picker.contains("tappableForPopup"))
        assertTrue(picker.contains("showBaresipUnavailableDialog = true"))
        assertTrue(picker.contains("R.string.sip_engine_baresip_unavailable_message"))
        assertTrue(picker.contains("AlertDialog("))
    }
}
