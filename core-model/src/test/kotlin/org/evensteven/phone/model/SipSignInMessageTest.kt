package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #864 part 1: table tests for the sign-in message factory. Pure, no Android.
 */
class SipSignInMessageTest {

    private fun message(input: SipSignInInput): SipSignInMessage? =
        SipSignInMessageFactory.messageFor(input)

    private fun refused(
        detail: String = "",
        code: Int? = null,
        phrase: String? = null,
        authSent: Boolean = false,
        hasInternet: Boolean = true,
        internetDetail: String? = null,
        state: RegistrationState = RegistrationState.ERROR
    ): SipSignInMessage? = message(
        SipSignInInput(
            state = state,
            detail = detail,
            structuredCode = code,
            structuredPhrase = phrase,
            authSent = authSent,
            hasInternet = hasInternet,
            internetDetail = internetDetail,
        )
    )

    @Test
    fun legacy403Forbidden_isRefusedWithReasonAndMeaning() {
        val m = refused(detail = "SIP 403 Forbidden")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(403, m?.sipCode)
        assertEquals("Forbidden", m?.serverPhrase)
        assertEquals(403, m?.meaningCode)
    }

    @Test
    fun legacy403AccountSuspended_keepsServerWords() {
        val m = refused(detail = "SIP 403 Account suspended")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals("Account suspended", m?.serverPhrase)
    }

    @Test
    fun structured401AfterLoginSent_isRefusedWith401Meaning() {
        val m = refused(code = 401, phrase = "Unauthorized", authSent = true)
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(401, m?.sipCode)
        assertEquals("Unauthorized", m?.serverPhrase)
        assertEquals(401, m?.meaningCode)
    }

    @Test
    fun first401BeforeLoginSent_isNull() {
        assertNull(refused(code = 401, phrase = "Unauthorized", authSent = false))
        assertNull(refused(detail = "SIP 401 Unauthorized", authSent = false))
    }

    @Test
    fun legacy404NotFound_isRefusedWithMeaning() {
        val m = refused(detail = "SIP 404 Not Found")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(404, m?.sipCode)
        assertEquals("Not Found", m?.serverPhrase)
        assertEquals(404, m?.meaningCode)
    }

    @Test
    fun legacy503ServiceUnavailable_isRefusedWithMeaning() {
        val m = refused(detail = "SIP 503 Service Unavailable")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(503, m?.meaningCode)
    }

