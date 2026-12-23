package org.evensteven.phone.ui

import java.io.File
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ES-PEI23 REPORT-ACTION slice tests: eligibility matrix, trusted fixed
 * template construction with hostile digits rejected, link-safety pins,
 * no-lookup-required presence, affordance text and the never-submit pin.
 * Mock made-up numbers only (555-pattern); no real caller numbers.
 */
class ScamCallCheckReportActionTest {

    private fun record(
        direction: CallDirection = CallDirection.INCOMING,
        remoteNumber: String = "+12015550123",
        transportType: CallTransportType = CallTransportType.CELLULAR
    ) = UnifiedCallRecord(
        uniqueKey = "test",
        transportType = transportType,
        lineId = null,
        lineLabel = "SIM",
        remoteNumber = remoteNumber,
        remoteName = "",
        direction = direction,
        timestampMs = 0L,
        durationSec = 0L
    )

    // ------------------------------------------------------------- eligibility

    @Test
    fun incomingNumericCellularIsEligible() {
        assertEquals("12015550123", scamCallCheckReportDigits(record(), "US"))
    }

    @Test
    fun incomingNumericSipIsEligible() {
        assertEquals(
            "12015550123",
            scamCallCheckReportDigits(record(transportType = CallTransportType.SIP), "US")
        )
    }

    @Test
    fun nationalTenDigitsEligibleWithHomeCountry() {
        assertEquals(
            "12015550142",
            scamCallCheckReportDigits(record(remoteNumber = "2015550142"), "US")
        )
    }

