package org.evensteven.phone.messaging

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull

class SmsLengthTest {
    private val cyrillic = "ж"
    private val emoji = "😀"
    private val eu = "€"

    // ── utf8Bytes ──────────────────────────────────────────────────

    @Test
    fun `latin chars = 1 byte each`() = assertEquals(160, SmsLength.utf8Bytes("a".repeat(160)))
    @Test
    fun `cyrillic chars = 2 bytes each`() = assertEquals(140, SmsLength.utf8Bytes(cyrillic.repeat(70)))
    @Test
    fun `emoji = 4 bytes each`() = assertEquals(40, SmsLength.utf8Bytes(emoji.repeat(10)))

    @Test
    fun `mixture 159 chars with one cyrillic = 160 bytes`() =
        assertEquals(160, SmsLength.utf8Bytes("a".repeat(158) + cyrillic))
    @Test
    fun `mixture 160 chars with one cyrillic = 161 bytes`() =
        assertEquals(161, SmsLength.utf8Bytes("a".repeat(159) + cyrillic))
    @Test
    fun `mixture 157 chars with one emoji = 160 bytes`() =
        assertEquals(160, SmsLength.utf8Bytes("a".repeat(156) + emoji))
    @Test
    fun `mixture 158 chars with one emoji = 161 bytes`() =
        assertEquals(161, SmsLength.utf8Bytes("a".repeat(157) + emoji))
    @Test
    fun `2048 bytes pass and 2049 bytes do not`() {
        assertEquals(2048, SmsLength.utf8Bytes("a".repeat(2048)))
        assertEquals(2049, SmsLength.utf8Bytes("a".repeat(2049)))
    }
    @Test
    fun `2048 chars with one cyrillic letter = 2049 bytes`() =
        assertEquals(2049, SmsLength.utf8Bytes("a".repeat(2047) + cyrillic))
    @Test
    fun `lone surrogate counts as the one byte toByteArray gives it`() =
        assertEquals(1, SmsLength.utf8Bytes("\uD800"))

    // ── count gsm7 / parts ───────────────────────────────────────

    @Test
    fun `160 GSM chars = 1 part`() {
        val c = SmsLength.count("a".repeat(160))
        assertTrue(c.gsm7)
        assertEquals(1, c.parts)
        assertEquals(160, c.units)
        assertEquals(160, c.perPart)
    }
    @Test
    fun `161 GSM chars = 2 parts`() {
        val c = SmsLength.count("a".repeat(161))
        assertTrue(c.gsm7)
        assertEquals(2, c.parts)
        assertEquals(153, c.perPart)
    }
    @Test
    fun `306 GSM chars = 2 parts`() = assertEquals(2, SmsLength.count("a".repeat(306)).parts)
    @Test
    fun `307 GSM chars = 3 parts`() = assertEquals(3, SmsLength.count("a".repeat(307)).parts)
    @Test
    fun `bracket chars count two septets each`() {
        val c = SmsLength.count("[[")
        assertTrue(c.gsm7)
        assertEquals(4, c.units)
        assertEquals(1, c.parts)
    }
    @Test
    fun `ten brackets in 160 chars = 160 bytes, 170 septets, 2 parts`() {
        val text = "[".repeat(10) + "A".repeat(150)
        val c = SmsLength.count(text)
        assertEquals(160, c.chars)
        assertEquals(160, c.utf8Bytes)
        assertTrue(c.gsm7)
        assertEquals(170, c.units)
        assertEquals(2, c.parts)
    }
    @Test
    fun `e-acute is GSM-7 1 septet 2 bytes`() {
        val c = SmsLength.count("é")
        assertEquals(1, c.chars)
        assertEquals(2, c.utf8Bytes)
        assertTrue(c.gsm7)
        assertEquals(1, c.units)
        assertEquals(1, c.parts)
    }
    @Test
    fun `euro is GSM-7 extension 2 septets 3 bytes`() {
        val c = SmsLength.count(eu)
        assertEquals(1, c.chars)
        assertEquals(3, c.utf8Bytes)
        assertTrue(c.gsm7)
        assertEquals(2, c.units)
        assertEquals(1, c.parts)
    }
    @Test
    fun `152 Latin + euro = 154 septets fits one part`() {
        val c = SmsLength.count("A".repeat(152) + eu)
        assertEquals(154, c.units)
        assertEquals(160, c.perPart)
        assertEquals(1, c.parts)
    }
    @Test
    fun `ext-char exactly at 153 boundary moves to next part`() {
        // 306 septets would be 2 full parts of 153 by plain division, but the
        // euro at septets 153-154 cannot straddle part 1, so it moves whole
        // to part 2 and the last Latin char needs a third part.
        val c = SmsLength.count("A".repeat(152) + eu + "A".repeat(152))
        assertEquals(306, c.units)
        assertEquals(153, c.perPart)
        assertEquals(3, c.parts)
    }

    // ── count ucs2 / parts ───────────────────────────────────────

