package org.evensteven.phone.sip

import java.util.Random
import org.evensteven.phone.sip.Socks5Handshake.FailureCategory
import org.evensteven.phone.sip.Socks5Handshake.State
import org.evensteven.phone.sip.Socks5Handshake.Step
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class Socks5HandshakeTest {
    private val target = Socks5Target.Domain("registrar.example", 5061)

    @Test
    fun `greeting offers no auth and user pass`() {
        val machine = Socks5Handshake(target)
        assertArrayEquals(byteArrayOf(0x05, 0x02, 0x00, 0x02), machine.start())
    }

    @Test
    fun `no auth happy path is parsed byte by byte`() {
        val machine = Socks5Handshake(target)
        machine.start()

        val partialMethod = machine.onBytes(byteArrayOf(0x05))
        assertEquals(State.GREETING_SENT, partialMethod.state)
        assertNull(partialMethod.nextBytesToSend)

        val method = machine.onBytes(byteArrayOf(0x00))
        assertEquals(State.CONNECT_SENT, method.state)
        assertArrayEquals(expectedConnectRequest(target), method.requireBytes())

        val reply = successReply()
        reply.forEachIndexed { index, byte ->
            val step = machine.onBytes(byteArrayOf(byte))
            assertNull(step.nextBytesToSend)
            if (index == reply.lastIndex) {
                assertEquals(State.ESTABLISHED, step.state)
                assertNull(step.failureCategory)
            } else {
                assertEquals(State.CONNECT_SENT, step.state)
            }
        }
    }

    @Test
    fun `user pass path emits rfc1929 request before connect`() {
        val credentials = Socks5Credentials("alice", "s3cret")
        val machine = Socks5Handshake(target, credentials)
        machine.start()

        assertEquals(State.GREETING_SENT, machine.onBytes(byteArrayOf(0x05)).state)
        val auth = machine.onBytes(byteArrayOf(0x02))
        assertEquals(State.AUTH_SENT, auth.state)
        assertArrayEquals(
            byteArrayOf(0x01, 0x05) +
                "alice".toByteArray(Charsets.UTF_8) +
                byteArrayOf(0x06) +
                "s3cret".toByteArray(Charsets.UTF_8),
            auth.requireBytes(),
        )

        val connect = machine.onBytes(byteArrayOf(0x01, 0x00))
        assertEquals(State.CONNECT_SENT, connect.state)
        assertArrayEquals(expectedConnectRequest(target), connect.requireBytes())

        assertEquals(State.ESTABLISHED, machine.onBytes(successReply()).state)
    }

    @Test
    fun `method selection refusal is a category only failure`() {
        val machine = Socks5Handshake(target)
        machine.start()

        val step = machine.onBytes(byteArrayOf(0x05, 0xFF.toByte()))

        assertEquals(State.FAILED, step.state)
        assertEquals(FailureCategory.MethodSelectionRefused, step.failureCategory)
        assertNull(step.nextBytesToSend)
    }

    @Test
    fun `auth refusal keeps no credential material`() {
        val machine = Socks5Handshake(target, Socks5Credentials("alice", "s3cret"))
        machine.start()
        machine.onBytes(byteArrayOf(0x05, 0x02))

        val step = machine.onBytes(byteArrayOf(0x01, 0x01))

        assertEquals(State.FAILED, step.state)
        assertEquals(FailureCategory.AuthenticationRefused, step.failureCategory)
        assertNull(step.nextBytesToSend)
    }

    @Test
    fun `connect rep refusal is preserved as a category`() {
        val machine = Socks5Handshake(target)
        machine.start()
        machine.onBytes(byteArrayOf(0x05, 0x00))

        val step = machine.onBytes(
            byteArrayOf(0x05, 0x05, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
        )

        assertEquals(State.FAILED, step.state)
        val failure = step.failureCategory as FailureCategory.ConnectRefused
        assertEquals(5, failure.replyCode)
        assertEquals("ConnectRefused(reply=0x05)", failure.toString())
    }

    @Test
    fun `malformed version and address type are category only failures`() {
        val badVersion = Socks5Handshake(target)
        badVersion.start()
        val versionStep = badVersion.onBytes(byteArrayOf(0x04, 0x00))
        assertEquals(State.FAILED, versionStep.state)
        assertEquals(FailureCategory.Malformed, versionStep.failureCategory)

        val badAddressType = Socks5Handshake(target)
        badAddressType.start()
        badAddressType.onBytes(byteArrayOf(0x05, 0x00))
        val addressStep = badAddressType.onBytes(byteArrayOf(0x05, 0x00, 0x00, 0x09))
        assertEquals(State.FAILED, addressStep.state)
        assertEquals(FailureCategory.Malformed, addressStep.failureCategory)
    }

    @Test
    fun `domain connect reply is buffered across one byte chunks`() {
        val machine = Socks5Handshake(target)
        machine.start()
        machine.onBytes(byteArrayOf(0x05, 0x00))

        val reply = byteArrayOf(
            0x05, 0x00, 0x00, 0x03, 0x03, 'a'.code.toByte(), 'b'.code.toByte(),
            'c'.code.toByte(), 0x01, 0xBB.toByte(),
        )
        reply.forEachIndexed { index, byte ->
            val step = machine.onBytes(byteArrayOf(byte))
            assertNull(step.failureCategory)
            if (index == reply.lastIndex) {
                assertEquals(State.ESTABLISHED, step.state)
            } else {
                assertEquals(State.CONNECT_SENT, step.state)
            }
        }
    }

    @Test
    fun `trailing bytes after established are ignored`() {
        val machine = establishedMachine()

        val step = machine.onBytes(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte()))

        assertEquals(State.ESTABLISHED, step.state)
        assertNull(step.failureCategory)
        assertNull(step.nextBytesToSend)
    }

    @Test
    fun `close before established is truncated`() {
        val machine = Socks5Handshake(target)
        machine.start()
        machine.onBytes(byteArrayOf(0x05))

        val closed = machine.onClose()

        assertEquals(State.FAILED, closed.state)
        assertEquals(FailureCategory.Truncated, closed.failureCategory)
    }

    @Test
    fun `close after established keeps established and close after failure keeps category`() {
        assertEquals(State.ESTABLISHED, establishedMachine().onClose().state)

        val refused = Socks5Handshake(target)
        refused.start()
        refused.onBytes(byteArrayOf(0x05, 0xFF.toByte()))
        val closed = refused.onClose()
        assertEquals(State.FAILED, closed.state)
        assertEquals(FailureCategory.MethodSelectionRefused, closed.failureCategory)
    }

    @Test
    fun `every truncation of the golden sequences is safe and fails closed`() {
        val noAuthGolden = byteArrayOf(0x05, 0x00) + successReply()
        val userPassGolden =
            byteArrayOf(0x05, 0x02, 0x01, 0x00) + successReply()

        assertTruncations(noAuthGolden)
        assertTruncations(userPassGolden, Socks5Credentials("user", "pass"))
    }

    @Test
    fun `arbitrary byte chunks never throw`() {
        val random = Random(0x5EEDL)
        repeat(250) {
            val machine = Socks5Handshake(target, Socks5Credentials("user", "pass"))
            machine.start()
            repeat(8) {
                val chunk = ByteArray(random.nextInt(33))
                random.nextBytes(chunk)
                machine.onBytes(chunk)
            }
            machine.onClose()
        }

        for (value in 0..255) {
            val machine = Socks5Handshake(target)
            machine.start()
            machine.onBytes(byteArrayOf(value.toByte()))
            machine.onClose()
        }
    }

    @Test
    fun `diagnostics never contain credentials or target`() {
        val credentials = Socks5Credentials("alice", "top-secret")
        val privateTarget = Socks5Target.Domain("private.example", 1080)
        val machine = Socks5Handshake(privateTarget, credentials)
        machine.start()
        machine.onBytes(byteArrayOf(0x05, 0x02))
        val failed = machine.onBytes(byteArrayOf(0x01, 0x01))

        val diagnostics = listOf(
            machine.toString(),
            credentials.toString(),
            privateTarget.toString(),
            failed.toString(),
            failed.failureCategory.toString(),
        ).joinToString(" ")

        assertFalse(diagnostics.contains("alice"))
        assertFalse(diagnostics.contains("top-secret"))
        assertFalse(diagnostics.contains("private.example"))
    }

    private fun establishedMachine(): Socks5Handshake {
        val machine = Socks5Handshake(target)
        machine.start()
        machine.onBytes(byteArrayOf(0x05, 0x00))
        machine.onBytes(successReply())
        return machine
    }

    private fun assertTruncations(
        golden: ByteArray,
        credentials: Socks5Credentials? = null,
    ) {
        for (length in 0..golden.size) {
            val fresh = Socks5Handshake(target, credentials)
            fresh.start()
            var offset = 0
            while (offset < length) {
                val chunkSize = minOf(1 + (offset % 3), length - offset)
                fresh.onBytes(golden.copyOfRange(offset, offset + chunkSize))
                offset += chunkSize
            }

            val closed = fresh.onClose()
            if (length == golden.size) {
                assertEquals(State.ESTABLISHED, closed.state)
                assertNull(closed.failureCategory)
            } else {
                assertEquals(State.FAILED, closed.state)
                assertEquals(FailureCategory.Truncated, closed.failureCategory)
            }
        }
    }

    private fun expectedConnectRequest(destination: Socks5Target.Domain): ByteArray {
        val host = destination.host.toByteArray(Charsets.UTF_8)
        val port = destination.port
        return byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()) +
            host +
            byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    private fun successReply(): ByteArray =
        byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0x13, 0xC6.toByte())

    private fun Step.requireBytes(): ByteArray = requireNotNull(nextBytesToSend)
}
