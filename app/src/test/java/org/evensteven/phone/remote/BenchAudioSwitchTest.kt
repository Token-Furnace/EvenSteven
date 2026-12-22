package org.evensteven.phone.remote

import org.evensteven.phone.model.AudioRoute
import org.evensteven.remotecontrol.Ed25519SignatureVerifier
import org.evensteven.remotecontrol.GuardOutcome
import org.evensteven.remotecontrol.RemoteControlEnvelope
import org.evensteven.remotecontrol.RemoteControlEnvelopeGuard
import org.evensteven.remotecontrol.RemoteControlSignatureVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class BenchAudioSwitchTest {
    private val now = 1_000_000L
    private val bench = newKey()

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** The same guard and key selection as the running app. */
    private fun guard(benchKey: ByteArray?, enrolled: Map<String, ByteArray> = emptyMap(), on: Boolean = false) =
        RemoteControlEnvelopeGuard(
            verifier = RemoteControlSignatureVerifier { id, payload, signature ->
                Ed25519SignatureVerifier(BenchAudioSwitch.verifierKeys(on, { enrolled }, benchKey))
                    .verify(id, payload, signature)
            },
            clockMs = { now },
        )

    private fun request(signer: KeyPair?, keyId: String = "bench", requestId: String = "r1", nonce: String = "n1") =
        RemoteControlEnvelope(requestId, now, nonce, keyId, "bench.audio", null, "{\"op\":\"take\"}", "").let { e ->
            if (signer == null) return@let e
            val signature = Signature.getInstance("Ed25519").apply {
                initSign(signer.private)
                update(e.canonicalSigningPayload())
            }.sign()
            e.copy(signatureBase64 = Base64.getEncoder().encodeToString(signature))
        }

    private fun accepted(guard: RemoteControlEnvelopeGuard, e: RemoteControlEnvelope) =
        guard.evaluate(e) is GuardOutcome.Accepted

    @Test fun `request signed with the bench key is accepted`() =
        assertTrue(accepted(guard(bench.public.encoded), request(bench)))

    @Test fun `unsigned request is refused`() =
        assertFalse(accepted(guard(bench.public.encoded), request(null)))

    @Test fun `wrong key is refused`() =
        assertFalse(accepted(guard(bench.public.encoded), request(newKey())))

    @Test fun `replayed request is not accepted again`() {
        val g = guard(bench.public.encoded)
        assertTrue(accepted(g, request(bench)))
        assertFalse(accepted(g, request(bench)))
        assertFalse("same nonce, new request", accepted(g, request(bench, requestId = "r2")))
    }

    @Test fun `changed payload is refused`() =
        assertFalse(accepted(guard(bench.public.encoded), request(bench).copy(payloadCanonicalJson = "{\"op\":\"release\"}")))

    @Test fun `without a bench key nothing is accepted`() =
        assertFalse(accepted(guard(null), request(bench)))

    @Test fun `bench build does not switch enrolled keys on`() {
        val other = newKey()
        val enrolled = mapOf("lab" to other.public.encoded)
        assertFalse(accepted(guard(bench.public.encoded, enrolled, on = false), request(other, keyId = "lab")))
        assertTrue(accepted(guard(bench.public.encoded, enrolled, on = true), request(other, keyId = "lab")))
    }

    @Test fun `an enrolled key cannot take the reserved bench id`() {
        val other = newKey()
        val g = guard(bench.public.encoded, mapOf("bench" to other.public.encoded), on = true)
        assertFalse(accepted(g, request(other)))
    }

    @Test fun `bench key and bench actions belong together`() {
        assertNull(BenchAudioSwitch.refusal("bench", "bench.audio", hasBenchKey = true))
        assertNotNull(BenchAudioSwitch.refusal("lab", "bench.audio", hasBenchKey = true))
        assertNotNull(BenchAudioSwitch.refusal("bench", "act", hasBenchKey = true))
        assertNotNull(BenchAudioSwitch.refusal("bench", "session.stop", hasBenchKey = true))
        assertNotNull(BenchAudioSwitch.refusal("bench", "bench.audio", hasBenchKey = false))
        assertNull("other keys keep working", BenchAudioSwitch.refusal("lab", "seen", hasBenchKey = false))
    }

    @Test fun `key only from a debug build with a well-formed key`() {
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bench.public.encoded.takeLast(32).toByteArray())
        assertTrue(bench.public.encoded.contentEquals(BenchAudioSwitch.keyFor(true, raw)))
        assertNull("release", BenchAudioSwitch.keyFor(false, raw))
        assertNull(BenchAudioSwitch.keyFor(true, ""))
        assertNull(BenchAudioSwitch.keyFor(true, "c2hvcnQ"))
    }

    @Test fun `payload and route`() {
        assertEquals(BenchAudioSwitch.Op.TAKE, BenchAudioSwitch.parse("{\"op\":\"take\"}"))
        assertNull(BenchAudioSwitch.parse("{\"op\":\"speaker\"}"))
        assertNull(BenchAudioSwitch.parse("not json"))
        val all = AudioRoute.entries.toSet()
        assertEquals(AudioRoute.BLUETOOTH, BenchAudioSwitch.routeFor(BenchAudioSwitch.Op.TAKE, all))
        assertEquals(AudioRoute.WIRED_HEADSET, BenchAudioSwitch.routeFor(BenchAudioSwitch.Op.RELEASE, all))
        assertEquals(AudioRoute.EARPIECE, BenchAudioSwitch.routeFor(BenchAudioSwitch.Op.RELEASE, all - AudioRoute.WIRED_HEADSET))
        assertNull(BenchAudioSwitch.routeFor(BenchAudioSwitch.Op.STATUS, all))
    }
}
