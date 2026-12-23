package org.evensteven.phone.ui

import java.io.File
import org.evensteven.phone.scamcheck.ScamCallCheck
import org.evensteven.phone.ui.messages.MessageItemUi
import org.evensteven.phone.ui.messages.scamCallCheckReportDigits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 SLICE D tests: eligibility matrix for the manual 'Report to
 * ScamCallCheck' row on received incoming messages, trusted fixed template
 * construction with hostile digits rejected, link-safety pins, never-submit pin
 * and affordance assertions. Mock made-up numbers only (555-pattern); no real
 * caller numbers anywhere in tests/logs/outputs.
 */
class SmsReportActionTest {

    private fun item(
        isOutgoing: Boolean = false,
        remoteAddress: String = "+15552671000"
    ) = MessageItemUi(
        stableKey = "k1",
        id = "id1",
        accountId = "a",
        remoteAddress = remoteAddress,
        body = "hello",
        isOutgoing = isOutgoing,
        status = org.evensteven.phone.ui.messages.MessageStatusKind.RECEIVED,
        errorDetail = "",
        timestampMs = 0L
    )

    // ------------------------------------------------------------- eligibility

    @Test
    fun incomingNumericIsEligible() {
        assertEquals("15552671000", scamCallCheckReportDigits(item(), "US"))
    }

    @Test
    fun incomingNationalTenDigitsEligibleWithHomeCountry() {
        assertEquals(
            "15559876543",
            scamCallCheckReportDigits(item(remoteAddress = "5559876543"), "US")
        )
    }

    @Test
    fun incomingInternationalExplicitPlusEligible() {
        assertEquals(
            "445551234567",
            scamCallCheckReportDigits(item(remoteAddress = "+445551234567"), "GB")
        )
    }

    @Test
    fun blockedFolderIncomingMessageEligible() {
        // Blocked folder rows are incoming received messages; the report row
        // must render there even though showDelete=false (pure eligibility is
        // showDelete-independent; wiring pins the unconditional pass-through).
        assertEquals("15552671000", scamCallCheckReportDigits(item(), null))
    }

    @Test
    fun outgoingMessageDisabled() {
        assertNull(scamCallCheckReportDigits(item(isOutgoing = true), "US"))
    }

