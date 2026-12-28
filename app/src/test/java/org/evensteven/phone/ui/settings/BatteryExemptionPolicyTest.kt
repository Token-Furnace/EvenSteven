package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BatteryExemptionPolicyTest {

    @Test
    fun `declared permission and direct dialog resolvable chooses direct dialog`() {
        assertEquals(
            BatteryExemptionTarget.DIRECT_DIALOG,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = true,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `declared permission but direct not resolvable falls back to general list`() {
        assertEquals(
            BatteryExemptionTarget.GENERAL_LIST,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = false,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `no declared permission never chooses direct dialog`() {
        assertEquals(
            BatteryExemptionTarget.GENERAL_LIST,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = false,
                directResolvable = true,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `nothing resolvable falls back to app details`() {
        assertEquals(
            BatteryExemptionTarget.APP_DETAILS,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = false,
                listResolvable = false,
            ),
        )
        assertEquals(
            BatteryExemptionTarget.APP_DETAILS,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = false,
                directResolvable = true,
                listResolvable = false,
            ),
        )
    }

    private fun ask(
        saved: Boolean = true,
        enabled: Boolean = true,
        wasEnabled: Boolean = false,
        exempt: Boolean = false,
        asked: Boolean = false,
    ) = BatteryExemptionPolicy.shouldAsk(saved, enabled, wasEnabled, exempt, asked)

    @Test
    fun `asks after a save that first enables a line`() = assertTrue(ask())

    @Test
    fun `a refused save does not use up the question`() = assertFalse(ask(saved = false))

    @Test
    fun `does not ask for a disabled or already enabled line, when exempt, or twice`() {
        assertFalse(ask(enabled = false))
        assertFalse(ask(wasEnabled = true))
        assertFalse(ask(exempt = true))
        assertFalse(ask(asked = true))
    }

    /** The real backup and restore: BatteryExemptionBackupInstrumentedTest. */
    @Test
    fun `the answer is neither backed up nor taken from a backup`() {
        val file = listOf(File("src/main/java"), File("app/src/main/java")).first(File::isDirectory)
            .resolve("org/evensteven/phone/data/SettingsRepository.kt")
        val keys = file.readText().substringAfter("DEVICE_ONLY_KEYS = setOf(").substringBefore("\n        )")
        assertTrue(keys.contains("KEY_BATTERY_EXEMPTION_ASKED,"))
    }
}
