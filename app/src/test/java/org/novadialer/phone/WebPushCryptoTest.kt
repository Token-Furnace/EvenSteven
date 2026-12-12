package org.novadialer.phone

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.novadialer.phone.push.WebPushCrypto
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec

class WebPushCryptoTest {

    // RFC 8291, section 5 and appendix A: the user agent's keys and the message it receives.
    private val rfcKeys = WebPushCrypto.Keys(
        privateKeyPkcs8 = pkcs8("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"),
        publicKey = WebPushCrypto.unb64(
            "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
        ),
        authSecret = WebPushCrypto.unb64("BTBZMqHH6r4Tts7J_aSIgg")
    )
    private val rfcBody = WebPushCrypto.unb64(
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6Tlz" +
            "AC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
    )

    @Test
    fun decrypt_rfc8291Example() {
        val plain = WebPushCrypto.decrypt(rfcBody, rfcKeys)
        assertEquals("When I grow up, I want to be a watermelon", plain?.toString(Charsets.UTF_8))
    }

    @Test
    fun decrypt_rejectsTamperedOrForeignMessages() {
        val tampered = rfcBody.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertNull(WebPushCrypto.decrypt(tampered, rfcKeys))
        assertNull(WebPushCrypto.decrypt(rfcBody, WebPushCrypto.generateKeys()))
        assertNull(WebPushCrypto.decrypt("plain wake-up".toByteArray(), rfcKeys))
        assertNull(WebPushCrypto.decrypt(ByteArray(0), rfcKeys))
    }

    @Test
    fun generateKeys_givesSubscriptionKeys() {
        val keys = WebPushCrypto.generateKeys()
        val pub = WebPushCrypto.unb64(keys.p256dh)
        assertEquals(65, pub.size)
        assertEquals(4.toByte(), pub[0])
        assertEquals(16, WebPushCrypto.unb64(keys.auth).size)
        assertArrayEquals(keys.publicKey, pub)
        assertTrue(!keys.p256dh.contains('=') && !keys.p256dh.contains('+') && !keys.p256dh.contains('/'))
    }

    @Test
    fun subscriptionJson_hasEndpointAndKeys() {
        val json = WebPushCrypto.subscriptionJson("https://ntfy.example.com/upAbC?up=1", rfcKeys)
        assertEquals(
            "{\"endpoint\":\"https://ntfy.example.com/upAbC?up=1\",\"keys\":{\"p256dh\":\"${rfcKeys.p256dh}\"," +
                "\"auth\":\"BTBZMqHH6r4Tts7J_aSIgg\"}}",
            json
        )
    }

    private fun pkcs8(rawPrivate: String): ByteArray {
        val spec = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val d = BigInteger(1, WebPushCrypto.unb64(rawPrivate))
        return KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(d, spec)).encoded
    }
}
