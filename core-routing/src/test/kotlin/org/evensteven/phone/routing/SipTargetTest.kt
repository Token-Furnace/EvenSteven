package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipTargetTest {

    private val localDomain = "biloxi.com"

    private fun resolve(input: String, local: String = localDomain): SipTarget.Result =
        SipTarget.resolve(input, local)

    private fun uri(input: String, local: String = localDomain): String =
        (resolve(input, local) as SipTarget.Result.Resolved).uri

    private fun assertInvalid(
        input: String,
        reason: SipTarget.InvalidReason,
        local: String = localDomain
    ) {
        assertEquals(SipTarget.Result.Invalid(reason), resolve(input, local))
    }

    @Test
    fun remoteAndExplicitUris_areCanonicalized() {
        assertEquals("sip:alice@acme.com", uri("alice@acme.com"))
        assertEquals("sip:alice@acme.com", uri("sip:alice@acme.com"))
        assertEquals("sip:alice@acme.com", uri("SIP:alice@acme.com"))
        assertEquals("sips:alice@acme.com", uri("sips:alice@acme.com"))
        assertEquals("sips:alice@acme.com", uri("SIPS:alice@acme.com"))
        assertEquals("sip:alice@acme.com", uri("  sip:alice@acme.com  "))
    }

    @Test
    fun bareNames_expandToTheSelectedAccountsDomain() {
        assertEquals("sip:doug@biloxi.com", uri("doug"))
        assertEquals("sip:doug@biloxi.com", uri("sip:doug"))
        assertEquals("sips:doug@biloxi.com", uri("sips:doug"))
        assertEquals("sip:alice.smith@biloxi.com", uri("alice.smith"))
        assertEquals("sip:alice+pbx@biloxi.com", uri("alice+pbx"))
    }

    @Test
    fun numericAndFeatureCodeDialStrings_keepLegacyBehavior() {
        assertEquals("sip:200@biloxi.com", uri("200"))
        assertEquals("sip:+15551234567@biloxi.com", uri("+1 (555) 123-4567"))
        assertEquals("sip:+15551234567@biloxi.com", uri("tel:+1 (555) 123-4567"))
        assertEquals("sip:*101#@biloxi.com", uri("*101#"))
        assertEquals("sip:911@biloxi.com", uri("9-1-1"))
        assertEquals("sip:*97@biloxi.com", uri("*97"))
    }

    @Test
    fun internationalNumber_trunkZeroAfterCountryCode_isStripped() {
        // The "(0)" is the domestic trunk prefix and must not be dialled with a leading "+".
        assertEquals("sip:+447400123456@biloxi.com", uri("+44 (0) 7400 123456"))
        assertEquals("sip:+447400123456@biloxi.com", uri("+44(0)7400 123456"))
        assertEquals("sip:+442079460958@biloxi.com", uri("+44 (0)20 7946 0958"))
        // Legacy behaviour unchanged: a "(0)" is only dropped right after the country code.
        assertEquals("sip:+15551234567@biloxi.com", uri("+1 (555) 123-4567"))
    }

    @Test
    fun internationalNumber_italianSignificantZero_isPreserved() {
        // Italian geographic area codes keep their leading zero: +39 (02) is Milan.
        assertEquals("sip:+39021234567@biloxi.com", uri("+39 (02) 1234567"))
        assertEquals("sip:+39021234567@biloxi.com", uri("+39(02)1234567"))
    }

    @Test
    fun misplacedTrunkZero_withoutCountryCode_isRejected() {
        // A "(0)" trunk with no country code is misplaced, not a valid dial string.
        assertInvalid("(0) 7400 123456", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
    }

    @Test
    fun portsParametersAndIpv6_arePreserved() {
        assertEquals("sip:alice@acme.com:5060", uri("alice@acme.com:5060"))
        assertEquals(
            "sip:alice@acme.com;transport=tcp",
            uri("alice@acme.com;transport=tcp")
        )
        assertEquals(
            "sip:alice@acme.com:5061;transport=tls",
            uri("alice@acme.com:5061;transport=tls")
        )
        assertEquals("sip:alice@[2001:db8::1]", uri("alice@[2001:db8::1]"))
        assertEquals(
            "sip:alice@[2001:db8::1]:5060;transport=tcp",
            uri("alice@[2001:db8::1]:5060;transport=tcp")
        )
    }

    @Test
    fun portsMustBeUnsignedAndFitIn16Bits() {
        for (host in listOf("acme.com", "192.0.2.1", "[2001:db8::1]")) {
            for (port in listOf("", "-1", "+5060", "65536", "٦٥٥٣٦", "2147483648")) {
                assertInvalid("sip:alice@$host:$port", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
            }
            for (port in listOf("0", "5060", "65535")) {
                val input = "sips:alice@$host:$port;transport=tcp"
                assertEquals(input, uri(input))
            }
            assertEquals("sip:alice@$host:5060", uri("sip:alice@$host:٥٠٦٠"))
        }
    }

    @Test
    fun percentEscapesRequireHexDigitsAfterNormalization() {
        assertInvalid("sip:al%ＦＦice@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertEquals("sip:al%2Bice@acme.com", uri("sip:al%2Bice@acme.com"))
    }

    @Test
    fun unicodeDigitsBidiAndPastedContacts_areHandled() {
        assertEquals("sip:112@pbx.local", uri("sip:١١٢@pbx.local"))
        assertEquals("sip:112@biloxi.com", uri("１１２"))
        assertEquals("sip:911@biloxi.com", uri("‪9-1-1‬"))
        assertEquals("sip:doug@biloxi.com", uri("​doug‎"))
        assertEquals("sip:alice@acme.com", uri("\"Alice\" <sip:alice@acme.com>"))
    }

    @Test
    fun resolveIsIdempotentForCanonicalUri() {
        val inputs = listOf(
            "doug",
            "alice@acme.com",
            "sip:alice@acme.com",
            "sips:alice@acme.com",
            "200",
            "*101#",
            "sip:*101#@biloxi.com",
            "9-1-1",
            "tel:+15551234567",
            "alice@acme.com;transport=tcp"
        )
        for (input in inputs) {
            val first = resolve(input) as SipTarget.Result.Resolved
            val second = resolve(first.uri) as SipTarget.Result.Resolved
            assertEquals("Not idempotent for '$input'", first.uri, second.uri)
        }
    }

    @Test
    fun missingOrMalformedTargets_areRejected() {
        assertInvalid("", SipTarget.InvalidReason.EMPTY)
        assertInvalid("   ", SipTarget.InvalidReason.EMPTY)
        assertInvalid("sip:", SipTarget.InvalidReason.EMPTY)
        assertInvalid("@acme.com", SipTarget.InvalidReason.MISSING_USER)
        assertInvalid("alice@", SipTarget.InvalidReason.MISSING_DOMAIN)
        assertInvalid("doug", SipTarget.InvalidReason.MISSING_LOCAL_DOMAIN, local = "")
        assertInvalid("200", SipTarget.InvalidReason.MISSING_LOCAL_DOMAIN, local = "")
        assertInvalid("sip:doug", SipTarget.InvalidReason.MISSING_LOCAL_DOMAIN, local = "")
    }

    @Test
    fun illegalCharacters_areRejectedInsteadOfSilentlyStripped() {
        assertInvalid("doug smith", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice@acme.com extra", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("tel:FLOWERS", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("---", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice#bob@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice?bob@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice\u0000@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice@acme.com\nINVITE sip:x", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice%0d%0a@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice%ZZ@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
        assertInvalid("alice%@acme.com", SipTarget.InvalidReason.ILLEGAL_CHARACTER)
    }

    @Test
    fun looksLikeSipTarget_distinguishesUrisNamesAndNumbers() {
        assertTrue(SipTarget.looksLikeSipTarget("alice@acme.com"))
        assertTrue(SipTarget.looksLikeSipTarget("sip:alice@acme.com"))
        assertTrue(SipTarget.looksLikeSipTarget("sips:alice@acme.com"))
        assertTrue(SipTarget.looksLikeSipTarget("doug"))
        assertFalse(SipTarget.looksLikeSipTarget("200"))
        assertFalse(SipTarget.looksLikeSipTarget("+15551234567"))
        assertFalse(SipTarget.looksLikeSipTarget("tel:+15551234567"))
        assertFalse(SipTarget.looksLikeSipTarget(""))
    }
}
