package org.evensteven.phone.ui

import java.io.File
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.scamcheck.ScamCallCheck
import org.evensteven.phone.ui.messages.MessageItemUi
import org.evensteven.phone.ui.messages.MessageStatusKind
import org.evensteven.phone.ui.messages.scamCallCheckReportDigits as messageReportDigits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ES958-PRIV audit958-24 negative pins for the manual report-number flow
 * (calls recents/history entry point): the URL builder rejects every hostile
 * digits class hard, the built URL carries sender digits ONLY (canary in the
 * call's name/line/metadata never reaches it) and the opener carries no extras
 * or fallback channel. Made-up 555-pattern numbers only.
 */
class ReportUrlHostileNegativeTest {

    private fun record(
        direction: CallDirection = CallDirection.INCOMING,
        remoteNumber: String = "+12015550123",
        remoteName: String = "",
        lineLabel: String = "SIM",
        timestampMs: Long = 0L
    ) = UnifiedCallRecord(
        uniqueKey = "test",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = lineLabel,
        remoteNumber = remoteNumber,
        remoteName = remoteName,
        direction = direction,
        timestampMs = timestampMs,
        durationSec = 0L
    )

    // ------------------------------------------------------- URL builder direct

    @Test
    fun reportUrlRejectsEveryHostileClassHard() {
        val hostile = listOf(
            "", " ", "\n", "\r\n", "\t", "\u0000", "\u0001",
            "12025550143&x=1", "12025550143#frag", "12025550143?x=1", "12025550143=1",
            "+12025550143", "++12025550143", " 12025550143", "12025550143 ",
            "١٢٠٢٥٥٥٠١٤٣", "１２３４５６７８", "12025550143😀", "12025550143​",
            "../admin", "//evil.example/x", "12025550143/../../evil",
            "12025550143%2f%2fevil.example", "12025550143;evil", "12025550143,evil",
            "12025550143:evil", "12025550143@evil.example", "12<script>alert(1)</script>",
            "1".repeat(10_000), "12025550143123456",
            "١٢٣٤٥٦٧٨٩٠١٢٣",
        )
        hostile.forEach { d ->
            try {
                ScamCallCheck.reportUrl(d)
                fail("hostile digits '$d' must throw, never build a URL")
            } catch (e: IllegalArgumentException) {
                // fail-closed: hard reject in the single-writer helper
            }
            assertNull("hostile digits '$d' must not build a URL", runCatching { ScamCallCheck.reportUrl(d) }.getOrNull())
        }
    }

    @Test
    fun reportUrlBoundaryDigitsOnlyShape() {
        assertEquals("https://scamcallcheck.com/number/12345678#report", ScamCallCheck.reportUrl("12345678"))
        assertEquals("https://scamcallcheck.com/number/123456789012345#report", ScamCallCheck.reportUrl("123456789012345"))
        assertTrue(Regex("^https://scamcallcheck\\.com/number/[0-9]{8,15}#report$").matches(ScamCallCheck.reportUrl("12015550123")))
    }

    // ------------------------------------------------- canary never in the URL

    /**
     * Raw allowlist pin at BOTH report entry points (recents call sheet and
     * SMS message action) plus the shared helpers: punctuation in
     * leading/inner/trailing positions, leading/trailing/inner controls
     * (tab, newline, NUL) and non-ASCII all reject before trim/normalization.
     */
    @Test
    fun hostileCharsAtReportBoundariesMustStayIneligible() {
        for (hostile in hostileNumbers()) {
            assertNull("recents '$hostile' must be ineligible", scamCallCheckReportDigits(record(remoteNumber = hostile), "US"))
            assertNull("sms '$hostile' must be ineligible", messageReportDigits(smsItem(remoteAddress = hostile), "US"))
            assertTrue("isNonDialable '$hostile' must reject raw", ScamCallCheck.isNonDialable(hostile))
            assertNull("canonical '$hostile' must reject raw", ScamCallCheck.canonicalInternationalDigits(hostile, "US"))
        }
    }

    @Test
    fun legitimateDialFormatsStayReportableAtBothReportEntryPoints() {
        for ((raw, home, expected) in legitimateFormats()) {
            assertFalse("isNonDialable '$raw'", ScamCallCheck.isNonDialable(raw))
            assertEquals("canonical '$raw'", expected, ScamCallCheck.canonicalInternationalDigits(raw, home))
            assertEquals("recents '$raw'", expected, scamCallCheckReportDigits(record(remoteNumber = raw), home))
            assertEquals("sms '$raw'", expected, messageReportDigits(smsItem(remoteAddress = raw), home))
            assertEquals(
                "url '$raw'",
                "https://scamcallcheck.com/number/$expected#report",
                ScamCallCheck.reportUrl(expected),
            )
        }
    }

    private fun smsItem(remoteAddress: String = "+12015550123") = MessageItemUi(
        stableKey = "k1",
        id = "id1",
        accountId = "carrier:1",
        remoteAddress = remoteAddress,
        body = "hello",
        isOutgoing = false,
        status = MessageStatusKind.RECEIVED,
        errorDetail = "",
        timestampMs = 0L
    )

    private val hostilePunctuation = listOf(
        "#", "*", ",", ";", "/", "&", "?", "=", "%",
        ":", "@", "|", "!", "\$", "^", "_", "~", "`", "\\", "\"", "'",
        "<", ">", "[", "]", "{", "}",
    )

    private fun hostileNumbers(): List<String> = buildList {
        addAll(listOf(
            "+1202555&0143", "+1202&5550143", "1202555014&3", "+12025550143&", "&+12025550143", "+&12025550143",
            "+1202=5550143", "+1202?5550143", "+1202%5550143",
            "+1202555014\n3", "+1202555014\t3", "+1202555014\u00003",
            "+12025550143😀", "+12025550143​",
            "+1202+5550143", "++12025550143", "1202+5550143", "+1202555014+3",
            " +1202+5550143", "  ++12025550143",
        ))
        for (symbol in hostilePunctuation + listOf("A", "p", "w")) {
            add("${symbol}12025550143")
            add("+1202${symbol}5550143")
            add("+12025550143${symbol}")
        }
        for (control in listOf("\t", "\n", "\r", "\u0000", "\u0001")) {
            add("${control}+12025550143")
            add("+1202555014${control}3")
            add("+12025550143${control}")
        }
        add("😀+12025550143")
        add("​+12025550143")
    }

    private fun legitimateFormats(): List<Triple<String, String?, String>> = listOf(
        Triple("+12025550143", "US", "12025550143"),
        Triple("2025550143", "US", "12025550143"),
        Triple("(202) 555-0143", "US", "12025550143"),
        Triple("202.555.0143", "US", "12025550143"),
        Triple("1 (202) 555-0143", "US", "12025550143"),
        Triple("+1 (202) 555-0143", "US", "12025550143"),
        Triple("+1-202-555-0143", "US", "12025550143"),
        Triple("  +12025550143  ", "US", "12025550143"),
        Triple("  +1 (202) 555-0143  ", "US", "12025550143"),
        Triple("+44 20 7123 4567", "GB", "442071234567"),
        Triple("00442071234567", "GB", "442071234567"),
    )

    /**
     * Inner/repeated '+' is not a legitimate dial prefix and must never
     * collapse into an eligible report URL.
     */
    @Test
    fun innerPlusMustNotCollapseIntoEligibleReport() {
        for (hostile in listOf("+1202+5550143", "++12025550143", "1202+5550143", "+1202555014+3")) {
            assertNull("inner-plus '$hostile' must stay ineligible", scamCallCheckReportDigits(record(remoteNumber = hostile), "US"))
        }
    }

    @Test
    fun canaryInNameLineAndMetadataNeverReachesTheReportUrl() {
        val canary = "CANARY-SECRET-95824"
        val rec = record(remoteNumber = "+12015550123", remoteName = canary, lineLabel = canary, timestampMs = 95824L)
        val digits = scamCallCheckReportDigits(rec, "US")
        assertEquals("12015550123", digits)
        val url = ScamCallCheck.reportUrl(digits!!)
        assertFalse("URL must not carry the call name canary", url.contains(canary))
        assertFalse("URL must not carry the line label canary", url.contains("CANARY"))
        assertTrue(Regex("^https://scamcallcheck\\.com/number/[0-9]{8,15}#report$").matches(url))
        assertEquals("https://scamcallcheck.com/number/12015550123#report", url)
    }

    @Test
    fun canaryInBodyShapedRemoteNumberStillDigitsOnly() {
        // a remoteNumber that is not digits-only must never reach the template
        for (hostile in listOf("CANARY 12015550123", "12015550123 CANARY", "<script>CANARY</script>")) {
            assertNull("hostile number '$hostile' must be ineligible", scamCallCheckReportDigits(record(remoteNumber = hostile), "US"))
        }
    }

    // ------------------------------------------------- opener carries nothing else

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun reportOpenersCarryNoExtrasNoFallbackChannel() {
        val card = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
        val openCard = card.substringAfter("private fun openScamCallCheckReport").substringBefore("\n@Composable")
        assertTrue(openCard.contains("Intent(Intent.ACTION_VIEW, Uri.parse(url))"))
        assertFalse("report open must carry no extras", openCard.contains("putExtra"))
        assertFalse("report open must not fall back to share/post", openCard.contains("ACTION_SEND"))
        assertFalse("report open must not fall back to a post", openCard.contains("ACTION_SENDTO"))
        val tab = source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
        val openTab = tab.substringAfter("private fun openScamCallCheckReport").substringBefore("\n@Composable")
        assertTrue(openTab.contains("Intent(Intent.ACTION_VIEW, Uri.parse(url))"))
        assertFalse("sms report open must carry no extras", openTab.contains("putExtra"))
        assertFalse("sms report open must not share", openTab.contains("ACTION_SEND"))
        assertFalse("sms report open must not post", openTab.contains("ACTION_SENDTO"))
        val conv = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        val confirm = conv.substringAfter("private fun ReportScamCallCheckDialog").substringBefore("\n@Composable")
        assertTrue(confirm.contains("onOpen"))
        assertTrue(confirm.contains("onDismiss"))
        assertFalse("confirm dialog must not submit", confirm.contains("submitReport"))
        assertFalse("confirm dialog must not POST", confirm.contains("\"POST\""))
        assertFalse("confirm dialog must not network", confirm.contains("HttpURLConnection"))
    }

    @Test
    fun disclosureBeforeEgressPins() {
        val conv = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        assertTrue(conv.contains("showReportConfirm"))
        assertTrue(conv.contains("messages_report_open"))
        assertTrue(conv.contains("messages_report_cancel"))
        val card = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
        assertTrue(card.contains("showReportDialog"))
        assertTrue(card.contains("recents_call_card_report_open"))
        assertTrue(card.contains("recents_call_card_report_cancel"))
        // the confirm dialog opens only through its confirm button, never directly
        assertTrue(conv.contains("onReport(reportUrl)"))
        assertTrue(conv.contains(".testTag(\"messages_report_open\")"))
        assertTrue(card.contains(".testTag(\"recents_call_card_report_open\")"))
        // cancel dismisses without opening the report page
        assertTrue(conv.contains(".testTag(\"messages_report_cancel\")"))
        assertTrue(card.contains(".testTag(\"recents_call_card_report_cancel\")"))
        // the report flow stores nothing: no draft store in any report surface
        assertFalse(conv.contains("ReportDraftStore"))
        assertFalse(card.contains("ReportDraftStore"))
        assertFalse(source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt").contains("ReportDraftStore"))
    }
}
