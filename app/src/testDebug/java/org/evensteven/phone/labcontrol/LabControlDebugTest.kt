package org.evensteven.phone.labcontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Debug wiring (testDebugUnitTest only): the real remote-control classes
 * are present and the provisioning marker arms [LabControl.isEnabled],
 * exactly as before the release split. The smsRoleProofDebug variant
 * shares this wiring (it is a debug build type).
 */
class LabControlDebugTest {

    private val presentClasses = listOf(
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
    )

    @Test
    fun remoteControlClassesPresentOnDebugClasspath() {
        for (name in presentClasses) {
            // Loading must succeed; a missing class fails here with
            // ClassNotFoundException naming the absent class.
            Class.forName(name)
        }
    }

    @Test
    fun deletedSeamsStayAbsentInDebugToo() {
        // The former :ui seams and appseam impls were deleted outright
        // (debug settings block uses the holder directly).
        for (name in listOf(
            "org.evensteven.phone.ui.seam.RemoteControlKillSwitch",
            "org.evensteven.phone.ui.seam.RemoteControlSessionSeam",
            "org.evensteven.phone.appseam.AppSeamRemoteControlKillSwitch",
            "org.evensteven.phone.appseam.AppSeamRemoteControlSession",
        )) {
            assertThrows("expected absent everywhere: $name", ClassNotFoundException::class.java) {
                Class.forName(name)
            }
        }
    }

    @Test
    fun provisioningMarkerArmsIsEnabledInDebug() {
        val dir = Files.createTempDirectory("labcontrol-debug").toFile()
        assertFalse(LabControl.isEnabled(dir))
        val markerDir = File(dir, "remote-control").apply { mkdirs() }
        File(markerDir, "enabled").writeBytes(byteArrayOf(101, 110, 97, 98, 108, 101, 100, 10))
        assertTrue(LabControl.isEnabled(dir))
    }
}
