package org.evensteven.phone.spamlist

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #958 attestation pins (ES-958-ATTEST22): the terms confirm is a single
 * explicit self-attestation action. Opening the publisher link is optional
 * and must never gate the accept button; no download path may bypass it.
 * Source-pin style, like the other wiring tests (the composable itself
 * needs Android services).
 */
class SettingsSpamListsAttestationTest {

    private fun mainFile(relative: String): String = listOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
        File("../app/src/main/$relative")
    ).first { it.exists() }.readText()

    private fun sectionSource(): String =
        mainFile("java/org/evensteven/phone/ui/settings/SettingsSpamListsSection.kt")

    @Test
    fun acceptButtonIsNotGatedOnOpeningTheTermsLink() {
        val source = sectionSource()
        assertFalse(
            "confirm must not require opening the publisher link first",
            source.contains("enabled = opened")
        )
        assertTrue(source.contains("spam_list_accept"))
        assertTrue(source.contains("spam_list_open_terms"))
    }

    @Test
    fun acceptCopySelfAttestsTheWebsiteVisitAndTheTerms() {
        val strings = mainFile("res/values/strings.xml")
        // Short button label; the full attestation sentence lives in the body.
        assertTrue(strings.contains("<string name=\"spam_list_accept\">Accept &amp; install</string>"))
        assertTrue(
            strings.contains(
                "By tapping Accept &amp; install, you confirm that you visited the publisher’s website " +
                    "and accept its terms. " +
                    "EvenSteven will download the list to this phone."
            )
        )
    }

    @Test
    fun attestationSentenceSitsImmediatelyAboveConfirmButton() {
        val source = sectionSource()
        val attestAt = source.indexOf("spam_list_terms_attest")
        val confirmAt = source.indexOf("spam_list_accept")
        assertTrue(attestAt >= 0 && confirmAt > attestAt)
    }

    @Test
    fun rowSaysScreeningIsOffBeforeItSaysBlocked() {
        val source = sectionSource()
        assertTrue(source.contains("SubscribedList(list, canAdd,"))
        val off = source.indexOf("!screeningOn ->")
        assertTrue(off >= 0 && off < source.indexOf("R.string.spam_list_blocks"))
    }

    @Test
    fun cellularWarningIsLookedUpOffTheMainThreadBehindTheGate() {
        val manager = mainFile("java/org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(manager.contains("phase == CallPhase.INCOMING && presentation.allowLookup"))
        val lookup = manager.substringAfter("private fun spamWarningFor(").substringBefore("private fun lookupContact(")
        val background = lookup.indexOf("lookupScope.launch")
        assertTrue(lookup.contains("spamWarnings.resolve(call, number)"))
        assertTrue(background >= 0 && background < lookup.indexOf("spamWarning(context, number, "))
    }

    @Test
    fun noDownloadCallSiteOutsideTheAcceptPathInSection() {
        val source = sectionSource()
        // The section composable must not fetch itself: add/refresh live in
        // the host's onAccept lambda, never in TermsStep or dismiss paths.
        assertFalse(source.contains(".download("))
        assertFalse(source.contains("fetch("))
    }
}
