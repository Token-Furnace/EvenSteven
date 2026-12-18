package org.evensteven.phone.sip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Socks5CodecTest {

    private fun bytes(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    @Test
    fun greetingOffersNoAuthAndUsernamePasswordInOrder() {
        assertArrayEquals(
            bytes(0x05, 0x02, 0x00, 0x02),
            Socks5Codec.encodeGreeting(),
        )
    }

    @Test
    fun methodSelectionAcceptsNoAuthAndUserPass() {
        assertEquals(
            Socks5Codec.MethodResult.Selected(Socks5Codec.AuthMethod.NO_AUTH),
            Socks5Codec.parseMethodSelection(bytes(0x05, 0x00)),
        )
        assertEquals(
            Socks5Codec.MethodResult.Selected(Socks5Codec.AuthMethod.USERNAME_PASSWORD),
            Socks5Codec.parseMethodSelection(bytes(0x05, 0x02)),
        )
    }

    @Test
    fun methodSelectionNoAcceptableIsUnsupportedMethodCategory() {
        assertEquals(
            Socks5Codec.MethodResult.Failure(
                Socks5Codec.FailureCategory.UNSUPPORTED_METHOD,
                0xFF,
            ),
            Socks5Codec.parseMethodSelection(bytes(0x05, 0xFF)),
        )
        assertEquals(
            Socks5Codec.MethodResult.Failure(
                Socks5Codec.FailureCategory.UNSUPPORTED_METHOD,
                0x01,
            ),
            Socks5Codec.parseMethodSelection(bytes(0x05, 0x01)),
        )
    }

    @Test
    fun methodSelectionRejectsTruncatedExtraAndBadVersion() {
        assertEquals(
            Socks5Codec.MethodResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 1),
            Socks5Codec.parseMethodSelection(bytes(0x05)),
        )
        assertEquals(
            Socks5Codec.MethodResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 3),
            Socks5Codec.parseMethodSelection(bytes(0x05, 0x00, 0x00)),
        )
        assertEquals(
            Socks5Codec.MethodResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0x04),
            Socks5Codec.parseMethodSelection(bytes(0x04, 0x00)),
        )
        assertEquals(
            Socks5Codec.MethodResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.parseMethodSelection(ByteArray(0)),
        )
    }

    @Test
    fun userPassEncodingGoldenVector() {
        val result = Socks5Codec.encodeUserPass("user", "pass")
        assertTrue(result is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(
            bytes(
                0x01, 0x04, 0x75, 0x73, 0x65, 0x72,
                0x04, 0x70, 0x61, 0x73, 0x73,
            ),
            (result as Socks5Codec.EncodeResult.Encoded).bytes,
        )
    }

    @Test
    fun userPassRejectsEmptyAndOverlongFields() {
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeUserPass("", "pass"),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeUserPass("user", ""),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 256),
            Socks5Codec.encodeUserPass(ByteArray(256) { 'u'.code.toByte() }, byteArrayOf(1)),
        )
    }

    @Test
    fun connectIpv4GoldenVector() {
        val result = Socks5Codec.encodeConnect("192.0.2.10", 5061)
        assertTrue(result is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(
            bytes(0x05, 0x01, 0x00, 0x01, 0xC0, 0x00, 0x02, 0x0A, 0x13, 0xC5),
            (result as Socks5Codec.EncodeResult.Encoded).bytes,
        )
    }

    @Test
    fun connectDomainGoldenVector() {
        val result = Socks5Codec.encodeConnect("sip.example.com", 5061)
        assertTrue(result is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(
            bytes(
                0x05, 0x01, 0x00, 0x03, 0x0F,
                0x73, 0x69, 0x70, 0x2E, 0x65, 0x78, 0x61, 0x6D, 0x70, 0x6C, 0x65, 0x2E,
                0x63, 0x6F, 0x6D,
                0x13, 0xC5,
            ),
            (result as Socks5Codec.EncodeResult.Encoded).bytes,
        )
    }

    @Test
    fun connectIpv6GoldenVectorAndBracketedForm() {
        val expected = bytes(
            0x05, 0x01, 0x00, 0x04,
            0x20, 0x01, 0x0D, 0xB8,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01,
            0x13, 0xC5,
        )
        val plain = Socks5Codec.encodeConnect("2001:db8::1", 5061)
        assertTrue(plain is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(expected, (plain as Socks5Codec.EncodeResult.Encoded).bytes)

        val bracketed = Socks5Codec.encodeConnect("[2001:db8::1]", 5061)
        assertTrue(bracketed is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(expected, (bracketed as Socks5Codec.EncodeResult.Encoded).bytes)
    }

    @Test
    fun connectReusesSignalingRouteHostAndPortParsing() {
        val withEmbeddedPort = Socks5Codec.encodeConnect("192.0.2.10:5061", 5061)
        assertTrue(withEmbeddedPort is Socks5Codec.EncodeResult.Encoded)
        assertArrayEquals(
            bytes(0x05, 0x01, 0x00, 0x01, 0xC0, 0x00, 0x02, 0x0A, 0x13, 0xC5),
            (withEmbeddedPort as Socks5Codec.EncodeResult.Encoded).bytes,
        )

        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeConnect("192.0.2.10:5061", 5060),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeConnect("192.0.2.10", 0),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeConnect("bad host", 5061),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.encodeConnect("[2001:db8:::1]", 5061),
        )
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 256),
            Socks5Codec.encodeConnect("a".repeat(256), 5061),
        )
    }

    @Test
    fun replySuccessIpv4GoldenVector() {
        val result = Socks5Codec.parseReply(
            bytes(0x05, 0x00, 0x00, 0x01, 0xCB, 0x00, 0x71, 0x07, 0x1F, 0x90),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Success(
                Socks5Codec.BoundEndpoint(
                    Socks5Codec.BoundAddress.Ipv4("203.0.113.7"),
                    8080,
                ),
            ),
            result,
        )
    }

    @Test
    fun replySuccessDomainGoldenVector() {
        val result = Socks5Codec.parseReply(
            bytes(
                0x05, 0x00, 0x00, 0x03, 0x0B,
                0x72, 0x65, 0x6C, 0x61, 0x79, 0x2E, 0x6C, 0x6F, 0x63, 0x61, 0x6C,
                0x13, 0x88,
            ),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Success(
                Socks5Codec.BoundEndpoint(
                    Socks5Codec.BoundAddress.Domain("relay.local"),
                    5000,
                ),
            ),
            result,
        )
    }

    @Test
    fun replySuccessIpv6GoldenVector() {
        val result = Socks5Codec.parseReply(
            bytes(
                0x05, 0x00, 0x00, 0x04,
                0x20, 0x01, 0x0D, 0xB8,
                0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x01,
                0x01, 0xBB,
            ),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Success(
                Socks5Codec.BoundEndpoint(
                    Socks5Codec.BoundAddress.Ipv6("2001:db8::1"),
                    443,
                ),
            ),
            result,
        )
    }

    @Test
    fun replyFailurePreservesRepCodeAsRefusedCategory() {
        for (rep in 1..8) {
            val result = Socks5Codec.parseReply(
                bytes(0x05, rep, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            )
            assertEquals(
                Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.REFUSED, rep),
                result,
            )
        }
    }

    @Test
    fun replyRejectsTruncatedExtraAndUnsupportedAddressType() {
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 3),
            Socks5Codec.parseReply(bytes(0x05, 0x00, 0x00)),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 7),
            Socks5Codec.parseReply(bytes(0x05, 0x00, 0x00, 0x01, 0x7F, 0x00, 0x00)),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 11),
            Socks5Codec.parseReply(
                bytes(0x05, 0x00, 0x00, 0x01, 0x7F, 0x00, 0x00, 0x01, 0x1F, 0x90, 0x00),
            ),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 7),
            Socks5Codec.parseReply(
                bytes(0x05, 0x00, 0x00, 0x03, 0x0B, 0x72, 0x65),
            ),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            Socks5Codec.parseReply(bytes(0x05, 0x00, 0x00, 0x03, 0x00)),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.UNSUPPORTED_ADDRESS_TYPE, 0x05),
            Socks5Codec.parseReply(bytes(0x05, 0x00, 0x00, 0x05, 0x00)),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0x04),
            Socks5Codec.parseReply(
                bytes(0x04, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            ),
        )
        assertEquals(
            Socks5Codec.ReplyResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0x01),
            Socks5Codec.parseReply(
                bytes(0x05, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            ),
        )
    }

    @Test
    fun credentialBytesNeverRenderedInToStringOrFailures() {
        val username = "alice-SECRET-9f"
        val password = "hunter2-SECRET-7c"
        val encoded = Socks5Codec.encodeUserPass(username, password)
        assertTrue(encoded is Socks5Codec.EncodeResult.Encoded)
        assertEquals("Encoded(byteCount=35)", encoded.toString())
        assertFalse(encoded.toString().contains(username))
        assertFalse(encoded.toString().contains(password))

        val failure = Socks5Codec.encodeUserPass(username, "")
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            failure,
        )
        assertEquals("Failure(category=MALFORMED, code=0)", failure.toString())
        assertFalse(failure.toString().contains(username))
        assertFalse(failure.toString().contains(password))
    }

    @Test
    fun targetNeverRenderedInToStringOrFailures() {
        val target = "secret-target.example"
        val encoded = Socks5Codec.encodeConnect(target, 5061)
        assertTrue(encoded is Socks5Codec.EncodeResult.Encoded)
        assertFalse(encoded.toString().contains(target))
        assertEquals("Encoded(byteCount=28)", encoded.toString())

        val badTarget = "secret target"
        val failure = Socks5Codec.encodeConnect(badTarget, 5061)
        assertEquals(
            Socks5Codec.EncodeResult.Failure(Socks5Codec.FailureCategory.MALFORMED, 0),
            failure,
        )
        assertFalse(failure.toString().contains(badTarget))
        assertFalse(failure.toString().contains("secret"))
        assertEquals("Failure(category=MALFORMED, code=0)", failure.toString())
    }
}
