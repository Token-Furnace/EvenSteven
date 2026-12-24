package org.evensteven.phone.scamcheck

import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES958-PRIV audit958-24 negative pins for the untrusted canonical-link gate:
 * the attribution target is tappable only for https + scamcallcheck.com exactly;
 * every lookalike, downgrade, dot/homoglyph/control-char host and malformed
 * URL stays plain text (null), so a hostile provider link can never become the
 * trusted attribution for a number. Made-up shapes only.
 */
class ScamCallCheckCanonicalHostileTest {

    @Test
    fun lookalikeAndDowngradeHostsStayPlainText() {
        val hostile = listOf(
            "https://scamcallcheck.com./number/5550100",
            "https://scamcallcheck.com.evil.example/number/5550100",
            "https://scаmcallcheck.com/number/5550100",
            "https://xn--scamcallcheck-3ya.com/number/5550100",
            "https://scamcallcheck.com@evil.example/",
            "https://user:pass@scamcallcheck.com.evil.example/",
            "http://scamcallcheck.com/number/5550100",
            "ftp://scamcallcheck.com/number/5550100",
            "//scamcallcheck.com/number/5550100",
            "scamcallcheck.com/number/5550100",
            "https:///number/5550100",
            "https://scamcallcheck.com.evil/number/5550100",
        )
        hostile.forEach { assertNull("hostile $it must stay plain text", ScamCallCheckSurface.validatedCanonical(it)) }
    }

    @Test
    fun malformedAndControlCharUrlsStayPlainText() {
        val hostile = listOf(
            "https://scamcallcheck.com\t/number/5550100",
            "https://scamcallcheck.com\\/number/5550100",
            "https://scamcallcheck.com\n/number/5550100",
            "https://scamcallcheck.com\u0000/number/5550100",
            "https://scamcallcheck.com/number/55\u000150100",
            "not a url",
            "",
            "   ",
            "https://",
            null,
        )
        hostile.forEach { assertNull("malformed $it must stay plain text", ScamCallCheckSurface.validatedCanonical(it)) }
    }
}
