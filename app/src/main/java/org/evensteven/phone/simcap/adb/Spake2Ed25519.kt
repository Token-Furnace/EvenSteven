package org.evensteven.phone.simcap.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Clean-room SPAKE2 over edwards25519, byte-compatible in design with the
 * BoringSSL `spake25519` that AOSP adb pairing links against
 * (https://github.com/google/boringssl/blob/master/crypto/curve25519/spake25519.cc).
 * Written from that file's algorithm description only; no GPL code is copied.
 *
 * Variable-time BigInteger arithmetic: acceptable here because the peer is
 * adbd on the same handset (localhost), the secret is a one-shot six digit
 * pairing code, and no remote timing oracle exists. Do not reuse elsewhere.
 *
 * Known-answer interop with a real adbd is UNTESTED (BoringSSL ships no fixed
 * vectors: "TODO(agl): add tests with fixed vectors", spake25519_test.cc).
 */
class Spake2Ed25519(
    private val isClient: Boolean,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
    /** Test hook: fixed 64 random bytes in place of the ephemeral secret. */
    private val fixedPrivateSeed: ByteArray? = null,
) {
    private var privateScalar: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null

    /** Role alice (client) masks with M; bob (server) masks with N. */
    fun generateMessage(password: ByteArray): ByteArray {
        check(myMsg == null) { "message already generated" }
        val seed = fixedPrivateSeed ?: ByteArray(64).also { random.nextBytes(it) }
        // reduce mod l, then multiply by the cofactor 8 so it clears torsion later.
        val priv = leInt(seed).mod(L).shiftLeft(3)
        privateScalar = priv
        val pw = MessageDigest.getInstance("SHA-512").digest(password)
        passwordHash = pw
        var s = leInt(pw).mod(L)
        // BoringSSL "password_scalar hack": add multiples of l until divisible by 8.
        // Peer-visible effect only differs by small-order points that cancel.
        var order = L
        for (bit in 0..2) {
            if (s.testBit(bit)) s = s.add(order)
            order = order.shiftLeft(1)
        }
        check(s.and(BigInteger.valueOf(7)) == BigInteger.ZERO)
        passwordScalar = s
        val p = Ed.scalarMulBase(priv)
        val mask = Ed.mul(if (isClient) Ed.M else Ed.N, s)
        val msg = Ed.encode(Ed.add(p, mask))
        myMsg = msg
        return msg.copyOf()
    }

    /** Returns the 64-byte SPAKE2 key (SHA-512 transcript hash); null if their message is invalid. */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        val mine = myMsg ?: error("generateMessage first")
        if (theirMsg.size != 32) return null
        val q = Ed.decode(theirMsg) ?: return null
        val peersMask = Ed.mul(if (isClient) Ed.N else Ed.M, passwordScalar!!)
        val unmasked = Ed.add(q, Ed.negate(peersMask))
        val dh = Ed.encode(Ed.mul(unmasked, privateScalar!!))
        val sha = MessageDigest.getInstance("SHA-512")
        fun upd(b: ByteArray) {
            var l = b.size.toLong()
            val le = ByteArray(8) { val v = (l and 0xff).toByte(); l = l shr 8; v }
            sha.update(le); sha.update(b)
        }
        if (isClient) {
            upd(myName); upd(theirName); upd(mine); upd(theirMsg)
        } else {
            upd(theirName); upd(myName); upd(theirMsg); upd(mine)
        }
        upd(dh)
        upd(passwordHash!!)
        return sha.digest()
    }

    companion object {
        val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))

        internal fun leInt(b: ByteArray): BigInteger {
            val r = ByteArray(b.size) { b[b.size - 1 - it] }
            return BigInteger(1, r)
        }
    }
}

/** Minimal affine edwards25519 arithmetic (complete formulas, a = -1). */
internal object Ed {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val I: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    data class Pt(val x: BigInteger, val y: BigInteger)

    val IDENTITY = Pt(BigInteger.ZERO, BigInteger.ONE)

    // Standard base point (RFC 8032 section 5.1).
    val B: Pt = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        decodeY(y, sign = 0)!!
    }

    // SPAKE2 constants from BoringSSL spake25519.cc header comment.
    val N: Pt = decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!
    val M: Pt = decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!

    fun add(a: Pt, b: Pt): Pt {
        val x1y2 = a.x.multiply(b.y); val y1x2 = a.y.multiply(b.x)
        val y1y2 = a.y.multiply(b.y); val x1x2 = a.x.multiply(b.x)
        val dxy = D.multiply(x1x2).multiply(y1y2).mod(P)
        val x3 = x1y2.add(y1x2).multiply(BigInteger.ONE.add(dxy).modInverse(P)).mod(P)
        val y3 = y1y2.add(x1x2).multiply(BigInteger.ONE.subtract(dxy).mod(P).modInverse(P)).mod(P)
        return Pt(x3, y3)
    }

    fun negate(a: Pt) = Pt(a.x.negate().mod(P), a.y)

    fun mul(p: Pt, k: BigInteger): Pt {
        var r = IDENTITY
        var q = p
        for (i in 0 until k.bitLength()) {
            if (k.testBit(i)) r = add(r, q)
            q = add(q, q)
        }
        return r
    }

    fun scalarMulBase(k: BigInteger) = mul(B, k)

    fun onCurve(p: Pt): Boolean {
        val x2 = p.x.multiply(p.x).mod(P); val y2 = p.y.multiply(p.y).mod(P)
        return y2.subtract(x2).subtract(BigInteger.ONE).subtract(D.multiply(x2).multiply(y2)).mod(P) == BigInteger.ZERO
    }

    fun encode(p: Pt): ByteArray {
        val out = ByteArray(32)
        val yb = p.y.toByteArray() // big endian, possibly with sign byte
        for (i in 0 until 32) {
            val idx = yb.size - 1 - i
            out[i] = if (idx >= 0) yb[idx] else 0
        }
        if (p.x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    fun decode(b: ByteArray): Pt? {
        if (b.size != 32) return null
        val sign = (b[31].toInt() ushr 7) and 1
        val c = b.copyOf(); c[31] = (c[31].toInt() and 0x7f).toByte()
        val y = Spake2Ed25519.leInt(c)
        if (y >= P) return null
        return decodeY(y, sign)
    }

    private fun decodeY(y: BigInteger, sign: Int): Pt? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) x = x.multiply(I).mod(P)
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) return null
        if (x == BigInteger.ZERO && sign == 1) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
        return Pt(x, y)
    }

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
