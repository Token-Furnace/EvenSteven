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
 * #864 part 1: verdict conversion for the sign-in dialog, with literal ui text
 * so the mapping is pinned without Compose.
 */
class SipSignInVerdictTest {

    @Test
    fun refusedWithReason_exactCodeTwoLines_serverSaidSet() {
        val uiText = SipSignInUiText(
            main = "Sign-in failed. Server said: \"Forbidden\"",
            smallLines = listOf("SIP 403", "What SIP 403 means: the server understood the request but refused it."),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.REFUSED_WITH_REASON,
            sipCode = 403,
            serverPhrase = "Forbidden",
            technicalDetail = null,
            meaningCode = 403,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals(uiText.main, verdict.plainMessage)
        assertEquals("SIP 403\nWhat SIP 403 means: the server understood the request but refused it.", verdict.exactCode)
        assertEquals("Forbidden", verdict.serverSaid)
        assertEquals(FailureBlame.network, verdict.blame)
        assertEquals(RetryAdvice.unknown, verdict.retryAdvice)
        assertEquals("sipSignIn kind=REFUSED_WITH_REASON code=403", verdict.rawChainEcho)
        assertTrue(verdict.copy(details = listOf("Line")).hasMoreInfo)
    }

    @Test
    fun refusedNoReason_serverSaidNull() {
        val uiText = SipSignInUiText(
            main = "Sign-in failed. The server gave no reason",
            smallLines = listOf("SIP 403", "What SIP 403 means: the server understood the request but refused it."),
        )
        val message = SipSignInMessage(
            kind = SipSignInKind.REFUSED_NO_REASON,
            sipCode = 403,
            serverPhrase = null,
            technicalDetail = null,
            meaningCode = 403,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals("SIP 403\nWhat SIP 403 means: the server understood the request but refused it.", verdict.exactCode)
        assertNull(verdict.serverSaid)
        assertEquals("sipSignIn kind=REFUSED_NO_REASON code=403", verdict.rawChainEcho)
    }

    @Test
    fun noAnswer_exactCodeIsDetail() {
        val uiText = SipSignInUiText(
            main = "Not signed in. The server didn't answer",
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
        assertNull(verdict.serverSaid)
        assertEquals("sipSignIn kind=NO_ANSWER code=-", verdict.rawChainEcho)
    }

    @Test
    fun noInternet_mainOnlyWhenNoDetail() {
        val uiText = SipSignInUiText(main = "No internet", smallLines = emptyList())
        val message = SipSignInMessage(
            kind = SipSignInKind.NO_INTERNET,
            sipCode = null,
            serverPhrase = null,
            technicalDetail = null,
            meaningCode = null,
        )
        val verdict = failureVerdictForSignIn(uiText, message)
        assertEquals("", verdict.exactCode)
        assertEquals("sipSignIn kind=NO_INTERNET code=-", verdict.rawChainEcho)
    }
}
