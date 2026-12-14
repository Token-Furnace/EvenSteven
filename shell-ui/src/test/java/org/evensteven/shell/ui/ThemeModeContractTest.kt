package org.evensteven.shell.ui

import org.evensteven.phone.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the pure, device-free part of the shell theme contract.
 *
 * These tests deliberately do NOT re-implement production logic: the theme
 * names below are the *persisted* SharedPreferences values written by
 * ShellPreferences (``mode.name``), so renaming or reordering an enum entry
 * is a real storage-breaking regression that this test catches. Resolution
 * of SYSTEM against the platform dark setting lives inside the
 * ``EvenStevenTheme`` composable and is covered by the source-contract suite
 * (``scripts/test_shell_ui_contract.py``), because it cannot run on a plain
 * JVM without a Compose runtime / Android framework.
 */
class ThemeModeContractTest {

    @Test
    fun themeMode_hasExactlyTheFourContractValues() {
        assertEquals(
            listOf("SYSTEM", "LIGHT", "DARK", "OLED_BLACK"),
            ThemeMode.entries.map { it.name }
        )
    }

    @Test
    fun themeMode_persistedNamesRoundTripThroughValueOf() {
        // ShellPreferences stores ThemeMode.name and reads it back with
        // ThemeMode.valueOf(...); every stored value must parse back to itself.
        for (mode in ThemeMode.entries) {
            assertEquals(mode, ThemeMode.valueOf(mode.name))
        }
    }

    @Test
    fun themeMode_systemIsFirstAndDefaultNamedEntry() {
        // SYSTEM is the contract default (EvenStevenTheme default parameter
        // and ShellPreferences fallback). It must remain the first entry so
        // ordinal-based UI (e.g. radio lists) cannot silently drift.
        assertEquals(ThemeMode.SYSTEM, ThemeMode.entries.first())
        assertEquals("SYSTEM", ThemeMode.SYSTEM.name)
    }

    @Test
    fun themeMode_storageNamesAreStable() {
        // Exact persisted strings in the shared `evensteven_settings` /
        // `theme_mode` preferences file shared with :app.
        assertEquals("SYSTEM", ThemeMode.SYSTEM.name)
        assertEquals("LIGHT", ThemeMode.LIGHT.name)
        assertEquals("DARK", ThemeMode.DARK.name)
        assertEquals("OLED_BLACK", ThemeMode.OLED_BLACK.name)
    }

    @Test
    fun themeMode_unknownStoredNameDoesNotParse() {
        // Documents why ShellPreferences must wrap valueOf in a fallback:
        // an unknown/garbage stored string throws and must become SYSTEM.
        val parsed = runCatching { ThemeMode.valueOf("NEON") }
        assertTrue(parsed.isFailure)
    }
}