    @Test
    fun blankPhrase403_isRefusedNoReasonWithMeaning() {
        val m = refused(code = 403, phrase = "")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, m?.kind)
        assertNull(m?.serverPhrase)
        assertEquals(403, m?.meaningCode)
        val legacy = refused(detail = "SIP 403")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, legacy?.kind)
        assertEquals(403, legacy?.meaningCode)
    }

    @Test
    fun blankPhrase408_isRefusedNoReasonWithoutMeaning() {
        val m = refused(code = 408, phrase = "")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, m?.kind)
        assertEquals(408, m?.sipCode)
        assertNull(m?.meaningCode)
    }

    @Test
    fun noCodeConnectionTimedOut_isNoAnswerWithDetail() {
        val m = refused(detail = "Connection timed out")
        assertEquals(SipSignInKind.NO_ANSWER, m?.kind)
        assertNull(m?.sipCode)
        assertEquals("Connection timed out", m?.technicalDetail)
        assertNull(m?.meaningCode)
    }

    @Test
    fun noInternet_usesInternetDetail() {
        val m = refused(detail = "dns failed", hasInternet = false, internetDetail = "wifi")
        assertEquals(SipSignInKind.NO_INTERNET, m?.kind)
        assertEquals("wifi", m?.technicalDetail)
        val fallback = refused(detail = "dns failed", hasInternet = false, internetDetail = "")
        assertEquals(SipSignInKind.NO_INTERNET, fallback?.kind)
        assertEquals("dns failed", fallback?.technicalDetail)
    }

    @Test
    fun noInternetWith403Code_refusedWins() {
        val m = refused(code = 403, phrase = "Forbidden", hasInternet = false, internetDetail = "wifi")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
    }

    @Test
    fun nonErrorStates_areNull() {
        for (state in listOf(RegistrationState.REGISTERING, RegistrationState.REGISTERED, RegistrationState.UNREGISTERED)) {
            assertNull(refused(detail = "SIP 403 Forbidden", state = state))
        }
    }

    @Test
    fun unicodeAndQuotePhrase_isPreservedVerbatim() {
        val phrase = "He said \"héllo\" — ünicode"
        val m = refused(code = 403, phrase = phrase)
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(phrase, m?.serverPhrase)
    }

    @Test
    fun tailscaleRemedySuffix_detailIsNull_legacyRemedyUiPreserved() {
        assertNull(
            refused(detail = "SIP 503 io error (Enable Route via built-in Tailscale for this account)")
        )
        assertNull(refused(code = 503, phrase = "io error", detail = "x (Enable Route via built-in Tailscale for this account)"))
    }

    @Test
    fun timeoutPhrase_isNoAnswer_notServerRefusal() {
        // Linphone synthesizes 408 "timeout" when the server never answers a
        // REGISTER; that is no-answer, not the server refusing (observed on
        // emu5500 against a silent stand-in server, 25 Dec).
        val m = refused(code = 408, phrase = "timeout", detail = "SIP 408 timeout")
        assertEquals(SipSignInKind.NO_ANSWER, m?.kind)
        assertEquals("SIP 408 timeout", m?.technicalDetail)
        assertNull(m?.meaningCode)
        // The standard reason phrase a server actually sends stays a refusal.
        val real = refused(code = 408, phrase = "Request Timeout", detail = "SIP 408 Request Timeout")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, real?.kind)
    }

    @Test
    fun ioErrorWithNoInternet_isNoInternet_notNoAnswer() {
        // Airplane-mode emulator: Linphone synthesizes "SIP 503 io error"
        // but the phone simply has no internet — that is the cause.
        val m = refused(
            code = 503, phrase = "io error", detail = "SIP 503 io error",
            hasInternet = false, internetDetail = "wifi",
        )
        assertEquals(SipSignInKind.NO_INTERNET, m?.kind)
        assertEquals("wifi", m?.technicalDetail)
        val t = refused(
            code = 408, phrase = "timeout", detail = "SIP 408 timeout",
            hasInternet = false, internetDetail = null,
        )
        assertEquals(SipSignInKind.NO_INTERNET, t?.kind)
        assertEquals("SIP 408 timeout", t?.technicalDetail)
    }

    @Test
    fun ioErrorPhrase_isNoAnswerWithDetailMinusSuffix() {
        val m = refused(code = 503, phrase = "io error", detail = "SIP 503 io error")
        assertEquals(SipSignInKind.NO_ANSWER, m?.kind)
        assertEquals("SIP 503 io error", m?.technicalDetail)
        assertNull(m?.meaningCode)
    }

    @Test
    fun serverPhrase_isShownVerbatim_evenWhenItMentionsPassword() {
        // #864 session correction: "Wrong password" is the server's own
        // wording, not a secret; dropping it would falsely say no reason.
        val m = refused(detail = "SIP 403 Wrong password")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals("Wrong password", m?.serverPhrase)
        assertEquals(403, m?.meaningCode)
        val auth = refused(code = 403, phrase = "Authorization required")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, auth?.kind)
        assertEquals("Authorization required", auth?.serverPhrase)
    }

    @Test
    fun secretShapedTechnicalDetail_isDropped_wordsAloneAreNot() {
        val header = refused(detail = "Authorization: Digest username=\"1001\", response=\"abc\"", hasInternet = true)
        assertEquals(SipSignInKind.NO_ANSWER, header?.kind)
        assertNull(header?.technicalDetail)
        val assignment = refused(detail = "password=hunter2", hasInternet = true)
        assertNull(assignment?.technicalDetail)
        val words = refused(detail = "password expired", hasInternet = true)
        assertEquals(SipSignInKind.NO_ANSWER, words?.kind)
        assertEquals("password expired", words?.technicalDetail)
    }

    @Test
    fun parseDetail_legacyPrefix() {
        assertEquals(404 to "Not Found", SipSignInMessageFactory.parseDetail("SIP 404 Not Found"))
        assertEquals(503 to null, SipSignInMessageFactory.parseDetail("SIP 503"))
        assertEquals(null to null, SipSignInMessageFactory.parseDetail("Connection timed out"))
        assertEquals(null to null, SipSignInMessageFactory.parseDetail(""))
    }

    @Test
    fun parseDetail_bareNativeCode() {
        // #864 review repair: baresip bevent texts carry "<code> <phrase>".
        assertEquals(403 to "Forbidden", SipSignInMessageFactory.parseDetail("403 Forbidden"))
        assertEquals(503 to null, SipSignInMessageFactory.parseDetail("503"))
        assertEquals(null to null, SipSignInMessageFactory.parseDetail("110 Connection timed out"))
        val m = refused(detail = "403 Account suspended")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals("Account suspended", m?.serverPhrase)
    }

    @Test
    fun first407_isSilent_afterLogin407_refusedWithoutMeaning() {
        assertNull(refused(code = 407, phrase = "Proxy Authentication Required", authSent = false))
        val m = refused(code = 407, phrase = "Proxy Authentication Required", authSent = true)
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals(407, m?.sipCode)
        assertNull(m?.meaningCode)
    }

    @Test
    fun structuredFieldsBeatLegacyDetail() {
        val m = refused(detail = "SIP 404 Not Found", code = 403, phrase = "Forbidden")
        assertEquals(403, m?.sipCode)
        assertEquals("Forbidden", m?.serverPhrase)
        assertEquals(403, m?.meaningCode)
    }
}
