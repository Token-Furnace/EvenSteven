package org.evensteven.phone.sip

import org.evensteven.phone.sip.baresip.RecordingVoipListener
import org.junit.Assert.*
import org.junit.Test

/**
 * Pins the SIP DTMF alphabet extracted in [normalizeSipDtmf] and the log
 * wording of [sendDtmfOnce]. sendDtmfOnce returns Boolean (accepted);
 * failure/exception paths are also asserted via the generic, digit-free log
 * line — mirroring BaresipSipEngineTest's DTMF tests.
 */
class SipDtmfTest {

    private val invalidDigits = listOf('+', ',', ';', ' ', '\t', '５', 'é', 'P', 'W', 'x', 'E', 'e', '-')

    @Test
    fun lowercaseLettersNormalizeToUppercase() {
        assertEquals('A', normalizeSipDtmf('a'))
        assertEquals('B', normalizeSipDtmf('b'))
        assertEquals('C', normalizeSipDtmf('c'))
        assertEquals('D', normalizeSipDtmf('d'))
    }

    @Test
    fun digitsStarHashAndUppercaseLettersAreUnchanged() {
        for (ch in "0123456789*#ABCD") {
            assertEquals("'$ch' must pass through unchanged", ch, normalizeSipDtmf(ch))
        }
    }

    @Test
    fun invalidDigitsNormalizeToNull() {
        for (ch in invalidDigits) {
            assertNull("'$ch' must be rejected", normalizeSipDtmf(ch))
        }
    }

    @Test
    fun sendDtmfOnceNormalizesBeforeSending() {
        val listener = RecordingVoipListener()
        val sent = mutableListOf<Char>()
        assertTrue(listener.sendDtmfOnce('a') { tone -> sent += tone; true })
        assertTrue(listener.sendDtmfOnce('5') { tone -> sent += tone; true })
        assertTrue(listener.sendDtmfOnce('#') { tone -> sent += tone; true })
        assertEquals(listOf('A', '5', '#'), sent)
        assertTrue(listener.logs.isEmpty())
    }

    @Test
    fun sendDtmfOnceInvalidDigitNeverSendsAndLogsGenericLine() {
        for (ch in invalidDigits) {
            val listener = RecordingVoipListener()
            val sent = mutableListOf<Char>()
            assertFalse(
                "'$ch' must report refusal",
                listener.sendDtmfOnce(ch) { tone -> sent += tone; true }
            )
            assertTrue("'$ch' must not be sent", sent.isEmpty())
            assertEquals(listOf("SIP: invalid DTMF digit"), listener.logs)
        }
    }

    @Test
    fun sendDtmfOnceFalseResultLogsGenericFailureOnce() {
        val listener = RecordingVoipListener()
        var attempts = 0
        assertFalse(listener.sendDtmfOnce('7') { attempts++; false })
        assertEquals(1, attempts)
        assertEquals(listOf("DTMF send failed"), listener.logs)
    }

    @Test
    fun holdGuardDecidesSendOnlyWhenNotHeld() {
        assertEquals(DtmfHoldGuard.Decision.RefuseHeld, DtmfHoldGuard.decide(held = true))
        assertEquals(DtmfHoldGuard.Decision.Send, DtmfHoldGuard.decide(held = false))
    }

    @Test
    fun sendDtmfOnceHeldRefusesBeforeSendingExactlyOnceWithoutDigit() {
        val listener = RecordingVoipListener()
        var attempts = 0
        assertFalse(listener.sendDtmfOnce('7', held = true) { attempts++; true })
        assertEquals(0, attempts)
        assertEquals(listOf("DTMF refused: call on hold"), listener.logs)
        assertFalse("refusal line must never contain the pressed digit", listener.logs.any { '7' in it })
    }

    @Test
    fun sendDtmfOnceHeldRefusalIsExactlyOncePerPress() {
        val listener = RecordingVoipListener()
        var attempts = 0
        repeat(2) {
            assertFalse(listener.sendDtmfOnce('7', held = true) { attempts++; true })
        }
        assertEquals(0, attempts)
        assertEquals(
            listOf("DTMF refused: call on hold", "DTMF refused: call on hold"),
            listener.logs,
        )
    }

    @Test
    fun sendDtmfOnceHeldWithInvalidDigitStillOnlyLogsHoldRefusalAndNeverSends() {
        val listener = RecordingVoipListener()
        var attempts = 0
        assertFalse(listener.sendDtmfOnce('x', held = true) { attempts++; true })
        assertEquals(0, attempts)
        assertEquals(listOf("DTMF refused: call on hold"), listener.logs)
    }

    @Test
    fun sendDtmfOnceEndedCallRefusedBeforeSend() {
        val listener = RecordingVoipListener()
        assertFalse(
            listener.sendDtmfOnce('7', ended = true) { true }
        )
        assertEquals(listOf("DTMF refused: call ended"), listener.logs)
        assertFalse("digit must not appear in logs", listener.logs.any { '7' in it })
    }

    @Test
    fun sendDtmfOnceEndedCallRefusalIsExactlyOncePerPress() {
        val listener = RecordingVoipListener()
        repeat(2) {
            assertFalse(listener.sendDtmfOnce('7', ended = true) { true })
        }
        assertEquals(
            listOf("DTMF refused: call ended", "DTMF refused: call ended"),
            listener.logs,
        )
    }

    @Test
    fun sendDtmfOnceEndedWithHeldStillRefusesHold() {
        val listener = RecordingVoipListener()
        assertFalse(listener.sendDtmfOnce('7', held = true, ended = true) { true })
        assertEquals(listOf("DTMF refused: call on hold"), listener.logs)
    }

    @Test
    fun sendDtmfOnceEndedWithInvalidDigitStillOnlyLogsEndedRefusal() {
        val listener = RecordingVoipListener()
        assertFalse(listener.sendDtmfOnce('x', ended = true) { true })
        assertEquals(listOf("DTMF refused: call ended"), listener.logs)
    }

    @Test
    fun sendDtmfOnceActiveCallSendsAsBefore() {
        val listener = RecordingVoipListener()
        val sent = mutableListOf<Char>()
        assertTrue(listener.sendDtmfOnce('7', held = false) { tone -> sent += tone; true })
        assertEquals(listOf('7'), sent)
        assertTrue(listener.logs.isEmpty())
    }

    @Test
    fun sendDtmfOnceThrowingSendLogsGenericFailureOnceWithoutLeak() {
        val listener = RecordingVoipListener()
        var attempts = 0
        assertFalse(listener.sendDtmfOnce('3') {
            attempts++
            error("secret digit 3")
        })
        assertEquals(1, attempts)
        assertEquals(listOf("DTMF send failed"), listener.logs)
        assertFalse(listener.logs.any { "secret" in it })
    }
}