    @Test
    fun ambiguousTenDigitsWithoutHomeCountryDisabled() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "2015550142"), null))
    }

    @Test
    fun outgoingDisabled() {
        assertNull(scamCallCheckReportDigits(record(direction = CallDirection.OUTGOING), "US"))
    }

    @Test
    fun missedDisabled() {
        assertNull(scamCallCheckReportDigits(record(direction = CallDirection.MISSED), "US"))
    }

    @Test
    fun rejectedBlockedVoicemailUnknownDisabled() {
        for (d in listOf(
                CallDirection.REJECTED,
                CallDirection.BLOCKED,
                CallDirection.VOICEMAIL,
                CallDirection.UNKNOWN,
                CallDirection.ANSWERED_ELSEWHERE
             )) {
            assertNull("direction $d must not offer the report", scamCallCheckReportDigits(record(direction = d), "US"))
        }
    }

    @Test
    fun anonymousSipCallerDisabled() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "anonymous", transportType = CallTransportType.SIP), "US"))
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "Anonymous", transportType = CallTransportType.SIP), "US"))
    }

    @Test
    fun withheldBlankNumberDisabled() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = ""), "US"))
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "   "), "US"))
    }

    @Test
    fun hiddenSentinelNumbersDisabled() {
        for (sentinel in listOf("-1", "-2", "-3")) {
            assertNull("sentinel $sentinel must not be reported", scamCallCheckReportDigits(record(remoteNumber = sentinel), "US"))
        }
    }

    @Test
    fun sipUriNeverCollapsesToDigits() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "55512345678@example.com"), "US"))
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "alice@example.com", transportType = CallTransportType.SIP), "US"))
    }

    @Test
    fun nonDialableLettersDisabled() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "CALLNOW"), "US"))
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "555 CALL NOW"), "US"))
    }

    @Test
    fun emergencyNumbersDisabled() {
        for (emergency in listOf("911", "112", "999", "000", "+1911", "0911", "0112")) {
            assertNull("emergency $emergency must not be reported", scamCallCheckReportDigits(record(remoteNumber = emergency), "US"))
        }
    }

    @Test
    fun longNumberStartingWithEmergencyCoreStillEligible() {
        // Shared helper: nothing longer that merely starts with a core matches the emergency test.
        assertEquals(
            "19115550142",
            scamCallCheckReportDigits(record(remoteNumber = "+19115550142"), "US")
        )
        assertEquals(
            "15552671000",
            scamCallCheckReportDigits(record(remoteNumber = "+15552671000"), "US")
        )
    }

    @Test
    fun shortCodeDisabled() {
        assertNull(scamCallCheckReportDigits(record(remoteNumber = "55555"), "US"))
    }

    // ------------------------------------------------------- template construction (shared helper single-writer)

    private fun urlOrNull(digits: String): String? =
        runCatching { org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl(digits) }.getOrNull()

    @Test
    fun templateIsTrustedFixedPrefixDigitsFragment() {
        assertEquals(
            "https://scamcallcheck.com/number/12015550123#report",
            org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl("12015550123")
        )
    }

    @Test
    fun templateBoundariesEightAndFifteenDigits() {
        assertEquals("https://scamcallcheck.com/number/12345678#report", org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl("12345678"))
        assertEquals(
            "https://scamcallcheck.com/number/123456789012345#report",
            org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl("123456789012345")
        )
    }

    @Test
    fun hostileDigitsRejectedHard() {
        for (hostile in listOf(
                "",
                " ",
                "+15552671000",
                " 15552671000",
                "1555267100 0",
                "15552671000.",
                "15552671000/",
                "15552671000?x=1",
                "15552671000#report",
                "../admin",
                "12<script>",
                "1555267100a",
                "a15552671000",
                "١٥٥٥٢٦٧١٠٠٠",
                "1234567890123456",
                "1234567"
             )) {
            try {
                org.evensteven.phone.scamcheck.ScamCallCheck.reportUrl(hostile)
                fail("hostile digits '$hostile' must throw, never build a URL")
            } catch (e: IllegalArgumentException) {
                // expected: hard reject in the single-writer helper
            }
            assertNull("hostile digits '$hostile' must not build a URL", urlOrNull(hostile))
        }
    }

    @Test
    fun eligibleDigitsFlowIntoTrustedTemplateOnly() {
        val digits = scamCallCheckReportDigits(record(), "US")
        assertTrue(digits != null)
        val url = urlOrNull(digits!!)
        assertEquals("https://scamcallcheck.com/number/12015550123#report", url)
        assertTrue(url!!.endsWith("#report"))
        assertTrue(url.startsWith("https://scamcallcheck.com/number/"))
    }

    // ---------------------------------------------------------------- source pins

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")

    @Test
    fun reportButtonHasOwnDistinctTestTag() {
        assertTrue(cardSource.contains(".testTag(\"recents_call_card_report_scamcallcheck\")"))
        assertTrue(cardSource.contains(".testTag(\"recents_call_card_block\")"))
    }

    @Test
    fun linkSafetyNeverResponseUrls() {
        assertFalse("must never use response links.contribute", cardSource.contains("links.contribute"))
        assertFalse("must never use requestReviewOrRemoval", cardSource.contains("requestReviewOrRemoval"))
        assertFalse("must never use methodology links", cardSource.contains("methodologyUrl"))
        val helperSource = source("src/main/java/org/evensteven/phone/scamcheck/ScamCallCheck.kt")
        assertTrue("trusted fixed prefix present in single-writer helper", helperSource.contains("https://scamcallcheck.com/number/"))
        assertTrue("fixed report fragment present in single-writer helper", helperSource.contains("#report"))
        assertTrue("hostile digits rejected hard in helper", helperSource.contains("require(VALIDATED_DIGITS.matches(validatedDigits))"))
        assertFalse("card keeps no duplicate template constants", cardSource.contains("REPORT_URL_PREFIX"))
    }

    @Test
    fun noEmbeddedWebViewSafeBrowserIntentOnly() {
        assertFalse("no embedded WebView", cardSource.contains("WebView"))
        assertTrue("opens via ACTION_VIEW intent", cardSource.contains("Intent(Intent.ACTION_VIEW, Uri.parse(url))"))
    }

    @Test
    fun neverSubmitPinFormOpenOnly() {
        assertFalse("no HTTP client in the report path", cardSource.contains("HttpURLConnection"))
        assertFalse("no POST in the report path", cardSource.contains("\"POST\""))
        assertFalse("no submit call in the report path", cardSource.contains("submitReport"))
        val openFn = cardSource.substringAfter("private fun openScamCallCheckReport")
            .substringBefore("\n@Composable")
        assertFalse("report open carries no extras or prefilled form fields", openFn.contains("putExtra"))
        assertTrue("report open only starts the browser", openFn.contains("startActivity(intent)"))
    }

    @Test
    fun noLookupRequiredPresence() {
        assertTrue("action rendered without any lookup state", cardSource.contains("testTag(\"recents_call_card_report_scamcallcheck\")"))
        assertFalse("eligibility must not read a lookup result", cardSource.contains("lookupResult"))
    }

    @Test
    fun affordanceTextDestinationAndDigitsInUrl() {
        val strings = source("src/main/res/values/strings.xml")
        val affordance = strings.lineSequence()
            .first { "report_scamcallcheck_affordance" in it }
        assertTrue("destination stated", affordance.contains("scamcallcheck.com"))
        assertTrue("digits-in-URL stated", affordance.contains("%1\$s"))
        assertTrue("URL word stated", affordance.contains("(URL)"))
        val button = strings.lineSequence().first { "recents_call_card_report_scamcallcheck" in it }
        assertTrue("button names destination", button.contains("ScamCallCheck"))
    }
}
