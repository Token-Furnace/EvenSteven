package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DtmfPolicyTest {

    @Test
    fun `valid keypad digits are accepted`() {
        val digits = listOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9')
        digits.forEach { d ->
            assertEquals(d, DtmfPolicy.normalize(d))
        }
    }

    @Test
    fun `star and hash are accepted`() {
        assertEquals('*', DtmfPolicy.normalize('*'))
        assertEquals('#', DtmfPolicy.normalize('#'))
    }

    @Test
    fun `repeated digits normalize consistently`() {
        // Repeated presses must each resolve to the same accepted symbol.
        repeat(3) {
            assertEquals('5', DtmfPolicy.normalize('5'))
            assertEquals('#', DtmfPolicy.normalize('#'))
        }
    }

    @Test
    fun `letters A-D are accepted as documented SIP alphabet and a-d normalize to uppercase`() {
        // SIP alphabet preserves engine-accepted A-D (RFC 4733 events); lowercase normalizes.
        assertEquals('A', DtmfPolicy.normalize('A'))
        assertEquals('B', DtmfPolicy.normalize('B'))
        assertEquals('C', DtmfPolicy.normalize('C'))
        assertEquals('D', DtmfPolicy.normalize('D'))
        assertEquals('A', DtmfPolicy.normalize('a'))
        assertEquals('B', DtmfPolicy.normalize('b'))
        assertEquals('C', DtmfPolicy.normalize('c'))
        assertEquals('D', DtmfPolicy.normalize('d'))
    }

    @Test
    fun `non ascii digits are rejected`() {
        // Fullwidth / non-ASCII digits must never reach native code.
        assertNull(DtmfPolicy.normalize('５'))
        assertNull(DtmfPolicy.normalize('٠')) // Arabic-Indic zero
        assertNull(DtmfPolicy.normalize('๒')) // Thai digit
    }

    @Test
    fun `unsupported symbols and letters are rejected`() {
        val invalid = listOf(
            'E', 'e', 'Z', 'z',
            '+', '-', ' ', '\t', '\n',
            '.', ',', ';', '/',
            'p', 'w', // dial-string pause/wait are not DTMF keypad tones
            '@', '!', 'x'
        )
        invalid.forEach { c ->
            assertNull("expected rejection for '$c'", DtmfPolicy.normalize(c))
        }
    }

    @Test
    fun `whitespace is rejected`() {
        assertNull(DtmfPolicy.normalize(' '))
        assertNull(DtmfPolicy.normalize('\u0000'))
    }
}
