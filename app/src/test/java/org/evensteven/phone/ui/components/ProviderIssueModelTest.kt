package org.evensteven.phone.ui.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PROVIDER-REJECT consolidated: catalogue parsing/lookup and support-message
 * template filling are pure; these pins run host-side with no Android runtime.
 * The catalogue fixture is the shipped app/src/main/assets/provider_issues.json
 * (byte-identical copy of docs/provider-issues/provider-issues.json, read as a
 * file, precedent InCallLandscapeIncomingTest).
 */
class ProviderIssueModelTest {

    private val catalogue: String = listOf(
        File("src/main/assets/provider_issues.json"),
        File("app/src/main/assets/provider_issues.json")
    ).first { it.exists() }.readText()

    private val issues: List<ProviderIssue> = parseProviderIssues(catalogue)

    @Test
    fun catalogueParsesAllRows() {
        assertEquals(5, issues.size)
        val video = issues.firstOrNull { it.id == "provider.voipms.video-not-carried" }
        assertNotNull(video)
        assertEquals("voip.ms", video?.provider)
        assertEquals(listOf("dialpad-video-button", "incall-video-tile"), video?.whereShows)
        // exactWords byte-exact, never translated
        assertEquals(listOf("SIP/2.0 488 Not acceptable here", "Server: voip.ms"), video?.exactWords)
        // results-page section anchor (docs/provider-results/voipms.md ### Video)
        assertEquals("video", video?.resultsPageAnchor)
    }

    @Test
    fun catalogueLookupMissingIdHandled() {
        assertNull(providerIssueById(issues, "provider.voipms.does-not-exist"))
        assertNull(providerIssueById(emptyList(), "provider.voipms.video-not-carried"))
        assertNotNull(providerIssueById(issues, "provider.voipms.video-not-carried"))
    }

    @Test
    fun tokenRouteRowPresentWithInterimWording() {
        val row = providerIssueById(issues, "provider.voipms.token-route-switch-off")
        assertNotNull(row)
        assertEquals("voip.ms", row?.provider)
        assertEquals(listOf("message-failed-bubble"), row?.whereShows)
        assertNull(row?.resultsPageAnchor)
        assertTrue(row?.plainText?.contains("3CX messaging setting") == true)
    }

    @Test
    fun templateFillingReplacesPlaceholdersAndKeepsProviderFromRow() {
        val video = providerIssueById(issues, "provider.voipms.video-not-carried")!!
        val fill = ProviderIssueFill(
            whatIdid = "video call",
            expected = "the call to connect with video",
            exactlyHappened = "voip.ms refused the call before it rang",
            exactError = "SIP/2.0 488 Not acceptable here (Server: voip.ms)",
            callIdTimeUtc = "SIP Call-ID 5y0BHHpWhX, 2026-12-19 12:33:57 UTC",
            myNumber = "+15550100",
            otherNumber = "+15550101"
        )
        val filled = fillSupportMessage(video, fill)
        assertTrue(filled.contains("I placed a video call from my voip.ms account."))
        assertTrue(filled.contains("voip.ms answered: SIP/2.0 488 Not acceptable here (Server: voip.ms)"))
        assertTrue(filled.contains("Call id / time (UTC): SIP Call-ID 5y0BHHpWhX, 2026-12-19 12:33:57 UTC"))
        assertTrue(filled.contains("My number: +15550100"))
        assertTrue(filled.contains("other number: +15550101"))
        assertTrue(filled.contains("Please support video on voip.ms, or pass video media between sub-accounts."))
        // {provider} filled from the row so the template stays provider-neutral
        assertFalse(filled.contains("{provider}"))
    }

    @Test
    fun aPartWithoutItsValueIsLeftOut() {
        val video = providerIssueById(issues, "provider.voipms.video-not-carried")!!
        assertEquals(
            "other number: +15550101\nPlease support video on voip.ms, or pass video media between sub-accounts.",
            fillSupportMessage(video, ProviderIssueFill(otherNumber = "+15550101"))
        )
        for (issue in issues) assertFalse(issue.id, fillSupportMessage(issue, ProviderIssueFill()).contains('{'))
    }

    @Test
    fun providerWordsWithBracesOrDollarsStayUnchanged() {
        val token = providerIssueById(issues, "provider.voipms.token-route-switch-off")!!
        val words = "{\"error\": \"{provider}\"} costs $1 — no. Sorry"
        assertTrue(fillSupportMessage(token, ProviderIssueFill(exactError = words)).contains("voip.ms answered: $words\n"))
    }

