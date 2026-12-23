package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #984: the captions engine-row status never reads "Automatic: Automatic".
 *
 * Host source guard in the SipAccountDeleteConfirmGuardTest pattern: the
 * verdict branch needs [CaptionsEngineFacts], and the rendered row/picker
 * lives in androidTest (CaptionsSettingsUiTest).
 */
class SettingsCaptionsAutoResolvedGuardTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt")
    ).first { it.exists() }.readText()

    @Test
    fun autoResolvedBranchNeverSuffixesTheAutomaticLabel() {
        val branch = source.substringAfter("private fun captionsEngineStatusText(").substringAfter("CaptionsEngineVerdict.Available ->")
        val beforeSuffix = branch.substringBefore("R.string.captions_engine_auto_resolved")
        assertTrue(
            "AUTO resolution must show the plain label before any ': <engine>' suffix",
            beforeSuffix.contains("resolved == CaptionsEngine.AUTO")
        )
        assertTrue(
            "the plain AUTO label must be the fallback, not the suffixed resource",
            beforeSuffix.contains("R.string.captions_engine_auto")
        )
    }

    @Test
    fun autoResolvedHasExactlyOneSuffixSite() {
        assertEquals(
            "exactly one auto_resolved suffix site may exist",
            1,
            source.split("R.string.captions_engine_auto_resolved").size - 1
        )
    }
}
