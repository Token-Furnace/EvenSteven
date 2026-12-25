package org.evensteven.phone.labcontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Switch-off wiring (-PremoteControl=false, the default): no
 * remote-control server, session manager, key store/loader or wire
 * class is on the classpath, and a provisioning marker left behind by
 * a switch-on build on an upgraded phone has no effect.
 */
class LabControlOffTest {

    private fun offLabControlSource(): String = listOf(
        File("src/remoteControlOff/java/org/evensteven/phone/labcontrol/LabControl.kt"),
        File("app/src/remoteControlOff/java/org/evensteven/phone/labcontrol/LabControl.kt")
    ).first { it.exists() }.readText()

    private val absentClasses = listOf(
        "org.evensteven.phone.remote.RemoteControlSessionManager",
        "org.evensteven.phone.remote.RemoteControlKeyStore",
        "org.evensteven.phone.remote.RemoteControlKeyLoader",
        "org.evensteven.phone.remote.RemoteControlAppServer",
        "org.evensteven.phone.remote.RemoteControlIntegration",
        "org.evensteven.phone.remote.RemoteControlRegistry",
        "org.evensteven.remotecontrol.RemoteControlEnvelopeGuard",
        "org.evensteven.remotecontrol.RemoteControlLoopbackServer",
        "org.evensteven.remotecontrol.RemoteControlPipeline",
        "org.evensteven.remotecontrol.RemoteControlAuditRingBuffer",
        "org.evensteven.remotecontrol.RemoteControlSessionIndicatorState",
        "org.evensteven.remotecontrol.RemoteControlFrameCodec",
        "org.evensteven.remotecontrol.RemoteControlRateLimiter",
        "org.evensteven.remotecontrol.PureEd25519Verifier",
        // Deleted outright in both variants (the switch-on settings block
        // talks to the LabControl holder directly; nothing resurrects them).
        "org.evensteven.phone.ui.seam.RemoteControlKillSwitch",
        "org.evensteven.phone.ui.seam.RemoteControlSessionSeam",
        "org.evensteven.phone.appseam.AppSeamRemoteControlKillSwitch",
        "org.evensteven.phone.appseam.AppSeamRemoteControlSession",
    )

    @Test
    fun remoteControlClassesAbsentWhenSwitchOff() {
        for (name in absentClasses) {
            assertThrows("expected absent when switch off: $name", ClassNotFoundException::class.java) {
                Class.forName(name)
            }
        }
    }

    @Test
    fun leftoverEnabledMarkerHasNoEffectWhenSwitchOff() {
        val dir = Files.createTempDirectory("labcontrol-release").toFile()
        val markerDir = File(dir, "remote-control").apply { mkdirs() }
        File(markerDir, "enabled").writeBytes(byteArrayOf(101, 110, 97, 98, 108, 101, 100, 10))
        assertFalse(LabControl.isEnabled(dir))
        assertFalse(LabControl.isLabDispatch())
    }

    @Test
    fun startServerDoesNothingWhileSwitchOff() {
        // Even with a leftover marker present, the switch-off stand-in
        // never starts a listener: off must mean closed. Pinned on the
        // source: the off variant returns false without touching a
        // Context, so no listener can open in a plain build.
        val src = offLabControlSource()
        assertTrue(src.contains("fun startServer(context: Context): Boolean = false"))
        assertFalse(src.contains("RemoteControlIntegration"))
    }

    @Test
    fun captionConsentNoteIsNullWhenSwitchOff() {
        // The plain build never shows the paired-device note below the
        // captions consent: the off variant resolves it to null.
        val src = offLabControlSource()
        assertTrue(src.contains("fun captionConsentNote(context: Context): String? = null"))
    }

    @Test
    fun settingsRowRendersNothingWhenSwitchOff() {
        // The plain build never shows the remote-control settings row.
        val src = listOf(
            File("src/remoteControlOff/java/org/evensteven/phone/labcontrol/LabSettingsBlock.kt"),
            File("app/src/remoteControlOff/java/org/evensteven/phone/labcontrol/LabSettingsBlock.kt")
        ).first { it.exists() }.readText()
        assertTrue(src.contains("fun LabSettingsBlock() = Unit"))
    }
}
