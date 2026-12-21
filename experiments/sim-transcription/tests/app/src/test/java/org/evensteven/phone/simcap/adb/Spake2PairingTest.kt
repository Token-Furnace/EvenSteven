package org.evensteven.phone.simcap.adb

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.math.BigInteger
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class Spake2PairingTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun h(s: String) = Ed.hex(s)

    @Test fun constantsAreOnCurveAndBasePointHasOrderL() {
        assertTrue(Ed.onCurve(Ed.B)); assertTrue(Ed.onCurve(Ed.M)); assertTrue(Ed.onCurve(Ed.N))
        assertEquals(Ed.IDENTITY, Ed.mul(Ed.B, Spake2Ed25519.L))
        // M and N encodings round-trip (BoringSSL spake25519.cc header)
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", hex(Ed.encode(Ed.M)))
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", hex(Ed.encode(Ed.N)))
    }

    @Test fun basePointEncodingMatchesRfc8032() {
        assertEquals("5866666666666666666666666666666666666666666666666666666666666666", hex(Ed.encode(Ed.B)))
    }

    @Test fun rfc8032PublicKeyVector() {
        // RFC 8032 7.1 TEST 1: secret scalar after clamping -> public key d75a98...
        val seed = h("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val hh = java.security.MessageDigest.getInstance("SHA-512").digest(seed).copyOf(32)
        hh[0] = (hh[0].toInt() and 248).toByte(); hh[31] = (hh[31].toInt() and 127 or 64).toByte()
        val a = Spake2Ed25519.leInt(hh)
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", hex(Ed.encode(Ed.scalarMulBase(a))))
    }

    private fun pair(pwC: String, pwS: String): Pair<ByteArray, ByteArray?> {
        val c = Spake2Ed25519(true, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME)
        val s = Spake2Ed25519(false, PairingProtocol.SERVER_NAME, PairingProtocol.CLIENT_NAME)
        val mc = c.generateMessage(pwC.toByteArray()); val ms = s.generateMessage(pwS.toByteArray())
        assertEquals(32, mc.size)
        return c.processMessage(ms)!! to s.processMessage(mc)
    }

    @Test fun sameCodeGivesSameKey() {
        repeat(3) { val (a, b) = pair("123456", "123456"); assertEquals(64, a.size); assertArrayEquals(a, b) }
    }

    @Test fun differentCodeGivesDifferentKey() {
        val (a, b) = pair("123456", "123457"); assertFalse(a.contentEquals(b))
    }

    @Test fun fixedSeedIsDeterministic() {
        fun msg() = Spake2Ed25519(true, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME, fixedPrivateSeed = ByteArray(64) { it.toByte() })
            .generateMessage("000000".toByteArray())
        assertArrayEquals(msg(), msg())
    }

    @Test fun invalidPeerMessagesAreRejected() {
        val c = Spake2Ed25519(true, PairingProtocol.CLIENT_NAME, PairingProtocol.SERVER_NAME)
        c.generateMessage("1".toByteArray())
        assertNull(c.processMessage(ByteArray(31)))
        // y = p (non-canonical) must not decode
        assertNull(c.processMessage(h("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")))
    }

    @Test fun hkdfRfc5869Case3() {
        val okm = PairingProtocol.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", hex(okm))
    }

    @Test fun packetRoundTripAndHeaderLayout() {
        val p = PairingProtocol.encodePacket(PairingProtocol.TYPE_PEER_INFO, byteArrayOf(9, 8, 7))
        assertEquals("0101" + "00000003" + "090807", hex(p))
        val r = PairingProtocol.readPacket(ByteArrayInputStream(p))
        assertEquals(1, r.type); assertArrayEquals(byteArrayOf(9, 8, 7), r.payload)
    }

    @Test fun packetValidationMatchesAdbd() {
        fun bad(hexStr: String) = try { PairingProtocol.readPacket(ByteArrayInputStream(h(hexStr))); false } catch (e: IOException) { true }
        assertTrue(bad("0200" + "00000001" + "00"))       // version 2
        assertTrue(bad("0105" + "00000001" + "00"))       // unknown type
        assertTrue(bad("0100" + "00000000"))              // empty payload
        assertTrue(bad("0100" + "00004001" + "00"))       // > 16384
        assertTrue(bad("0100" + "00000005" + "0000"))     // truncated
    }

    @Test fun peerInfoIsFixed8192() {
        val pi = PairingProtocol.peerInfo(0, "abc".toByteArray())
        assertEquals(8192, pi.size)
        val (t, d) = PairingProtocol.peerInfoData(pi)
        assertEquals(0, t); assertEquals("abc", String(d))
    }

    @Test fun gcmCountersAdvanceAndRejectTamper() {
        val k = ByteArray(64) { 5 }
        val a = PairingProtocol.Cipher128(k); val b = PairingProtocol.Cipher128(k)
        val c1 = a.encrypt("x".toByteArray()); val c2 = a.encrypt("x".toByteArray())
        assertFalse(c1.contentEquals(c2)) // nonce differs per message
        assertEquals("x", String(b.decrypt(c1))); assertEquals("x", String(b.decrypt(c2)))
        c1[0] = (c1[0].toInt() xor 1).toByte()
        try { PairingProtocol.Cipher128(k).decrypt(c1); fail() } catch (_: IOException) {}
    }

    // ---- full pairing exchange, client and server both from our code, over pipes ----
    private class Chan(val i: java.io.InputStream, val o: java.io.OutputStream, val ekm: ByteArray) : PairingChannel {
        override val input get() = i; override val output get() = o
        override fun exportKeyingMaterial(label: String, length: Int): ByteArray {
            assertEquals("adb-label\u0000", label); assertEquals(64, length); return ekm
        }
    }

    private fun run(codeC: String, codeS: String, ekmS: ByteArray = ByteArray(64) { 7 }): Pair<PairingResult?, PairingResult?> {
        val c2s = PipedOutputStream(); val s2c = PipedOutputStream()
        val cin = PipedInputStream(s2c, 65536); val sin = PipedInputStream(c2s, 65536)
        val ekm = ByteArray(64) { 7 }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val cp = PairingProtocol.peerInfo(0, "client-key".toByteArray()); val sp = PairingProtocol.peerInfo(1, "server-guid".toByteArray())
            val fc = pool.submit(Callable { runCatching { PairingSession(Chan(cin, c2s, ekm), true, codeC, cp).run() }.getOrNull() })
            val fs = pool.submit(Callable { runCatching { PairingSession(Chan(sin, s2c, ekmS), false, codeS, sp).run() }.getOrNull() })
            return fc.get(20, java.util.concurrent.TimeUnit.SECONDS) to fs.get(20, java.util.concurrent.TimeUnit.SECONDS)
        } finally { pool.shutdownNow() }
    }

    @Test fun pairingExchangesPeerInfoWithRightCode() {
        val (c, s) = run("482913", "482913")
        assertEquals("server-guid", String(c!!.peerData)); assertEquals(1, c.peerType)
        assertEquals("client-key", String(s!!.peerData)); assertEquals(0, s.peerType)
    }

    @Test fun wrongCodeFailsAtPeerInfoDecrypt() {
        val (c, s) = run("482913", "000000")
        assertNull(c); assertNull(s)
    }

    @Test fun tlsExporterMismatchBreaksPairing() {
        val (c, s) = run("482913", "482913", ekmS = ByteArray(64) { 8 })
        assertNull(c); assertNull(s)
    }
}
