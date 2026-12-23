package org.evensteven.phone.labcontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Release wiring (testReleaseUnitTest only): no remote-control server,
 * session manager, key store/loader or wire class is on the classpath,
 * and a provisioning marker left behind by a debug build on an upgraded
 * phone has no effect.
 */
class LabControlReleaseTest {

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
        // Deleted outright in both variants (debug settings block talks
        // to the debug holder directly; nothing resurrects them).
        "org.evensteven.phone.ui.seam.RemoteControlKillSwitch",
        "org.evensteven.phone.ui.seam.RemoteControlSessionSeam",
        "org.evensteven.phone.appseam.AppSeamRemoteControlKillSwitch",
        "org.evensteven.phone.appseam.AppSeamRemoteControlSession",
    )

    @Test
    fun remoteControlClassesAbsentOnReleaseClasspath() {
        for (name in absentClasses) {
            assertThrows("expected absent in release: $name", ClassNotFoundException::class.java) {
                Class.forName(name)
            }
        }
    }

    @Test
    fun leftoverEnabledMarkerHasNoEffectInRelease() {
        val dir = Files.createTempDirectory("labcontrol-release").toFile()
        val markerDir = File(dir, "remote-control").apply { mkdirs() }
        File(markerDir, "enabled").writeBytes(byteArrayOf(101, 110, 97, 98, 108, 101, 100, 10))
        assertFalse(LabControl.isEnabled(dir))
        assertFalse(LabControl.isLabDispatch())
    }
}
