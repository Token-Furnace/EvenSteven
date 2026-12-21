package org.evensteven.phone.simcap.adb

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey

class AdbProtocolTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun cnxnHeaderVector() {
        val m = AdbMessage(AdbMessage.A_CNXN, 0x01000000, 0x100000, "host::\u0000".toByteArray())
        val e = AdbMessage.encode(m)
        // CNXN, version, maxdata, len 7, checksum of "host::\0", magic ~CNXN
        assertEquals("434e584e" + "00000001" + "00001000" + "07000000" + "ff020000".let { String.format("%08x", Integer.reverseBytes(checksumOf("host::\u0000"))) } + "bcb1a7b1" + hex("host::\u0000".toByteArray()), hex(e))
        assertEquals(24 + 7, e.size)
    }
    private fun checksumOf(s: String) = s.toByteArray().sumOf { it.toInt() and 0xff }

    @Test fun roundTrip() {
        val m = AdbMessage(AdbMessage.A_WRTE, 3, 9, byteArrayOf(1, 2, 3, 4))
        val r = AdbMessage.read(ByteArrayInputStream(AdbMessage.encode(m)))
        assertEquals(AdbMessage.A_WRTE, r.command); assertEquals(3, r.arg0); assertEquals(9, r.arg1); assertArrayEquals(m.data, r.data)
    }

    @Test fun rejectsBadMagicChecksumAndOversize() {
        val good = AdbMessage.encode(AdbMessage(AdbMessage.A_WRTE, 1, 2, byteArrayOf(5, 5)))
        fun fails(b: ByteArray, max: Int = 1 shl 20) = try { AdbMessage.read(ByteArrayInputStream(b), max); false } catch (_: IOException) { true }
        val badMagic = good.copyOf(); badMagic[20] = 0; assertTrue(fails(badMagic))
        val badSum = good.copyOf(); badSum[24] = 9; assertTrue(fails(badSum))
        assertTrue(fails(good, max = 1))
        // checksum 0 is accepted (version >= 0x01000001 skips it)
        val noSum = AdbMessage.encode(AdbMessage(AdbMessage.A_WRTE, 1, 2, byteArrayOf(5, 5)), withChecksum = false)
        assertEquals(2, AdbMessage.read(ByteArrayInputStream(noSum)).data.size)
    }

    /** Fake adbd: STLS upgrade then an exec service that streams two chunks and closes. */
    private class FakeAdbd(val demandAuth: Boolean = false) : AdbTransport {
        val toServer = PipedOutputStream(); val fromClient = PipedInputStream(toServer, 1 shl 20)
        val toClient = PipedOutputStream(); val clientIn = PipedInputStream(toClient, 1 shl 20)
        override var input: InputStream = clientIn
        override var output: OutputStream = toServer
        @Volatile var upgraded = false
        @Volatile var openedService: String? = null
        @Volatile var gotQuit = false
        val t = Thread {
            try {
                val cn = AdbMessage.read(fromClient); require(cn.command == AdbMessage.A_CNXN)
                if (demandAuth) { AdbMessage.write(toClient, AdbMessage(AdbMessage.A_AUTH, 1, 0, ByteArray(20))); return@Thread }
                AdbMessage.write(toClient, AdbMessage(AdbMessage.A_STLS, AdbMessage.STLS_VERSION, 0))
                require(AdbMessage.read(fromClient).command == AdbMessage.A_STLS)
                while (!upgraded) Thread.sleep(5)
                AdbMessage.write(toClient, AdbMessage(AdbMessage.A_CNXN, AdbMessage.VERSION_SKIP_CHECKSUM, 4096, "device::ro.product.name=x;features=shell_v2".toByteArray()), false)
                val open = AdbMessage.read(fromClient); openedService = String(open.data).trimEnd('\u0000')
                AdbMessage.write(toClient, AdbMessage(AdbMessage.A_OKAY, 77, open.arg0), false)
                AdbMessage.write(toClient, AdbMessage(AdbMessage.A_WRTE, 77, open.arg0, byteArrayOf(1, 2, 3)), false)
                require(AdbMessage.read(fromClient).command == AdbMessage.A_OKAY)
                val q = AdbMessage.read(fromClient)
                if (q.command == AdbMessage.A_WRTE) { gotQuit = q.data[0] == 'Q'.code.toByte(); AdbMessage.write(toClient, AdbMessage(AdbMessage.A_OKAY, 77, open.arg0), false) }
                AdbMessage.write(toClient, AdbMessage(AdbMessage.A_CLSE, 77, open.arg0), false)
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        override fun upgradeToTls() { upgraded = true }
        override fun close() { toServer.close() }
    }

    @Test fun connectUpgradesTlsOpensExecAndStreams() {
        val d = FakeAdbd(); val c = AdbConnection(d); c.connect()
        assertTrue(d.upgraded); assertEquals(4096, c.maxPayload); assertTrue(c.banner.startsWith("device::"))
        val s = c.open("exec:echo hi")
        assertArrayEquals(byteArrayOf(1, 2, 3), s.readChunk())
        s.write(byteArrayOf('Q'.code.toByte()))
        assertNull(s.readChunk())
        d.t.join(2000)
        assertEquals("exec:echo hi", d.openedService); assertTrue(d.gotQuit)
    }

    @Test fun unpairedKeyIsReported() {
        val d = FakeAdbd(demandAuth = true)
        try { AdbConnection(d).connect(); fail() } catch (_: AdbNotPairedException) {}
    }

    @Test fun androidPubkeyStructMatchesAdbLayout() {
        val kp = AdbKeys.generate(); val pub = kp.public as RSAPublicKey
        val s = AdbKeys.androidPubkeyStruct(pub)
        assertEquals(524, s.size)
        val bb = java.nio.ByteBuffer.wrap(s).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, bb.int)
        val n0inv = bb.int.toLong() and 0xffffffffL
        val n = pub.modulus
        assertEquals(BigInteger.valueOf(-1).mod(BigInteger.ONE.shiftLeft(32)),
            BigInteger.valueOf(n0inv).multiply(n.mod(BigInteger.ONE.shiftLeft(32))).mod(BigInteger.ONE.shiftLeft(32)))
        val nb = ByteArray(256); bb.get(nb); assertEquals(n, BigInteger(1, nb.reversedArray()))
        val rb = ByteArray(256); bb.get(rb)
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), BigInteger(1, rb.reversedArray()))
        assertEquals(65537, bb.int)
        val text = String(AdbKeys.adbPublicKeyText(pub, "t@h"), Charsets.US_ASCII)
        assertTrue(text.endsWith(" t@h\u0000"))
    }

    @Test fun selfSignedCertificateParsesAndVerifies() {
        val kp = AdbKeys.generate()
        val cert = AdbKeys.selfSignedCertificate(kp)
        cert.verify(kp.public); cert.checkValidity()
        assertEquals(kp.public, cert.publicKey)
    }
}
