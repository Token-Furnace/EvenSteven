package org.evensteven.phone.report

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #851 Telemetry 2: the report's stopped-calls section - additive, masked
 * numbers, default null leaves every existing report unchanged.
 */
class ReportTextStoppedCallsTest {

    private val environment = ReportEnvironment("1.2.0 (13)", 36, "Example Phone 1")

    @Test
    fun stoppedCallsSectionListsMaskedNumbersWithTheirReason() {
        val report = ReportText.build(
            ReportInput("no sound", "", ""),
            environment,
            null,
            listOf(StoppedCall("+15550100", "app stopped"), StoppedCall("1555", "phone restarted")),
        )
        val text = report.text
        assertTrue(text.contains("### Calls stopped during a call"))
        assertTrue(text.contains("Call +*****100 stopped during call (app stopped)"))
        assertTrue(text.contains("Call *555 stopped during call (phone restarted)"))
        // the number itself never travels unmasked
        assertFalse(text.contains("+15550100"))
    }

    @Test
    fun emptyStoppedCallsAddsNoSection() {
        val text = ReportText.build(ReportInput("x", "", ""), environment, null, emptyList()).text
        assertFalse(text.contains("Calls stopped during a call"))
    }

    @Test
    fun nullStoppedCallsKeepsTheReportExactlyAsBefore() {
        val text = ReportText.build(ReportInput("x", "", ""), environment, null).text
        assertFalse(text.contains("Calls stopped during a call"))
        assertEquals(
            """
            ### Description
            x

            ### Environment
            EvenSteven: 1.2.0 (13)
            Android API: 36
            Phone: Example Phone 1
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun accountLabelsInStoppedCallReasonsNeverReachTheGithubPrefill() {
        val accountLabel = "LabAccountZXQ-7"
        val report = ReportText.build(
            ReportInput("SIP account: $accountLabel", "account=$accountLabel", "login: $accountLabel"),
            environment,
            null,
            listOf(StoppedCall("+15550100", "app stopped; account: $accountLabel")),
        )
        val url = ReportDelivery.githubUrl(report.text)!!
        val decodedBody = URLDecoder.decode(url.substringAfter("&body="), "UTF-8")

        assertTrue(report.removedPrivateDetails)
        assertFalse(decodedBody.contains(accountLabel))
        assertTrue(decodedBody.contains("### Calls stopped during a call"))
        assertTrue(decodedBody.contains("app stopped"))
        assertTrue(decodedBody.contains("Call +*****100"))
        assertTrue(decodedBody.contains("Android API: 36"))
    }
}
