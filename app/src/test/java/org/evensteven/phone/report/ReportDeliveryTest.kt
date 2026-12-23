package org.evensteven.phone.report

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #828: the GitHub paths, including the fallback for a report too long for the address bar. */
class ReportDeliveryTest {

    @Test
    fun aShortReportFillsTheNewIssuePage() {
        val url = ReportDelivery.githubUrl("short report")
        assertNotNull(url)
        assertTrue(url!!.startsWith("https://github.com/Token-Furnace/EvenSteven/issues/new?title="))
        assertTrue(url.contains("body=short%20report"))
    }

    @Test
    fun aReportTooLongForTheAddressBarIsNeverShortenedSilently() {
        assertNull(ReportDelivery.githubUrl("x".repeat(10_000)))
        // The paste page carries only the title and a short body; the report itself is copied whole.
        val url = ReportDelivery.githubPasteUrl("Please paste the report here.")
        assertTrue(url.contains("title=%5BBug%5D%20"))
        assertTrue(url.contains("body=Please%20paste%20the%20report%20here."))
    }

    @Test
    fun theBoundaryIsTheExistingUrlLimit() {
        assertNotNull(ReportDelivery.githubUrl(""))
        var text = ""
        while (ReportDelivery.githubUrl(text) != null) text += "x"
        // The limit is the address length, not the report: thousands of characters fit.
        assertTrue(text.length > 7_000)
    }
}
