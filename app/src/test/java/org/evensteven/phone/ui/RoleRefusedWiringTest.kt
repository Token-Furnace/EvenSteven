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
    fun sharedCardUsesItsMoreInfoAndAppInfoClickActions() {
        val card = source("src/main/java/org/evensteven/phone/ui/RoleRefusedCard.kt")
        assertTrue(card.contains("titleRes: Int = R.string.role_refused_title"))
        assertTrue(card.contains("roleRefusedMoreInfoNextState(moreInfoOpen.value)"))
        assertTrue(card.contains("roleRefusedAppInfoUri(context.packageName)"))
        assertTrue(card.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(card.contains("context.startActivity(intent)"))
        assertTrue(card.contains("role_refused_more_info_result, returnedResult"))
        assertTrue(card.contains("role_refused_action_more_info"))
        assertTrue(card.contains("role_refused_action_app_info"))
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