    @Test
    fun alreadyFinalSupportTextWithBracesIsNotMangledByFill() {
        val prebuilt = ProviderIssue(
            id = "x", provider = "acme", whereShows = emptyList(), plainText = "p",
            exactWords = emptyList(),
            supportMessage = "status: {\"error\": \"carrier says no\"} Number cannot receive texts.",
            resultsPageAnchor = null, triggerWhen = "", fallbackNote = ""
        )
        val filled = fillSupportMessage(prebuilt, ProviderIssueFill())
        assertTrue(filled, filled.contains("{\"error\": \"carrier says no\"}"))
        assertTrue(filled, filled.contains("Number cannot receive texts."))
    }

    @Test
    fun callRefusalMatchesCodeAndPhraseShownApart() {
        val refused = providerIssueById(issues, "call_refused")!!.copy(exactWords = listOf("488 Not Acceptable Here"))
        assertTrue(refusalWordsShown(refused, "SIP 488 Not Acceptable Here")) // dialog: code, then phrase
        assertTrue(refusalWordsShown(refused, "SIP 488 · Q.850 88 Not Acceptable Here"))
        assertTrue(refusalWordsShown(refused, "Call failed (SIP 488): Not Acceptable Here")) // banner
        assertFalse(refusalWordsShown(refused, "Call failed (SIP 486): Busy Here"))
        assertFalse(refusalWordsShown(refused, "Call failed (SIP 486): Not Acceptable Here"))
        assertTrue(refusalWordsShown(refused.copy(exactWords = listOf("488")), "SIP 488"))
        assertFalse(refusalWordsShown(refused.copy(exactWords = emptyList()), "SIP 488"))
    }

    @Test
    fun callRefusalMatchesWhenShownIsABoundedRewrittenCopy() {
        val refused = providerIssueById(issues, "call_refused")!!.copy(exactWords = listOf("488 Not Acceptable Here"))
        assertTrue(refusalWordsShown(refused, "SIP 488  Not   Acceptable   Here")) // collapsed whitespace
        assertTrue(refusalWordsShown(refused, "SIP 488 Not Acceptable Here ")) // trailing space in shown
        // exact words with control chars / leading space still match bounded display
        val padded = providerIssueById(issues, "call_refused")!!.copy(exactWords = listOf(" 488 Not Acceptable Here"))
        assertTrue(refusalWordsShown(padded, "SIP 488 Not Acceptable Here"))
        val withTab = providerIssueById(issues, "call_refused")!!.copy(exactWords = listOf("488 Not\tAcceptable\nHere"))
        assertTrue(refusalWordsShown(withTab, "SIP 488 Not Acceptable Here"))
        // A phrase longer than the 120-point display bound: the shown copy is the
        // bounded phrase behind a prefix, the exact words keep the whole phrase.
        val longPhrase = "Not Acceptable Here " + "y".repeat(130)
        val longRefused = providerIssueById(issues, "call_refused")!!.copy(exactWords = listOf("488 $longPhrase"))
        val boundedShown = longPhrase.take(120)
        assertTrue(refusalWordsShown(longRefused, "SIP 488 $boundedShown"))
        assertTrue(refusalWordsShown(longRefused, "Call failed (SIP 488): $boundedShown"))
        assertFalse(refusalWordsShown(longRefused, "SIP 488 ${longPhrase.take(119)}z"))
    }

    @Test
    fun templateFillingNoSecrets() {
        val video = providerIssueById(issues, "provider.voipms.video-not-carried")!!
        val filled = fillSupportMessage(
            video,
            ProviderIssueFill(whatIdid = "a video call", myNumber = "+15550100", otherNumber = "+15550101")
        )
        // no credentials, tokens or EvenSteven internals in the customer message
        listOf("token", "password", "Bearer", "api_key", "secret").forEach { secret ->
            assertFalse("leaked $secret", filled.contains(secret, ignoreCase = true))
        }
    }

    @Test
    fun resultsUrlUsesSlugAndAnchor() {
        val video = providerIssueById(issues, "provider.voipms.video-not-carried")!!
        assertEquals("voipms", providerResultsSlug("voip.ms"))
        assertEquals(
            "https://github.com/Token-Furnace/EvenSteven/blob/main/docs/provider-results/voipms.md#video",
            providerResultsUrl(video)
        )
        val token = providerIssueById(issues, "provider.voipms.token-route-switch-off")!!
        assertNull(providerResultsUrl(token))
    }
}