    @Test
    fun `70 emoji-free UCS-2 chars = 1 part`() {
        val text = cyrillic.repeat(70)
        val c = SmsLength.count(text)
        assertEquals(70, c.chars)
        assertEquals(140, c.utf8Bytes)
        assertFalse(c.gsm7)
        assertEquals(70, c.units)
        assertEquals(1, c.parts)
    }
    @Test
    fun `71 UCS-2 chars = 2 parts`() {
        val c = SmsLength.count(cyrillic.repeat(71))
        assertFalse(c.gsm7)
        assertEquals(2, c.parts)
    }
    @Test
    fun `134 UCS-2 chars = 2 parts`() = assertEquals(2, SmsLength.count(cyrillic.repeat(134)).parts)
    @Test
    fun `135 UCS-2 chars = 3 parts`() = assertEquals(3, SmsLength.count(cyrillic.repeat(135)).parts)
    @Test
    fun `surrogate pair at 67 boundary moves to next part`() {
        // 134 units would be 2 full parts of 67 by plain division, but the
        // pair at units 67-68 cannot straddle part 1, so it moves whole to
        // part 2 and the last Latin char needs a third part.
        val c = SmsLength.count("A".repeat(66) + "🎉" + "A".repeat(66))
        assertEquals(133, c.chars)
        assertEquals(134, c.units)
        assertEquals(67, c.perPart)
        assertEquals(3, c.parts)
    }
    @Test
    fun `empty text = 0 parts`() {
        val c = SmsLength.count("")
        assertEquals(0, c.chars)
        assertEquals(0, c.units)
        assertEquals(0, c.utf8Bytes)
        assertEquals(0, c.parts)
    }

    // ── composerHint ──────────────────────────────────────────────

    @Test
    fun `119 chars hidden`() {
        val h = SmsLength.composerHint("a".repeat(119), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.SIP)
        assertFalse(h.show)
        assertNull(h.limitBytes)
    }
    @Test
    fun `120 chars shown`() {
        val h = SmsLength.composerHint("a".repeat(120), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.SIP)
        assertTrue(h.show)
    }
    @Test
    fun `show counts characters not bytes`() {
        val h = SmsLength.composerHint(cyrillic.repeat(70), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.SIP)
        assertEquals(140, h.bytes)
        assertEquals(70, h.chars)
        assertFalse(h.show)
    }
    @Test
    fun `2 parts shown`() {
        val h = SmsLength.composerHint("a".repeat(161), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.PROVIDER)
        assertTrue(h.show)
    }
    @Test
    fun `overLimit when too-large`() {
        val h = SmsLength.composerHint("a".repeat(2049), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.TOO_LARGE)
        assertTrue(h.overLimit)
    }
    @Test
    fun `token limit is 2048 bytes with a picture`() {
        val h = SmsLength.composerHint("a".repeat(200), true, LineMessaging(true, false),
            ProviderSendPolicy.Way.PROVIDER)
        assertEquals(2048, h.limitBytes)
        assertFalse(h.overLimit)
    }
    // #949: the direct port's limit without a picture is 160 characters
    // (String.length), not 160 or 2048 bytes, so the hint claims no byte
    // limit on a token-only line. The old tests pinned a byte limit here.
    @Test
    fun `token-only short text without a picture claims no byte limit`() {
        val h = SmsLength.composerHint("a".repeat(100), false, LineMessaging(true, false),
            ProviderSendPolicy.Way.PROVIDER)
        assertNull(h.limitBytes)
        assertFalse(h.overLimit)
    }
    @Test
    fun `token-only multi-part text of 160 bytes or less claims no byte limit`() {
        for (text in listOf(cyrillic.repeat(80), "[".repeat(81))) {
            assertEquals(ProviderSendPolicy.Way.PROVIDER, ProviderSendPolicy.chooseFor("2265550100", text, emptyList(),
                LineMessaging(true, false), ProviderSendPolicy.LongTextRoute.TOKEN_ONE_MESSAGE))
            val h = SmsLength.composerHint(text, false, LineMessaging(true, false), ProviderSendPolicy.Way.PROVIDER)
            assertEquals(2, h.parts)
            assertNull(h.limitBytes)
            // 80 or 81 characters: the port sends them, so not over limit.
            assertFalse(h.overLimit)
        }
    }
    @Test
    fun `token-only hint follows the port at 160 and 161 characters, emoji included`() {
        val tokenOnly = LineMessaging(true, false)
        // The port compares String.length: an emoji counts as two.
        assertFalse(SmsLength.composerHint("a".repeat(160), false, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertTrue(SmsLength.composerHint("a".repeat(161), false, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertFalse(SmsLength.composerHint("a".repeat(158) + emoji, false, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertTrue(SmsLength.composerHint("a".repeat(159) + emoji, false, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        // Bytes are not the port's unit: 100 Cyrillic letters are 200 bytes
        // but 100 characters, and they go out.
        assertFalse(SmsLength.composerHint(cyrillic.repeat(100), false, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        // With a picture the port allows up to 2048 characters.
        assertFalse(SmsLength.composerHint("a".repeat(161), true, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertFalse(SmsLength.composerHint("a".repeat(159) + emoji, true, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertFalse(SmsLength.composerHint("a".repeat(2048), true, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        assertTrue(SmsLength.composerHint("a".repeat(2049), true, tokenOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
        // Not routed to the token port (SIP way): the token limit does not apply.
        assertFalse(SmsLength.composerHint("a".repeat(161), false, tokenOnly,
            ProviderSendPolicy.Way.SIP).overLimit)
    }
    @Test
    fun `relay-only hint keeps the 2048 byte limit without a picture`() {
        val relayOnly = LineMessaging(false, true)
        val h = SmsLength.composerHint("a".repeat(161), false, relayOnly,
            ProviderSendPolicy.Way.PROVIDER)
        assertEquals(2048, h.limitBytes)
        assertFalse(h.overLimit)
        assertTrue(SmsLength.composerHint("a".repeat(2049), false, relayOnly,
            ProviderSendPolicy.Way.PROVIDER).overLimit)
    }
}
