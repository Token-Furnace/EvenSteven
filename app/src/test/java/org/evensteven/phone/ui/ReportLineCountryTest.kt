package org.evensteven.phone.ui

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import org.evensteven.phone.scamcheck.ScamCallCheck
import org.evensteven.phone.ui.messages.MessageItemUi
import org.evensteven.phone.ui.messages.MessageStatusKind
import org.evensteven.phone.ui.messages.reportLineCountry
import org.evensteven.phone.ui.messages.scamCallCheckReportDigits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 report-derivation tests (wt-smsX): the manual 'Report to
 * ScamCallCheck' row derives its home country from the RECEIVING LINE's
 * verified country (message accountId `carrier:<subId>` -> active subscription
 * country), never from the default-SIM/locale default country X.
 *
 * Acceptance: mismatched default X / receiving line Y => Y-canonical or
 * fail-closed, never X-canonical; missing line (accountId empty/unknown,
 * unparseable/negative/sentinel subId, no active subscription) => null, no
 * report URL; Received AND Blocked folder messages both eligible; explicit '+'
 * international sender stable, same URL regardless of default; URL carries
 * sender digits ONLY (never body or sender text); the report flow leaves the
 * message intact - delete stays a separate action.
 *
 * Mock made-up 555-pattern numbers only; no real caller numbers anywhere.
 */
class ReportLineCountryTest {

    private fun item(
        accountId: String = "carrier:1",
        remoteAddress: String = "+15552671000",
        body: String = "hello",
        isOutgoing: Boolean = false,
        status: MessageStatusKind = MessageStatusKind.RECEIVED
    ) = MessageItemUi(
        stableKey = "k1",
        id = "id1",
        accountId = accountId,
        remoteAddress = remoteAddress,
        body = body,
        isOutgoing = isOutgoing,
        status = status,
        errorDetail = "",
        timestampMs = 0L
    )

    /** The dialog chain: digits -> trusted fixed template URL, null when ineligible. */
    private fun reportUrlOrNull(item: MessageItemUi, homeCountry: String?): String? =
        scamCallCheckReportDigits(item, homeCountry)?.let { ScamCallCheck.reportUrl(it) }

    private fun fakeContext(): Context = object : ContextWrapper(null) {}

    // --------------------------------------------- derivation fail-closed guards

    @Test
    fun missingLineAccountIdEmptyNonCarrierUnparseableNeverYieldsCountry() {
        val ctx = fakeContext()
        for (accountId in listOf("", "sip:acc", "thread", "carrier:", "carrier:abc", "carrier:-5",
                "carrier:2147483647", "carrier:999999")) {
            assertNull(
                "missing line accountId '$accountId' must fail closed (no country, no URL)",
                reportLineCountry(ctx, item(accountId = accountId))
            )
        }
    }

    @Test
    fun missingLineLeavesNationalSenderWithoutUrl() {
        val ctx = fakeContext()
        // national ten-digit sender is ambiguous without a verified line country
        val missing = item(accountId = "", remoteAddress = "5559876543")
        assertNull(reportLineCountry(ctx, missing))
        assertNull("no verified line country => no report URL for national sender", reportUrlOrNull(missing, null))
        val unknown = item(accountId = "carrier:999999", remoteAddress = "5559876543")
        assertNull(reportLineCountry(ctx, unknown))
        assertNull("unknown subscription => no report URL", reportUrlOrNull(unknown, reportLineCountry(ctx, unknown)))
    }

    @Test
    fun verifiedLineStillFailClosedWhenSubscriptionReadYieldsNothing() {
        val ctx = fakeContext()
        // On the JVM the subscription read cannot be faked; whatever the read
        // answers (absent subscription, throw), the derivation fails closed.
        assertNull(reportLineCountry(ctx, item(accountId = "carrier:5", remoteAddress = "+445551234567")))
    }

    // ------------------------- mismatched default X / receiving line Y: never X

    @Test
    fun nanpLineYNationalSenderCanonicalizesYNeverDefaultX() {
        // default-SIM/locale default country X = GB; receiving line Y = US.
        val national = item(accountId = "carrier:5", remoteAddress = "5559876543")
        assertEquals(
            "verified line country Y=US must canonicalize the national sender Y-canonical",
            "15559876543", scamCallCheckReportDigits(national, "US")
        )
        val underDefaultX = scamCallCheckReportDigits(national, "GB")
        assertNull("default country X=GB must never canonicalize the Y-line sender", underDefaultX)
        assertNotEquals("never X-canonical", "15559876543", underDefaultX)
    }

    @Test
    fun gbLineYNationalDialledSenderCanonicalizesYNeverDefaultX() {
        // default X = US; receiving line Y = GB: national sender dialled 00...
        val national = item(accountId = "carrier:7", remoteAddress = "00445551234567")
        assertEquals(
            "verified line country Y=GB must canonicalize Y-canonical",
            "445551234567", scamCallCheckReportDigits(national, "GB")
        )
        val underDefaultX = scamCallCheckReportDigits(national, "US")
        assertNull("default country X=US must never canonicalize the Y-line sender", underDefaultX)
        assertNotEquals("never X-canonical", "445551234567", underDefaultX)
    }

