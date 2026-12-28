package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-level wiring checks for the default-dialer refusal state and Lines sheet card. */
class RoleRefusedWiringTest {
    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun roleResultCallbackPassesRefusedCancelledAndGrantedStateToLinesEntry() {
        val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        assertTrue(main.contains("rememberLauncherForActivityResult("))
        assertTrue(main.contains("defaultDialerReturnedResult = roleResultLabel(code)"))
        assertTrue(main.contains("if (roleStillAbsent) {\n            defaultDialerRoleRefused = true"))
        assertTrue(main.contains("} else {\n            defaultDialerRoleRefused = false"))
        assertTrue(main.contains("roleRefused = defaultDialerRoleRefused"))
        assertTrue(main.contains("roleRefusedResult = defaultDialerReturnedResult"))
        assertTrue(main.contains("onDismissRoleRefused = { dismissRoleRefusedCard = true }"))
    }

    @Test
    fun linesAndSettingsSheetShowsRoleRefusedCardWhenStateIsActive() {
        val sheet = source("src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt")
        assertTrue(sheet.contains("if (roleRefused && !isDefaultDialer && !dismissRoleRefused)"))
        assertTrue(sheet.contains("RoleRefusedCard("))
        assertTrue(sheet.contains("returnedResult = roleRefusedResult"))
        assertTrue(sheet.contains("onDismiss = onDismissRoleRefused"))
    }
}
