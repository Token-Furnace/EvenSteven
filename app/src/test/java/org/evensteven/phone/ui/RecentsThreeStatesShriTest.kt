package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1521 Shri final three states (recents-three-states-shri):
 * - LOADING shows "Loading call history" and nothing actionable: no buttons,
 *   no More info.
 * - FAILED shows "Call history could not be read"; See more info / the exact
 *   technical reason appear only when the repository captured one, already
 *   filtered so it carries no name, number or call detail. With no reason,
 *   both the button and More info are absent.
 * - not the phone app with no rows is a plain list text with the approved
 *   wording, not a popup, button or notification.
 */
class RecentsThreeStatesShriTest {

    private fun source(path: String): String =
        listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    private val tab = source("src/main/java/org/evensteven/phone/ui/RecentsTab.kt")
    private val main = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    private val repository =
        source("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt")
    private val store = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
    private val values = source("src/main/res/values/strings.xml")

    private fun emptyArea(): String =
        tab.substringAfter("if (logs.isEmpty()) {").substringBefore("} else {")

    private fun regexValue(xml: String, name: String): String =
        Regex("""<string name="$name">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)!!.groupValues[1]

    @Test
    fun loadingStateHasNoButtonsAndNoMoreInfo() {
        val loading = emptyArea()
            .substringBefore("readState == RecentsReadState.FAILED")
        assertFalse("loading must not offer See more info", loading.contains("recents_read_error_more"))
        assertFalse("loading must not contain an action", Regex("onClick\\s*=").containsMatchIn(loading))
        assertTrue(loading.contains("RecentsStateLoading()"))
        assertTrue(tab.contains("Modifier.testTag(\"recents_loading\")"))
        assertTrue(tab.contains("R.string.recents_loading_title"))

        val composable = tab.substringAfter("private fun RecentsStateLoading()")
            .substringBefore("/**\n * #1296")
        assertFalse("the loading state itself has no action", Regex("onClick\\s*=").containsMatchIn(composable))
        assertFalse("the loading state itself has no More info", composable.contains("recents_read_error_more"))
    }

    @Test
    fun failedReadShowsErrorAndOffersMoreInfoOnlyWithAReason() {
        val failed = emptyArea()
            .substringAfter("readState == RecentsReadState.FAILED -> Text(")
        assertTrue(failed.contains("R.string.recents_read_error"))
        assertTrue(failed.contains("readErrorReason != null"))
        assertTrue(failed.contains("recents_read_error_more"))
        assertTrue(failed.contains("recents_read_error_detail"))
        assertTrue(failed.contains("text = readErrorReason"))

        val guardStart = failed.indexOf("readState == RecentsReadState.FAILED && readErrorReason != null")
        assertTrue("the affordance must be gated on the captured reason", guardStart >= 0)
        val guard = failed.substring(guardStart)
        assertTrue(guard.contains("recents_read_error_more"))
        assertTrue(guard.contains("recents_read_error_detail"))
    }

    @Test
    fun noTechnicalReasonLeavesOutBothSeeMoreInfoAndMoreInfo() {
        assertTrue(tab.contains("readState == RecentsReadState.FAILED && readErrorReason != null"))
        assertFalse(tab.contains("readState == RecentsReadState.FAILED -> {"))

        val failed = emptyArea()
            .substringAfter("readState == RecentsReadState.FAILED -> Text(")
        val guardStart = failed.indexOf("readState == RecentsReadState.FAILED && readErrorReason != null")
        assertTrue(guardStart > 0)
        val before = failed.substring(0, guardStart)
        assertFalse("no See more info without a reason", before.contains("recents_read_error_more"))
        assertFalse("no More info without a reason", before.contains("recents_read_error_detail"))
        assertFalse("no dialog without a reason", before.contains("AlertDialog"))
    }

    @Test
    fun technicalReasonIsCapturedAndFilteredBeforeExposure() {
        assertTrue(repository.contains("_callLogsReadError"))
        assertTrue(repository.contains("val callLogsReadError: StateFlow<String?>"))
        assertTrue(repository.contains("sanitisedReadError(readError)"))
        assertTrue(repository.contains("sanitisedReadError(store.loadReason)"))
        assertTrue(repository.contains("phoneNumberLike"))
        assertTrue(repository.contains("emailLike"))
        assertTrue(repository.contains("return null to (e.message ?: e.javaClass.simpleName)"))
        assertTrue(store.contains("lastLoadReason"))
        assertTrue(store.contains("load.reason"))
        assertTrue(
            repository.contains(
                "Log.w(TAG, \"call history read failed: \${readError ?: \"unknown\"}\")"
            )
        )
        // The raw exception never reaches the UI flow: only the filtered value is published.
        assertFalse(repository.contains("_callLogsReadError.value = readError"))
    }

    @Test
    fun roleNoteIsPlainListTextWithApprovedWordingAndNoPopup() {
        assertEquals(
            "This phone calls show here when EvenSteven is your default phone app",
            regexValue(values, "recents_no_phone_app")
        )
        assertFalse(values.contains("Make EvenSteven your phone app"))
        assertTrue(
            main.contains(
                "noCallAccessNote = if (!isDefaultDialer) R.string.recents_no_phone_app else null"
            )
        )
        assertTrue(
            main.contains(
                "val callLogsReadError by app.callLogRepository.callLogsReadError.collectAsState()"
            )
        )
        assertTrue(main.contains("readErrorReason = callLogsReadError,"))
        val noteBranch = emptyArea()
            .substringAfter("callAccessNote != null -> Text(")
            .substringBefore("else -> Text(")
        assertTrue(noteBranch.contains("text = stringResource(callAccessNote)"))
        assertFalse("the role note must not be a button", Regex("onClick\\s*=").containsMatchIn(noteBranch))
        assertFalse("the role note must not open a dialog", noteBranch.contains("AlertDialog"))
        assertFalse("the role note must not post a notification", Regex("notify|Notification").containsMatchIn(noteBranch))
    }

    @Test
    fun translationsKeepThe19LocaleInventory() {
        for (folder in localeFolders) {
            val strings = source("src/main/res/$folder/strings.xml")
            assertTrue(folder, strings.contains("name=\"recents_no_phone_app\""))
            assertTrue(folder, strings.contains("name=\"recents_loading_title\""))
            assertTrue(folder, strings.contains("name=\"recents_read_error\""))
            assertTrue(folder, strings.contains("name=\"recents_read_error_more\""))
        }
        assertEquals("See more info", regexValue(values, "recents_read_error_more"))
    }

    private val localeFolders = listOf(
        "values", "values-ar", "values-be", "values-de", "values-es", "values-et",
        "values-fa", "values-fi", "values-iw", "values-ja", "values-lt", "values-lv",
        "values-ru", "values-ug", "values-uk", "values-zh-rCN", "values-zh-rHK",
        "values-zh-rSG", "values-zh-rTW"
    )
}