    @Test
    fun deLineYNationalDialledSenderCanonicalizesYNeverDefaultX() {
        val national = item(accountId = "carrier:8", remoteAddress = "00495551234567")
        assertEquals(
            "verified line country Y=DE must canonicalize Y-canonical",
            "495551234567", scamCallCheckReportDigits(national, "DE")
        )
        val underDefaultX = scamCallCheckReportDigits(national, "US")
        assertNull("default country X=US must never canonicalize the Y-line sender", underDefaultX)
        assertNotEquals("never X-canonical", "495551234567", underDefaultX)
    }

    @Test
    fun ambiguousNationalSenderOnLineYFailsClosedNeverXCanonical() {
        // NANP-style ten-digit sender on a GB receiving line: fail closed with
        // the line country Y, never canonicalize X-canonical as if default US.
        val sender = item(accountId = "carrier:7", remoteAddress = "5559876543")
        val underLineY = scamCallCheckReportDigits(sender, "GB")
        assertNull("line Y=GB must fail closed on the NANP-style sender", underLineY)
        assertNotEquals(
            "must never fall back to default-country X=US canonicalization",
            "15559876543", underLineY
        )
        assertNull(reportUrlOrNull(sender, "GB"))
    }

    @Test
    fun derivationWiringPassesLineCountryNeverDefaultCountry() {
        val src = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        assertTrue(src.contains("val reportHome = remember(item) { reportLineCountry(context, item) }"))
        assertTrue(src.contains("scamCallCheckReportDigits(item, reportHome)"))
        assertFalse("default-SIM/locale default country must never drive the report row", src.contains("homeCountry(context)"))
        assertTrue(src.contains("ScamCallCheck.reportUrl(it)"))
    }

    @Test
    fun reportLineCountryReadsVerifiedActiveSubscriptionOnly() {
        val src = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        val fn = src.substringAfter("internal fun reportLineCountry").substringBefore("\n}")
        assertTrue(fn.contains("carrier:"))
        assertTrue(fn.contains("account.startsWith(prefix)"))
        assertTrue(fn.contains("toIntOrNull()"))
        assertTrue(fn.contains("sub < 0 || sub == Int.MAX_VALUE"))
        assertTrue(fn.contains("SubscriptionManager.from(context).activeSubscriptionInfoList"))
        assertTrue(fn.contains("firstOrNull { it.subscriptionId == sub }"))
        assertTrue(fn.contains("getCountryIso()"))
        assertTrue(fn.contains("uppercase(java.util.Locale.ROOT)"))
        assertTrue(fn.contains("runCatching"))
        assertTrue(fn.contains(".getOrNull()"))
        // never the default-SIM/locale default country X sources
        assertFalse(fn.contains("simCountryIso"))
        assertFalse(fn.contains("networkCountryIso"))
        assertFalse(fn.contains("Locale.getDefault"))
        assertFalse(fn.contains("getDefault().country"))
    }

    // ------------------------------------------------- Received AND Blocked

    @Test
    fun receivedAndBlockedFolderMessagesBothEligibleSameDerivation() {
        // Received folder incoming message: eligible.
        assertEquals(
            "received folder message eligible",
            "445551234567", scamCallCheckReportDigits(item(accountId = "carrier:5", remoteAddress = "+445551234567"), "GB")
        )
        // Blocked folder rows are received incoming messages too (isOutgoing=false,
        // status RECEIVED, carrier accountId retained); eligibility is folder-blind.
        val blocked = item(accountId = "carrier:5", remoteAddress = "+445551234567", status = MessageStatusKind.RECEIVED)
        assertEquals(
            "blocked folder incoming message eligible (showDelete=false wiring)",
            "445551234567", scamCallCheckReportDigits(blocked, "GB")
        )
        // eligibility itself never reads the line/folder: same sender, any line
        for (accountId in listOf("carrier:5", "carrier:7", "", "sip:x")) {
            assertEquals(
                "sender digits independent of accountId '$accountId'",
                "445551234567", scamCallCheckReportDigits(item(accountId = accountId, remoteAddress = "+445551234567"), "GB")
            )
        }
    }

    @Test
    fun blockedFolderWiringStillOffersReportRow() {
        val conv = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        val tab = source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
        assertTrue(conv.contains("if (reportUrl != null && onReport != null)"))
        assertFalse(conv.contains("reportUrl != null && showDelete"))
        assertTrue(tab.contains("onReport = reportOpener,"))
        assertFalse(tab.contains("onReport = if (isBlockedThread)"))
        assertTrue(tab.contains("showDelete = !isBlockedThread,"))
    }