    @Test
    fun anonymousAddressSenderDisabled() {
        assertNull(
            scamCallCheckReportDigits(item(remoteAddress = "anonymous.invalid@sip.example"), "US")
        )
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "sip:555@sip.example"), "US"))
    }

    @Test
    fun withheldBlankSenderDisabled() {
        assertNull(scamCallCheckReportDigits(item(remoteAddress = ""), "US"))
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "   "), "US"))
    }

    @Test
    fun ambiguousTenDigitsWithoutHomeCountryDisabled() {
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "5559876543"), null))
    }

    @Test
    fun nonDialableLettersDisabled() {
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "555CALLNOW"), "US"))
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "555 123"), "US"))
    }

    @Test
    fun shortCodeDisabled() {
        assertNull(scamCallCheckReportDigits(item(remoteAddress = "54321"), "US"))
    }

    @Test
    fun emergencyCoresAndDialingVariantsDisabled() {
        for (sender in listOf("911", "112", "999", "000", "0911", "0112", "00112", "+1911", "1911")) {
            assertNull("emergency sender '$sender' must be disabled", scamCallCheckReportDigits(item(remoteAddress = sender), "US"))
        }
    }

    @Test
    fun hostileDigitStringsDisabled() {
        for (sender in listOf(
                "5555555555555555", // 16 digits
                "5555555",          // 7 digits
                "+1.2.3",
                "555 555 5555 x",
                "../admin",
                "<script>",
                "５５５５５５５５"    // non-ASCII digits
        )) {
            assertNull("hostile sender '$sender' must hide the action", scamCallCheckReportDigits(item(remoteAddress = sender), "US"))
        }
    }

    @Test
    fun boundariesEightAndFifteenDigitsAccepted() {
        assertEquals("44234567", scamCallCheckReportDigits(item(remoteAddress = "+44234567"), null))
        assertEquals(
            "441234567890123",
            scamCallCheckReportDigits(item(remoteAddress = "+441234567890123"), null)
        )
    }

    // ------------------------------------------------- trusted fixed template

    @Test
    fun templateConstructionCanonicalDigits() {
        assertEquals(
            "https://scamcallcheck.com/number/15552671000#report",
            ScamCallCheck.reportUrl("15552671000")
        )
        assertEquals(
            "https://scamcallcheck.com/number/12345678#report",
            ScamCallCheck.reportUrl("12345678")
        )
        assertEquals(
            "https://scamcallcheck.com/number/123456789012345#report",
            ScamCallCheck.reportUrl("123456789012345")
        )
    }

    @Test
    fun hostileDigitsNeverBuildUrl() {
        for (hostile in listOf("", " ", "+15552671000", "1555267100.5", "1234567", "1234567890123456",
                "15552671000/../admin", "15552671000#report", "555CALLNOW")) {
            assertThrows(IllegalArgumentException::class.java) {
                ScamCallCheck.reportUrl(hostile)
            }
        }
    }

    // ------------------------------------------------------------- source pins

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val conversationSource =
        source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
    private val tabSource =
        source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")

    @Test
    fun reportRowHasOwnDistinctTestTag() {
        assertTrue(
            conversationSource.contains(".testTag(\"messages_action_report_scamcallcheck\")")
        )
        assertTrue(conversationSource.contains(".testTag(\"messages_report_open\")"))
        assertTrue(conversationSource.contains(".testTag(\"messages_report_cancel\")"))
        assertFalse(
            "report testTag must differ from the block action tag",
            conversationSource.contains("messages_action_report_scamcallcheck_block")
        )
    }

    @Test
    fun reportRowIndependentOfShowDeleteBlockedFolderStillRenders() {
        // The report row must render in the Blocked folder where showDelete=false.
        assertTrue(conversationSource.contains("if (reportUrl != null && onReport != null)"))
        assertTrue(tabSource.contains("onReport = reportOpener"))
        assertFalse(tabSource.contains("onReport = if (isBlockedThread)"))
    }

    @Test
    fun incomingOnlyGating() {
        assertTrue(conversationSource.contains("if (item.isOutgoing) return null"))
    }

    @Test
    fun senderNumberOnlyNoMessageTextOrMetadata() {
        val funSrc = conversationSource.substringAfter("fun scamCallCheckReportDigits")
            .substringBefore("\n}")
        assertFalse("report eligibility must not read message body", funSrc.contains(".body"))
        assertFalse("report eligibility must not read metadata", funSrc.contains("timestampMs"))
        assertFalse("report eligibility must not read status", funSrc.contains(".status"))
    }

    @Test
    fun linkSafetyNeverResponseUrlsTrustedTemplateOnlyInHelper() {
        for (file in listOf(conversationSource, tabSource)) {
            assertFalse("must never use response links.contribute", file.contains("links.contribute"))
            assertFalse("must never use requestReviewOrRemoval", file.contains("requestReviewOrRemoval"))
            assertFalse("must never use methodology links", file.contains("methodologyUrl"))
            assertFalse("template prefix must not be duplicated in the slice", file.contains("https://scamcallcheck.com/number/"))
        }
        assertTrue("wiring opens via ACTION_VIEW intent", tabSource.contains("Intent(Intent.ACTION_VIEW, Uri.parse(url))"))
        assertTrue("browser intent flags NEW_TASK", tabSource.contains("addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)"))
        assertFalse("no embedded WebView in the report path", tabSource.contains("WebView"))
        assertFalse("no embedded WebView in the dialog", conversationSource.contains("WebView"))
    }

    @Test
    fun neverSubmitPinFormOpenOnlyNoNetworkCall() {
        for (file in listOf(conversationSource, tabSource)) {
            assertFalse("no HTTP client in the report path", file.contains("HttpURLConnection"))
            assertFalse("no POST in the report path", file.contains("\"POST\""))
            assertFalse("no submit call in the report path", file.contains("submitReport"))
            assertFalse("no network submit anywhere in the action path", file.contains("URLConnection"))
        }
        val openFn = tabSource.substringAfter("private fun openScamCallCheckReport")
            .substringBefore("\n}")
        assertFalse("report open carries no extras or prefilled form fields", openFn.contains("putExtra"))
        assertTrue("report open only starts the browser", openFn.contains("startActivity(intent)"))
    }

    @Test
    fun affordanceDestinationAndDigitsInUrl() {
        assertTrue(
            conversationSource.contains("stringResource(R.string.messages_report_scamcallcheck_affordance, digits)")
        )
        assertTrue(conversationSource.contains("R.string.messages_report_scamcallcheck_open"))
    }

    @Test
    fun newStringKeysNonEmptyInAllAdvertisedLocales() {
        val resRoot = listOf(File("src/main/res"), File("app/src/main/res"))
            .first { it.exists() }.absoluteFile
        val files: Array<File>? =
            resRoot.listFiles { f: File -> f.isDirectory && f.name.startsWith("values") }
        val dirs = files ?: emptyArray()
        assertTrue("expected locale dirs", dirs.size >= 19)
        for (dir in dirs) {
            val stringsFile = File(dir, "strings.xml")
            if (!stringsFile.exists()) continue // non-locale qualifier dirs (e.g. values-v33 bools) carry no strings
            val xml = stringsFile.readText()
            for (key in listOf(
                    "messages_report_scamcallcheck",
                    "messages_report_scamcallcheck_open",
                    "messages_report_scamcallcheck_affordance",
                    "messages_report_scamcallcheck_unavailable"
            )) {
                val line: String? = xml.lineSequence().firstOrNull { it.contains("name=\"$key\"") }
                assertNotNull("key $key missing in ${dir.name}", line)
                val value = line?.substringAfter(">")?.substringBefore("</string>")?.trim()
                assertFalse("key $key empty in ${dir.name}", value.isNullOrBlank())
            }
        }
    }

}
