package org.evensteven.phone.labcontrol

import org.evensteven.feature.TailnetBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files

/**
 * Wiring shared by both variants: main-source callers only ever see the
 * neutral [LabControl] seam, and the release-shipped bridge surface has
 * no lab-relay entry point in either variant.
 */
class LabControlWiringTest {

    @Test
    fun seamIsNeutrallyNamedAndIdleOutsideDispatch() {
        assertEquals(
            "org.evensteven.phone.labcontrol.LabControl",
            LabControl::class.java.name,
        )
        assertFalse(LabControl.isLabDispatch())
    }

    @Test
    fun isEnabledFalseWhenMarkerDirMissing() {
        val dir = Files.createTempDirectory("labcontrol").toFile()
        assertFalse(LabControl.isEnabled(dir))
    }

    @Test
    fun tailnetBridgeHasNoLabRelayEntryPoint() {
        assertThrows(NoSuchMethodException::class.java) {
            TailnetBridge::class.java.getMethod(
                "ensureRemoteControlRelay",
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                String::class.java,
            )
        }
        assertThrows(NoSuchMethodException::class.java) {
            TailnetBridge::class.java.getMethod("stopRemoteControlRelay")
        }
    }
}
