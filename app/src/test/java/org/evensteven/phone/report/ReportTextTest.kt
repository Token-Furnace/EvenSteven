package org.evensteven.phone.report

import java.io.File
import java.net.URLDecoder
import org.evensteven.phone.data.UnexpectedExitCategory
import org.evensteven.phone.data.UnexpectedExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReportTextTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val environment = ReportEnvironment("1.2.0 (13)", 36, "Example Phone 1")

    private fun crash(at: Long, name: String = "IllegalStateException") = CrashRecord(
        buildVersion = "1.1.9", buildCode = 12, apiLevel = 35,
        errorClassSimpleName = name, errorClassPackage = "java.lang",
        frames = listOf("at a.b.c(SourceFile:12)"), timestampMs = at, crashLoopCounter = 1,
    )

    private fun freeze(at: Long) = UnexpectedExitRecord(
        category = UnexpectedExitCategory.ANR, timestampMs = at, status = 0, importance = 100,
        buildVersion = "1.1.9", buildCode = 12, apiLevel = 35,
        frames = listOf("at org.evensteven.phone.sip.Engine.stop(Engine.kt:77)"),
    )

    @Test
    fun wholeReport() {
        val report = ReportText.build(ReportInput("No sound", "", "Sound"), environment, crash(0L))
        assertEquals(
            """
            ### Description
            No sound

            ### Expected Behavior
            Sound

            ### Environment
            EvenSteven: 1.2.0 (13)
            Android API: 36
            Phone: Example Phone 1

            ### Last crash or freeze
            Time: 1970-01-01 00:00 UTC
            Build: 1.1.9 (12), Android API 35
            ```
            java.lang.IllegalStateException
            at a.b.c(SourceFile:12)
            ```
            """.trimIndent(),
            report.text,
        )
        assertFalse(report.removedPrivateDetails)
    }

    @Test
    fun everyTypedFieldIsCleaned() {
        val report = ReportText.build(
            ReportInput("I called 902-555-0100", "register alice@pbx", "reach 192.0.2.7"),
            environment, null,
        )
        listOf("0100", "alice", "192.0.2.7").forEach { assertFalse(report.text.contains(it)) }
        assertTrue(report.removedPrivateDetails)
    }

    @Test
    fun crashIsLeftOutWhenNotIncluded() {
        val text = ReportText.build(ReportInput("x", "", ""), environment, null).text
        assertFalse(text.contains("Last crash"))
    }

    @Test
    fun githubAddressCarriesExactlyTheShownTextOrNothing() {
        val text = "### Description\n50% & more + größer #1"
        val url = ReportDelivery.githubUrl(text)!!
        assertEquals(text, URLDecoder.decode(url.substringAfter("&body="), "UTF-8"))
        assertNull(ReportDelivery.githubUrl("x".repeat(8_000)))
    }

    @Test
    fun freezeRecordSurvivesStorageWithItsFrames() {
        val dir = temp.newFolder()
        assertTrue(ProcessExitReader.writeExitRecordFile(dir, freeze(1_000L)))
        val last = LastFailure.read(dir, nowMs = 2_000L)!!
        assertEquals("ANR", last.errorClassSimpleName)
        assertEquals(freeze(1_000L).frames, last.frames)
    }

    @Test
    fun onlyTheRecordedFreezeHasItsTraceRead() {
        val dir = temp.newFolder()
        val now = System.currentTimeMillis()
        ProcessExitReader.writeWatermark(dir, atMs = now - 100_000_000L, seeded = true)
        var oldRead = false
        val old = ProcessExitReader.ExitSnapshot(6, now - 90_000_000L, 0, 100, 11) { oldRead = true; emptyList() }
        val new = ProcessExitReader.ExitSnapshot(6, now - 1_000L, 0, 100, 12) { listOf("at a.B.c(B.kt:1)") }
        ProcessExitReader.consumeSnapshots(dir, listOf(new, old), myPid = 1, nowMs = now)
        assertFalse(oldRead)
        assertEquals(listOf("at a.B.c(B.kt:1)"), ProcessExitReader.readLastExit(dir)?.frames)
        assertTrue(CrashCapture.readPending(dir))
    }

    @Test
    fun sameDeathPrefersTheCrashRecordOtherwiseTheNewerOneWins() {
        val exit = crash(500_000L, "ANR")
        assertEquals(crash(490_000L), LastFailure.newestOf(crash(490_000L), exit))
        assertEquals(exit, LastFailure.newestOf(crash(1_000L), exit))
        assertEquals(crash(900_000L), LastFailure.newestOf(crash(900_000L), exit))
    }

    @Test
    fun reportFromHeldTextPopupIncludesSafeDetailsButNotSenderOrWords() {
        val sender = "+15551234567"
        val words = "SECRET meeting at the docks"
        val trace = org.evensteven.phone.sms.eligibility.heldTextDetails(
            timeLabel = "Time",
            time = "2026-12-29 18:00",
            simLabel = "SIM",
            sim = "SIM 1",
            reason = org.evensteven.phone.sms.eligibility.safeErrorDetail(
                "SQLiteFullException: database or disk is full (code 13)",
            ),
        )
        // The trace itself must not carry the message content.
        assertFalse(trace.contains(sender))
        assertFalse(trace.contains(words))

        val report = ReportText.build(
            ReportInput("Could not save message", "", ""),
            environment,
            crash = null,
            heldTextDetails = trace,
        )
        assertTrue(report.text.contains("Message not saved"))
        assertTrue(report.text.contains("Time: 2026-12-29 18:00"))
        assertTrue(report.text.contains("SIM 1"))
        assertTrue(report.text.contains("SQLiteFullException: database or disk is full (code 13 SQLITE_FULL)"))
        assertFalse(report.text.contains(sender))
        assertFalse(report.text.contains(words))
        assertFalse(report.removedPrivateDetails)
    }

    @Test
    fun reportFromHeldTextPopupOmitsSimLineWhenUnknown() {
        val sender = "+15551234567"
        val words = "SECRET meeting at the docks"
        val trace = org.evensteven.phone.sms.eligibility.heldTextDetails(
            timeLabel = "Time",
            time = "2026-12-29 18:00",
            simLabel = "SIM",
            sim = null,
            reason = org.evensteven.phone.sms.eligibility.safeErrorDetail(
                "SQLiteFullException: database or disk is full (code 13)",
            ),
        )
        assertFalse(trace.contains("SIM:"))
        assertFalse(trace.contains(sender))
        assertFalse(trace.contains(words))

        val report = ReportText.build(
            ReportInput("Could not save message", "", ""),
            environment,
            crash = null,
            heldTextDetails = trace,
        )
        assertTrue(report.text.contains("Message not saved"))
        assertTrue(report.text.contains("Time: 2026-12-29 18:00"))
        assertTrue(report.text.contains("SQLiteFullException: database or disk is full (code 13 SQLITE_FULL)"))
        assertFalse(report.text.contains("SIM:"))
        assertFalse(report.text.contains(sender))
        assertFalse(report.text.contains(words))
    }

    @Test
    fun reportOpenedFromSettingsIsUnchangedWithoutHeldTextDetails() {
        val report = ReportText.build(ReportInput("No sound", "", "Sound"), environment, crash(0L))
        assertFalse(report.text.contains("Message not saved"))
        assertEquals(
            ReportText.build(ReportInput("No sound", "", "Sound"), environment, crash(0L), null, null, null).text,
            report.text,
        )
    }

    @Test
    fun oldRecordsAreDeletedAfterAWeek() {
        val dir = temp.newFolder()
        CrashCapture.writeRecordFile(dir, crash(0L))
        assertNull(LastFailure.read(dir, nowMs = 8L * 24 * 60 * 60 * 1000))
        assertNull(CrashCapture.readLastRecord(dir))
    }

    @Test
    fun optingOutDeletesEverythingRecorded() {
        val dir = temp.newFolder()
        CrashCapture.writeRecordFile(dir, crash(1L))
        ProcessExitReader.writeExitRecordFile(dir, freeze(1L))
        File(dir, "exit-watermark.json").writeText("{}")
        CrashReportingOptIn.deleteRecords(dir)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun `the message loading state is part of the shared text`() {
        val report = ReportText.build(
            ReportInput("", "", ""),
            ReportEnvironment("1.0", 34, "phone"),
            crash = null,
            messages = "Loads: started 1",
        )
        assertTrue(report.text.endsWith("### Messages\nLoads: started 1"))
    }
}