    @Test
    fun eligibilityReadsSenderOnlyNeverLineFolderOrMetadata() {
        val conv = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        val funSrc = conv.substringAfter("fun scamCallCheckReportDigits").substringBefore("\n}")
        assertFalse("eligibility must not read accountId", funSrc.contains(".accountId"))
        assertFalse("eligibility must not read body", funSrc.contains(".body"))
        assertFalse("eligibility must not read status", funSrc.contains(".status"))
        assertFalse("eligibility must not read metadata", funSrc.contains("timestampMs"))
    }

    // ------------------------------- stable explicit plus, same URL regardless default

    @Test
    fun explicitPlusInternationalStableAcrossEveryDefaultCountry() {
        val homes = listOf(null, "US", "GB", "DE", "BR", "CA", "IN")
        for (home in homes) {
            assertEquals(
                "explicit plus stable under home=$home",
                "445551234567", scamCallCheckReportDigits(item(remoteAddress = "+445551234567"), home)
            )
            assertEquals(
                "same URL regardless default under home=$home",
                "https://scamcallcheck.com/number/445551234567#report",
                reportUrlOrNull(item(remoteAddress = "+445551234567"), home)
            )
        }
    }

    @Test
    fun nanpExplicitPlusStableAcrossDefaultsAndBoundaries() {
        for (home in listOf(null, "US", "GB", "DE")) {
            assertEquals("15552671000", scamCallCheckReportDigits(item(remoteAddress = "+15552671000"), home))
            assertEquals("44234567", scamCallCheckReportDigits(item(remoteAddress = "+44234567"), home))
            assertEquals(
                "https://scamcallcheck.com/number/44234567#report",
                reportUrlOrNull(item(remoteAddress = "+44234567"), home)
            )
        }
    }

    // ------------------------------------- URL digits only, never body/sender text

    @Test
    fun urlIsTrustedTemplateDigitsOnlyNoBodyOrSenderText() {
        val body = "hello <script> win"
        val sender = "+15552671000"
        val digits = "15552671000"
        val url = ScamCallCheck.reportUrl(digits)
        assertEquals("https://scamcallcheck.com/number/15552671000#report", url)
        assertFalse("URL must not carry message body", url.contains(body))
        assertFalse("URL must not carry sender text", url.contains(sender))
        assertFalse("URL must not carry the plus", url.contains("+"))
        assertFalse("URL must not carry script", url.contains("script"))
        assertTrue(
            "URL digits only",
            Regex("^https://scamcallcheck\\.com/number/[0-9]{8,15}#report$").matches(url)
        )
        // end-to-end: the dialog URL for this item carries digits only
        val dialogUrl = reportUrlOrNull(item(body = body, remoteAddress = sender), null)
        assertNotNull(dialogUrl)
        val dialog = dialogUrl!!
        assertEquals(url, dialog)
        assertFalse(dialog.contains(body))
        assertFalse(dialog.contains(sender))
    }

    @Test
    fun templateBoundariesDigitsOnly() {
        for (digits in listOf("12345678", "441234567890123", "15552671000")) {
            val url = ScamCallCheck.reportUrl(digits)
            assertTrue(Regex("^https://scamcallcheck\\.com/number/[0-9]{8,15}#report$").matches(url))
            assertEquals("https://scamcallcheck.com/number/$digits#report", url)
        }
    }

    @Test
    fun rawGuardSendersFailClosedNeverSilentlyDialable() {
        for (sender in listOf("555#1234", "555*1234", "555p1234", "555w1234", "555,1234",
                "555;1234", "555/1234", "55p5")) {
            assertNull(
                "raw-guard sender '$sender' must hide the action",
                scamCallCheckReportDigits(item(remoteAddress = sender), "US")
            )
        }
    }

    // ----------------------------- report leaves message intact; delete separate

    @Test
    fun reportFlowNeverDeletesCopyStaysSeparate() {
        val conv = source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
        val tab = source("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
        // delete row still its own action
        assertTrue(conv.contains(".clickable { onDelete(item) }"))
        assertTrue(tab.contains("onDeleteMessage(item.id)"))
        // report row only arms the confirm dialog
        assertTrue(conv.contains(".clickable { showReportConfirm = true }"))
        assertTrue(conv.contains("onReport(reportUrl)"))
        // after the report-open testTag no delete call may appear: confirm opens
        // the browser only and dismisses; the message stays intact
        val afterReportOpen = conv.substringAfter("messages_report_open")
        assertFalse("report confirm path must not delete the message", afterReportOpen.contains("onDelete"))
        assertFalse("report confirm path must not copy the message", afterReportOpen.contains("onCopy"))
        val opener = tab.substringAfter("private fun openScamCallCheckReport").substringBefore("\n}")
        assertFalse("report opener must not delete", opener.contains("onDelete"))
        assertFalse("report opener must not copy", opener.contains("onCopy"))
        assertTrue(opener.contains("startActivity(intent)"))
    }

    // ------------------------------------------------------------- source helper

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }
}
