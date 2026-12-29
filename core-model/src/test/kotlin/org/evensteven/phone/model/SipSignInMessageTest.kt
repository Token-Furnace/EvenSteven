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
        assertNull(m?.technicalDetail)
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
        assertNull(t?.technicalDetail)
    }

    @Test
    fun ioErrorPhrase_isNoAnswerWithDetailMinusSuffix() {
        val m = refused(code = 503, phrase = "io error", detail = "SIP 503 io error")
        assertEquals(SipSignInKind.NO_ANSWER, m?.kind)
        assertNull(m?.technicalDetail)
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
        // #864 review repair: a native event text carries "<code> <phrase>".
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

    @Test
    fun credentialShapedPhrase_isRefusedNoReason_codeAndMeaningKept() {
        val header = refused(code = 403, phrase = "Authorization: Digest username=\"u\" response=\"r\"")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, header?.kind)
        assertEquals(403, header?.sipCode)
        assertNull(header?.serverPhrase)
        assertEquals(403, header?.meaningCode)
        assertNull(header?.technicalDetail)
        val assignment = refused(code = 403, phrase = "password=hunter2")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, assignment?.kind)
        assertEquals(403, assignment?.sipCode)
        assertNull(assignment?.serverPhrase)
        assertEquals(403, assignment?.meaningCode)
    }

    @Test
    fun legacyCredentialShapedPhrase_isRefusedNoReason_codeKept() {
        val header = refused(detail = "SIP 403 Authorization: Digest username=\"u\" response=\"r\"")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, header?.kind)
        assertEquals(403, header?.sipCode)
        assertNull(header?.serverPhrase)
        assertEquals(403, header?.meaningCode)
        val assignment = refused(detail = "SIP 403 password=hunter2")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, assignment?.kind)
        assertEquals(403, assignment?.sipCode)
        assertNull(assignment?.serverPhrase)
        assertEquals(403, assignment?.meaningCode)
    }

    @Test
    fun overlongPhrase_isCappedAt120CodePoints_withoutLoneSurrogate() {
        val long = "x".repeat(118) + "\uD83D\uDE00" + "y".repeat(10) // 129 code points
        val capped = "x".repeat(118) + "\uD83D\uDE00" + "y" // first 120 code points
        val m = refused(code = 403, phrase = long)
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        val shown = m?.serverPhrase
        assertEquals(capped, shown)
        checkNotNull(shown)
        assertEquals(120, shown.codePointCount(0, shown.length))
        assertEquals(false, Character.isHighSurrogate(shown.last()))
        val legacy = refused(detail = "SIP 403 $long")
        assertEquals(capped, legacy?.serverPhrase)
    }

    @Test
    fun controlCharPhrase_collapsesToSpaces_andTrims() {
        val m = refused(code = 403, phrase = "\u0000a\u0001b\nc\td\u2028e\u2029f\u202Eg  ")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals("a b c d e f g", m?.serverPhrase)
        val newline = refused(detail = "SIP 403 a\nb")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, newline?.kind)
        assertEquals("a b", newline?.serverPhrase)
    }

    @Test
    fun controlCharsOnlyPhrase_isBlankAfterBound_refusedNoReason() {
        val only = refused(code = 403, phrase = "\u0000\n\t\u2028 ")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, only?.kind)
        assertNull(only?.serverPhrase)
        assertEquals(403, only?.sipCode)
        assertEquals(403, only?.meaningCode)
        val spaces = refused(code = 403, phrase = "   ")
        assertEquals(SipSignInKind.REFUSED_NO_REASON, spaces?.kind)
        assertNull(spaces?.serverPhrase)
    }

    @Test
    fun benignPasswordWording_isKeptVerbatim() {
        val m = refused(code = 403, phrase = "Wrong password")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, m?.kind)
        assertEquals("Wrong password", m?.serverPhrase)
        assertEquals(403, m?.meaningCode)
        val auth = refused(code = 403, phrase = "Authorization required")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, auth?.kind)
        assertEquals("Authorization required", auth?.serverPhrase)
    }

    @Test
    fun ioErrorBranch_technicalDetailSecretShaped_stillDropped() {
        val m = refused(code = 503, phrase = "io error", detail = "Authorization: Digest username=\"u\"")
        assertEquals(SipSignInKind.NO_ANSWER, m?.kind)
        assertNull(m?.technicalDetail)
        val assignment = refused(code = 503, phrase = "io error", detail = "password=hunter2")
        assertEquals(SipSignInKind.NO_ANSWER, assignment?.kind)
        assertNull(assignment?.technicalDetail)
    }

    @Test
    fun madeUpCodeIsHidden_realServerCodeAndWordsStay() {
        for (made in listOf("SIP 503 io error", "SIP 503 IO Error", "SIP 408 timeout")) {
            assertEquals(made, "", withoutInventedSip(made))
        }
        val hint = "(Enable Route via built-in Tailscale for this account)"
        assertEquals(hint, withoutInventedSip("SIP 503 io error $hint"))
        assertEquals("SIP 503 io error (other)", withoutInventedSip("SIP 503 io error (other)"))
        for (real in listOf("SIP 503 Service Unavailable", "SIP 408 Request Timeout", "SIP 503 IO error on our trunk", "SIP 403 timeout", "SIP 403 IO error", "Connection timed out")) {
            assertEquals(real, withoutInventedSip(real))
        }
        val server = refused(code = 503, phrase = "Service Unavailable", detail = "SIP 503 Service Unavailable")
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, server?.kind)
        assertEquals(503, server?.sipCode)
        assertEquals("Service Unavailable", server?.serverPhrase)
        for ((code, words) in listOf(503 to "IO error on our trunk", 403 to "timeout", 403 to "IO error")) {
            val m = refused(code = code, phrase = words, detail = "SIP $code $words")
            assertEquals(words, SipSignInKind.REFUSED_WITH_REASON, m?.kind)
            assertEquals(words, m?.serverPhrase)
        }
    }

    @Test
    fun invalidSipAddressDetail_isLocalInvalidAddressKind_fieldsVerbatim() {
        val m = refused(detail = "Invalid SIP address")
        assertEquals(SipSignInKind.LOCAL_INVALID_ADDRESS, m?.kind)
        assertEquals("Invalid SIP address", m?.technicalDetail)
        assertNull(m?.sipCode)
        assertNull(m?.serverPhrase)
        assertNull(m?.meaningCode)
    }

    @Test
    fun invalidSipAddressDetail_withNoInternet_stillLocalKind_notNoInternet() {
        val m = refused(detail = "Invalid SIP address", hasInternet = false, internetDetail = "wifi")
        assertEquals(SipSignInKind.LOCAL_INVALID_ADDRESS, m?.kind)
        assertEquals("Invalid SIP address", m?.technicalDetail)
        assertNull(m?.meaningCode)
    }

    @Test
    fun localSetupRefusals_withoutSipCode_sayNothing() {
        val refusals = listOf(
            "relay-only media unavailable",
            "Signaling proxy unavailable",
            "Signaling proxy unavailable (certificate has expired)",
            "Signaling proxy unavailable (certificate is not yet valid)",
            "mandatory encryption unavailable",
            "invalid signaling route fields: domain,outboundProxy",
            "invalid signaling route fields: domain SOCKS5 signalingProxyType",
            "Engine init failed",
            "Selected SIP engine is unavailable in this build. SIP calls were cancelled and will NOT fall back to another engine or SIM.",
            "signaling proxy unavailable in this engine: SOCKS5 signalingProxyType,transport",
            "signaling proxy unavailable in this engine: SOCKS5 signalingProxyType (certificate is not yet valid)",
            "socks+turn relay unavailable in this engine: SOCKS5 signalingProxyType,mediaRelayPolicy",
            "invalid TURN relay fields: turnHost,turnPort",
            "baresip build cannot restrict media to relay; refusing direct fallback: mediaRelayPolicy",
            "mandatory encryption requested but media encryption is NONE",
            "mandatory encryption requires TLS signalling, got UDP",
            "baresip does not support SRTP; refusing unencrypted fallback",
            "baresip has no TLS; refusing plaintext signalling fallback",
            "embedded relay required but unavailable in this engine: useEmbeddedTailscale",
            "initialize unsupported: srtp",
            "initialize failed: -4301",
        )
        refusals.forEach { assertNull("local refusal must say nothing: $it", refused(detail = it)) }
    }

    @Test
    fun transportShapedNoCodeDetails_keepNoAnswerWithDetail() {
        val lost = refused(detail = "connection lost")
        assertEquals(SipSignInKind.NO_ANSWER, lost?.kind)
        assertEquals("connection lost", lost?.technicalDetail)
        val io = refused(detail = "io error")
        assertEquals(SipSignInKind.NO_ANSWER, io?.kind)
        assertEquals("io error", io?.technicalDetail)
        val errno = refused(detail = "110 Connection timed out")
        assertEquals(SipSignInKind.NO_ANSWER, errno?.kind)
        assertEquals("110 Connection timed out", errno?.technicalDetail)
        val dns = refused(detail = "dns resolution failed")
        assertEquals(SipSignInKind.NO_ANSWER, dns?.kind)
        assertEquals("dns resolution failed", dns?.technicalDetail)
        val net = refused(detail = "network unreachable")
        assertEquals(SipSignInKind.NO_ANSWER, net?.kind)
        assertEquals("network unreachable", net?.technicalDetail)
    }

    @Test
    fun builtInTailscaleOffline_staysItsOwnUnregisteredPath() {
        // The gate publishes UNREGISTERED for the built-in-offline refusal, so
        // the factory's non-ERROR early return owns it; not pinned as a null
        // config refusal in ERROR (its own remedy path, #752).
        assertNull(refused(detail = "Built-in Tailscale offline", state = RegistrationState.UNREGISTERED))
    }

    @Test
    fun localRefusalWithNoInternet_keepsNoInternetRow() {
        val m = refused(
            detail = "relay-only media unavailable",
            hasInternet = false,
            internetDetail = "wifi",
        )
        assertEquals(SipSignInKind.NO_INTERNET, m?.kind)
        assertEquals("wifi", m?.technicalDetail)
        val fallback = refused(detail = "mandatory encryption unavailable", hasInternet = false, internetDetail = "")
        assertEquals(SipSignInKind.NO_INTERNET, fallback?.kind)
        assertEquals("mandatory encryption unavailable", fallback?.technicalDetail)
    }
}
