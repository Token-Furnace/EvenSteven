package org.evensteven.phone.ui.components

import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.RetryAdvice
import org.evensteven.phone.model.SipSignInKind
import org.evensteven.phone.model.SipSignInMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #864: verdict conversion for the sign-in dialog, with literal ui text
 * so the mapping is pinned without Compose. The meaning line is the FIRST
 * "More info" details line (not part of exactCode / not on the message).
 */
class SipSignInVerdictTest {

    @Test
    fun refusedWithReason_exactCodeIsCodeOnly_meaningFirstInDetails() {
        val uiText = SipSignInUiText(
            main = "Sign-in failed. Server said: \"Forbidden\"",
            smallLines = listOf("SIP 403"),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.REFUSED_WITH_REASON,
            sipCode = 403,
            serverPhrase = "Forbidden",
            technicalDetail = null,
            meaningCode = 403,
        )
        val meaning = "SIP 403: The server understood the request but refused it."
        val verdict = failureVerdictForSignIn(uiText, message, meaningLine = meaning)
        assertEquals(uiText.main, verdict.plainMessage)
        // Code stays on the message (exactCode); meaning is NOT in exactCode.
        assertEquals("SIP 403", verdict.exactCode)
        // Meaning is the FIRST details line so "More info" shows it.
        assertEquals(listOf(meaning), verdict.details)
        assertEquals("Forbidden", verdict.serverSaid)
        assertEquals(FailureBlame.network, verdict.blame)
        assertEquals(RetryAdvice.unknown, verdict.retryAdvice)
        assertEquals("sipSignIn kind=REFUSED_WITH_REASON code=403", verdict.rawChainEcho)
        // hasMoreInfo is true because a meaning line exists (even with no other facts).
        assertTrue(verdict.hasMoreInfo)
    }

    @Test
    fun refusedNoReason_serverSaidNull_meaningFirstInDetails() {
        val uiText = SipSignInUiText(
            main = "Sign-in failed. The server gave no reason",
            smallLines = listOf("SIP 403"),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.REFUSED_NO_REASON,
            sipCode = 403,
            serverPhrase = null,
            technicalDetail = null,
            meaningCode = 403,
        )
        val meaning = "SIP 403: The server understood the request but refused it."
        val verdict = failureVerdictForSignIn(uiText, message, meaningLine = meaning)
        assertEquals("SIP 403", verdict.exactCode)
        assertEquals(listOf(meaning), verdict.details)
        assertNull(verdict.serverSaid)
        assertEquals("sipSignIn kind=REFUSED_NO_REASON code=403", verdict.rawChainEcho)
    }

    @Test
    fun refusedNoMeaning_noMeaningLine_noMoreInfoByDefault() {
        // Code without a meaning text (e.g. 407): no meaning line, no facts => no button.
        val uiText = SipSignInUiText(
            main = "Sign-in failed. The server gave no reason",
            smallLines = listOf("SIP 407"),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.REFUSED_NO_REASON,
            sipCode = 407,
            serverPhrase = null,
            technicalDetail = null,
            meaningCode = null,
        )
        val verdict = failureVerdictForSignIn(uiText, message, meaningLine = null)
        assertEquals("SIP 407", verdict.exactCode)
        assertTrue(verdict.details.isEmpty())
        // No meaning line and nothing else to show => no More info button (#864).
        assertEquals(false, verdict.hasMoreInfo)
    }

    @Test
    fun noAnswer_exactCodeIsDetail_noMeaningDetails() {
        val uiText = SipSignInUiText(
            main = "Not signed in. The server did not answer",
            smallLines = listOf("Connection timed out"),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.NO_ANSWER,
            sipCode = null,
            serverPhrase = null,
            technicalDetail = "Connection timed out",
            meaningCode = null,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals("Connection timed out", verdict.exactCode)
        assertTrue(verdict.details.isEmpty())
        assertNull(verdict.serverSaid)
        assertEquals("sipSignIn kind=NO_ANSWER code=-", verdict.rawChainEcho)
    }

    @Test
    fun noInternet_mainOnlyWhenNoDetail() {
        val uiText = SipSignInUiText(main = "No network connection", smallLines = emptyList())
        val message = SipSignInMessage(
            kind = SipSignInKind.NO_INTERNET,
            sipCode = null,
            serverPhrase = null,
            technicalDetail = null,
            meaningCode = null,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals("", verdict.exactCode)
        assertTrue(verdict.details.isEmpty())
        assertEquals("sipSignIn kind=NO_INTERNET code=-", verdict.rawChainEcho)
    }

    @Test
    fun localInvalidAddress_mainAndEngineTextVerbatim_lineAndAddressFirstNoMeaning() {
        // #864 invalid-address carve-out (Shri approved wording): the line's own
        // SIP address is not valid, no server was contacted. Main line is the
        // app's own words; the small line (dialog exactCode) is the engine's
        // own text verbatim, never translated, never a "SIP <code>".
        val uiText = SipSignInUiText(
            main = "This line's SIP address isn't valid",
            smallLines = listOf("Invalid SIP address"),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.LOCAL_INVALID_ADDRESS,
            sipCode = null,
            serverPhrase = null,
            technicalDetail = "Invalid SIP address",
            meaningCode = null,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals(uiText.main, verdict.plainMessage)
        assertEquals("Invalid SIP address", verdict.exactCode)
        assertNull(verdict.serverSaid)
        assertEquals(FailureBlame.network, verdict.blame)
        assertEquals(RetryAdvice.unknown, verdict.retryAdvice)
        assertEquals("sipSignIn kind=LOCAL_INVALID_ADDRESS code=-", verdict.rawChainEcho)
        // No facts threaded: nothing else to show yet.
        assertTrue(verdict.details.isEmpty())
        assertEquals(false, verdict.hasMoreInfo)
        // With the line and the address threaded: they come first, before the
        // other facts, and a meaning line is never added (no server was
        // contacted, nothing was said).
        val threaded = failureVerdictForSignIn(
            uiText,
            message,
            meaningLine = "SIP 403: the server refused it",
            lineDetail = "Line: Office",
            addressDetail = "sip:alice@pbx.local",
            restDetails = listOf("Server: pbx.local:5060", "Connection: Wi-Fi · TLS"),
        )
        assertEquals(
            listOf("Line: Office", "sip:alice@pbx.local", "Server: pbx.local:5060", "Connection: Wi-Fi · TLS"),
            threaded.details,
        )
        assertTrue(threaded.hasMoreInfo)
    }
}
