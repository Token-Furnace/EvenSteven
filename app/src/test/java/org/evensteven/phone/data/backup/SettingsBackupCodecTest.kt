package org.evensteven.phone.data.backup

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * JVM unit tests for [SettingsBackupCodec].
 *
 * Everything here is fake data: made-up passphrases and made-up "secrets" that
 * only exist to prove the encrypted envelope never leaks its plaintext.
 */
class SettingsBackupCodecTest {

    /** JSON as maps and lists, so equals() compares content (the Android JSONObject has no similar()). */
    private fun plainValue(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plainValue(value.get(it)) }
        is org.json.JSONArray -> (0 until value.length()).map { plainValue(value.get(it)) }
        else -> value
    }

    @Test
    fun roundTripRestoresPayloadContainingFakeSecrets() {
        val payload = secretPayload()
        val file = SettingsBackupCodec.encrypt(payload, PASSPHRASE.toCharArray())

        val restored = SettingsBackupCodec.decrypt(file, PASSPHRASE.toCharArray())

        assertEquals("payload should survive the round trip", plainValue(payload), plainValue(restored))
        assertEquals("FAKE-SIP-PASS-123", restored.getString("sipPassword"))
        assertEquals("tskey-auth-FAKE", restored.getString("tsKey"))
    }

    @Test
    fun wrongPassphraseReportsWrongPassphrase() {
        val file = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())

        assertBackupFailure(BackupFailure.WRONG_PASSPHRASE) {
            SettingsBackupCodec.decrypt(file, WRONG_PASSPHRASE.toCharArray())
        }
    }

    @Test
    fun flippedCiphertextByteIsRejected() {
        val file = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())
        val envelope = envelopeOf(file)
        val ciphertext = Base64.getDecoder().decode(envelope.getString("ciphertext"))
        ciphertext[0] = (ciphertext[0].toInt() xor 0x01).toByte()
        envelope.put("ciphertext", Base64.getEncoder().encodeToString(ciphertext))

        assertBackupFailure(BackupFailure.WRONG_PASSPHRASE) {
            SettingsBackupCodec.decrypt(envelope.toBytes(), PASSPHRASE.toCharArray())
        }
    }

    @Test
    fun changedHeaderFieldsAreRejected() {
        val file = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())

        // Version stays 1, only the iteration count changes: key and GCM associated data differ.
        val iterations = envelopeOf(file)
        assertEquals(SettingsBackupCodec.VERSION, iterations.getInt("version"))
        iterations.put("iterations", SettingsBackupCodec.ITERATIONS + 1)
        assertBackupFailure(BackupFailure.WRONG_PASSPHRASE) {
            SettingsBackupCodec.decrypt(iterations.toBytes(), PASSPHRASE.toCharArray())
        }

        // Same version, different but still valid 16-byte salt.
        val salt = envelopeOf(file)
        val saltBytes = Base64.getDecoder().decode(salt.getString("salt"))
        saltBytes[0] = (saltBytes[0].toInt() xor 0x01).toByte()
        salt.put("salt", Base64.getEncoder().encodeToString(saltBytes))
        assertBackupFailure(BackupFailure.WRONG_PASSPHRASE) {
            SettingsBackupCodec.decrypt(salt.toBytes(), PASSPHRASE.toCharArray())
        }
    }

    @Test
    fun versionAndFormatChecks() {
        val file = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())

        val newer = envelopeOf(file).put("version", SettingsBackupCodec.VERSION + 1)
        assertBackupFailure(BackupFailure.NEWER_VERSION) {
            SettingsBackupCodec.decrypt(newer.toBytes(), PASSPHRASE.toCharArray())
        }

        val zero = envelopeOf(file).put("version", 0)
        assertBackupFailure(BackupFailure.DAMAGED) {
            SettingsBackupCodec.decrypt(zero.toBytes(), PASSPHRASE.toCharArray())
        }

        val missing = envelopeOf(file)
        missing.remove("version")
        assertBackupFailure(BackupFailure.DAMAGED) {
            SettingsBackupCodec.decrypt(missing.toBytes(), PASSPHRASE.toCharArray())
        }

        assertBackupFailure(BackupFailure.NOT_A_BACKUP) {
            SettingsBackupCodec.decrypt("this is not a backup".toByteArray(UTF8), PASSPHRASE.toCharArray())
        }
        assertBackupFailure(BackupFailure.NOT_A_BACKUP) {
            SettingsBackupCodec.decrypt(ByteArray(0), PASSPHRASE.toCharArray())
        }
        assertBackupFailure(BackupFailure.NOT_A_BACKUP) {
            SettingsBackupCodec.decrypt(
                JSONObject().put("format", "some-other-app").toString().toByteArray(UTF8),
                PASSPHRASE.toCharArray()
            )
        }
    }

    @Test
    fun encryptedFileDoesNotContainPlaintextSecrets() {
        val sipSecret = "FAKE-SIP-PASS-123"
        val tsSecret = "tskey-auth-FAKE"
        val payload = JSONObject()
            .put("sipPassword", sipSecret)
            .put("tsKey", tsSecret)
            .put("host", "sip.example.invalid")
            .put("port", 5060)

        val file = SettingsBackupCodec.encrypt(payload, PASSPHRASE.toCharArray())

        // Sanity check: the helper really finds the needles in plaintext.
        assertTrue(containsBytes(payload.toString().toByteArray(UTF8), sipSecret.toByteArray(UTF8)))
        assertTrue(containsBytes(payload.toString().toByteArray(UTF8), tsSecret.toByteArray(UTF8)))

        val fileText = String(file, UTF8)
        assertFalse("envelope must not leak the SIP secret", fileText.contains(sipSecret))
        assertFalse("envelope must not leak the TS secret", fileText.contains(tsSecret))

        val ciphertext = Base64.getDecoder().decode(envelopeOf(file).getString("ciphertext"))
        assertFalse("ciphertext must not contain the SIP secret", containsBytes(ciphertext, sipSecret.toByteArray(UTF8)))
        assertFalse("ciphertext must not contain the TS secret", containsBytes(ciphertext, tsSecret.toByteArray(UTF8)))
        assertFalse("whole file must not contain the SIP secret", containsBytes(file, sipSecret.toByteArray(UTF8)))
        assertFalse("whole file must not contain the TS secret", containsBytes(file, tsSecret.toByteArray(UTF8)))
    }

    @Test
    fun plainEnvelopeRoundTripsWithoutSecrets() {
        val payload = JSONObject()
            .put("host", "sip.example.invalid")
            .put("port", 5060)
            .put("tls", true)

        val file = SettingsBackupCodec.plain(payload)

        assertFalse(SettingsBackupCodec.isEncrypted(file))
        assertEquals(plainValue(payload), plainValue(SettingsBackupCodec.decrypt(file, null)))
        assertEquals(plainValue(payload), plainValue(SettingsBackupCodec.decrypt(file, CharArray(0))))
    }

    @Test
    fun plainPayloadWithNodeStateIsRefusedOnWriteAndOnRead() {
        val payload = JSONObject().put(SettingsBackupCodec.NODE_STATE_FIELD, "QUFBQQ==")
        try {
            SettingsBackupCodec.plain(payload)
            fail("plain() must refuse a payload carrying node state")
        } catch (_: IllegalArgumentException) {
            // expected: node state may only ever live in a passphrase-protected file
        }
        // A tampered plain file built by hand must be refused on read, never honored.
        val tampered = JSONObject()
            .put("format", SettingsBackupCodec.FORMAT)
            .put("version", SettingsBackupCodec.VERSION)
            .put("encrypted", false)
            .put("payload", payload)
            .toString().toByteArray(UTF8)
        assertBackupFailure(BackupFailure.DAMAGED) {
            SettingsBackupCodec.decrypt(tampered, null)
        }
    }

    @Test
    fun encryptedNodeStateRoundTripsWithoutLeaking() {
        val fakeState = "FAKE-NODE-STATE-BYTES-0123456789"
        val payload = JSONObject()
            .put("host", "sip.example.invalid")
            .put(SettingsBackupCodec.NODE_STATE_FIELD, Base64.getEncoder().encodeToString(fakeState.toByteArray(UTF8)))
        val file = SettingsBackupCodec.encrypt(payload, PASSPHRASE.toCharArray())

        val fileText = String(file, UTF8)
        assertFalse("file must not leak the fake node state", fileText.contains(fakeState))
        assertFalse("file must not leak the base64 node state", fileText.contains(payload.getString(SettingsBackupCodec.NODE_STATE_FIELD)))
        assertFalse("file must not even name the node state", fileText.contains(SettingsBackupCodec.NODE_STATE_FIELD))
        val ciphertext = Base64.getDecoder().decode(envelopeOf(file).getString("ciphertext"))
        for (needle in listOf(SettingsBackupCodec.NODE_STATE_FIELD, payload.getString(SettingsBackupCodec.NODE_STATE_FIELD))) {
            assertFalse("ciphertext must not contain $needle", containsBytes(ciphertext, needle.toByteArray(UTF8)))
        }
        val restored = SettingsBackupCodec.decrypt(file, PASSPHRASE.toCharArray())
        assertEquals(
            payload.getString(SettingsBackupCodec.NODE_STATE_FIELD),
            restored.getString(SettingsBackupCodec.NODE_STATE_FIELD)
        )
    }

    @Test
    fun shortPassphraseIsRejectedOnEncrypt() {
        val tooShort = CharArray(SettingsBackupCodec.MIN_PASSPHRASE_CHARS - 1) { 'x' }
        try {
            SettingsBackupCodec.encrypt(secretPayload(), tooShort)
            fail("passphrase shorter than ${SettingsBackupCodec.MIN_PASSPHRASE_CHARS} must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun twoEncryptionsOfTheSamePayloadDiffer() {
        val payload = secretPayload()
        val first = SettingsBackupCodec.encrypt(payload, PASSPHRASE.toCharArray())
        val second = SettingsBackupCodec.encrypt(payload, PASSPHRASE.toCharArray())

        assertFalse("ciphertexts must differ", first.contentEquals(second))

        val firstEnvelope = envelopeOf(first)
        val secondEnvelope = envelopeOf(second)
        assertNotEquals(firstEnvelope.getString("salt"), secondEnvelope.getString("salt"))
        assertNotEquals(firstEnvelope.getString("nonce"), secondEnvelope.getString("nonce"))
        assertNotEquals(firstEnvelope.getString("ciphertext"), secondEnvelope.getString("ciphertext"))
    }

    @Test
    fun isEncryptedReflectsTheEnvelope() {
        val encrypted = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())
        val plain = SettingsBackupCodec.plain(JSONObject().put("host", "sip.example.invalid"))

        assertTrue(SettingsBackupCodec.isEncrypted(encrypted))
        assertFalse(SettingsBackupCodec.isEncrypted(plain))
    }

    @Test
    fun encryptedFileWithNullOrEmptyPassphraseNeedsAPassphrase() {
        val file = SettingsBackupCodec.encrypt(secretPayload(), PASSPHRASE.toCharArray())

        assertBackupFailure(BackupFailure.PASSPHRASE_REQUIRED) {
            SettingsBackupCodec.decrypt(file, null)
        }
        assertBackupFailure(BackupFailure.PASSPHRASE_REQUIRED) {
            SettingsBackupCodec.decrypt(file, CharArray(0))
        }
    }

    // --- helpers -----------------------------------------------------------

    private fun secretPayload(): JSONObject = JSONObject()
        .put("sipPassword", "FAKE-SIP-PASS-123")
        .put("tsKey", "tskey-auth-FAKE")
        .put("host", "sip.example.invalid")
        .put("port", 5060)
        .put("tls", true)

    private fun envelopeOf(file: ByteArray): JSONObject = JSONObject(String(file, UTF8))

    private fun JSONObject.toBytes(): ByteArray = toString().toByteArray(UTF8)

    private fun assertBackupFailure(expected: BackupFailure, block: () -> Unit) {
        try {
            block()
            fail("expected BackupException($expected) but nothing was thrown")
        } catch (e: BackupException) {
            assertEquals("unexpected backup failure", expected, e.failure)
        }
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (haystack.size < needle.size) return false
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }

    private companion object {
        const val PASSPHRASE = "correct-passphrase"
        const val WRONG_PASSPHRASE = "wrong-passphrase"
        val UTF8 = StandardCharsets.UTF_8
    }

    @Test
    fun plainFileWithCredentialsSimNamesOrSimLinesIsRefused() {
        val altered = listOf(
            JSONObject().put("sip", JSONObject().put("credentials", JSONObject().put("tailscaleAuthKey", "x"))),
            JSONObject().put("simNames", JSONObject()),
            JSONObject().put("simLines", JSONObject().put("1", "sim2:4:test:1:a:1:0")),
        )
        for (payload in altered) {
            assertTrue(runCatching { SettingsBackupCodec.plain(payload) }.isFailure)
            val file = JSONObject().put("format", SettingsBackupCodec.FORMAT).put("version", 1)
                .put("encrypted", false).put("payload", payload).toString().toByteArray()
            val failure = runCatching { SettingsBackupCodec.decrypt(file, null) }.exceptionOrNull()
            assertEquals(BackupFailure.DAMAGED, (failure as BackupException).failure)
        }
    }
}
