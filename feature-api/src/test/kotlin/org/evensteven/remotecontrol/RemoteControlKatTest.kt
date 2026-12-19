package org.evensteven.remotecontrol

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Known-answer tests for the #489 signing format decision (2026-12-18):
 * the normative bytes are [RemoteControlEnvelope.canonicalSigningPayload]
 * (length-prefixed fields, this file's guard). The same vectors live in
 * `remotecontrol/kat-vectors.json` (test resources) and are verified
 * independently by `scripts/test_remote_kat.py` for the Python CLI.
 * The embedded key is the RFC 8032 TEST 1 seed — TEST ONLY.
 */
class RemoteControlKatTest {

    private fun loadVectors(): JSONObject {
        val text = javaClass.getResourceAsStream("/remotecontrol/kat-vectors.json")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: error("kat-vectors.json resource missing")
        return JSONObject(text)
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[2 * i], 16) shl 4) + Character.digit(hex[2 * i + 1], 16)).toByte()
        }

    private fun ByteArray.toHex(): String =
        joinToString(separator = "") { "%02x".format(it) }

    @Test
    fun vectorsSignAndVerifyWithGuardFormat() {
        val doc = loadVectors()
        val testKey = doc.getJSONObject("testKey")
        val keyId = testKey.getString("keyId")
        val x509 = Base64.getDecoder().decode(testKey.getString("publicKeyX509Base64"))
        val verifier = Ed25519SignatureVerifier(mapOf(keyId to x509))

        // Independent JDK signing key from the test seed (PKCS8 Ed25519).
        val seed = hexToBytes(testKey.getString("seedHex"))
        val pkcs8 = hexToBytes("302e020100300506032b657004220420") + seed
        val privateKey = KeyFactory.getInstance("Ed25519")
            .generatePrivate(PKCS8EncodedKeySpec(pkcs8))

        val vectors = doc.getJSONArray("vectors")
        assertEquals(4, vectors.length())
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val envelope = RemoteControlEnvelope(
                requestId = v.getString("requestId"),
                timestampMs = v.getLong("timestampMs"),
                nonce = v.getString("nonce"),
                keyId = v.getString("keyId"),
                action = v.getString("action"),
                targetNumber = if (v.isNull("targetNumber")) null else v.getString("targetNumber"),
                payloadCanonicalJson = v.getString("payloadCanonicalJson"),
                signatureBase64 = v.getString("signatureBase64"),
            )
            val canonical = envelope.canonicalSigningPayload()
            assertEquals(
                "canonical bytes for ${v.getString("requestId")}",
                v.getString("canonicalPayloadHex"),
                canonical.toHex(),
            )

            val signer = Signature.getInstance("Ed25519")
            signer.initSign(privateKey)
            signer.update(canonical)
            val produced = Base64.getEncoder().encodeToString(signer.sign())

            val accepted = verifier.verify(keyId, canonical, envelope.signatureBase64)
            if (v.getBoolean("expectedValid")) {
                assertEquals("signature for ${v.getString("requestId")}", produced, envelope.signatureBase64)
                assertTrue("guard verifies ${v.getString("requestId")}", accepted)
            } else {
                assertFalse("tampered signature refused (${v.getString("requestId")})", accepted)
            }
        }
    }
}
