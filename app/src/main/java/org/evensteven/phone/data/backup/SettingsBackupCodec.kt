package org.evensteven.phone.data.backup

import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Why a backup file could not be read. The UI maps each to plain language. */
enum class BackupFailure { NOT_A_BACKUP, DAMAGED, NEWER_VERSION, PASSPHRASE_REQUIRED, WRONG_PASSPHRASE, WRITE_FAILED }

class BackupException(val failure: BackupFailure) : Exception(failure.name)

/**
 * Backup file envelope (issue #783). Platform crypto only, no hand-written primitives:
 * key = PBKDF2-HMAC-SHA256 (600,000 iterations, 16-byte random salt) -> AES-256-GCM
 * (12-byte random nonce, 128-bit tag). The header fields are bound as GCM associated
 * data, so changing the version, salt or iteration count fails authentication.
 *
 * With a passphrase the whole payload (settings, lines, credentials, texts, pictures) is encrypted.
 * Without one the file is a plain envelope and the caller must have left credentials, texts and pictures out.
 */
object SettingsBackupCodec {
    const val FORMAT = "evensteven-settings-backup"
    /** Payload field carrying the Built-in Tailscale node state (base64). Protected files only. */
    const val NODE_STATE_FIELD = "tsNodeState"
    /** Payload fields carrying texts and pictures (issue #987). Passphrase-protected files only. */
    const val MESSAGES_FIELD = "messages"
    const val PICTURES_FIELD = "pictures"
    /**
     * Version 2 adds the texts and pictures parts (issue #987). An older app refuses a v2 file
     * with [BackupFailure.NEWER_VERSION] instead of silently dropping them; v1 files still restore.
     */
    const val VERSION = 2
    const val KDF = "PBKDF2WithHmacSHA256"
    const val CIPHER = "AES-256-GCM"
    const val ITERATIONS = 600_000
    const val MIN_ACCEPTED_ITERATIONS = 100_000
    const val MAX_ACCEPTED_ITERATIONS = 1_000_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    /** Room for picture parts (issue #987): one sent picture is up to ~1.3 MB, base64 inside JSON adds a third. */
    const val MAX_FILE_BYTES = 32 * 1024 * 1024

    private val random = SecureRandom()

    /** Minimal passphrase rule enforced by the codec; the UI shows a stronger hint. */
    const val MIN_PASSPHRASE_CHARS = 8

    fun encrypt(payload: JSONObject, passphrase: CharArray): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_CHARS) { "passphrase too short" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val saltB64 = b64(salt)
        val aad = aad(VERSION, KDF, ITERATIONS, saltB64)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, ITERATIONS), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(payload.toString().toByteArray(StandardCharsets.UTF_8))
        return capped(JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("encrypted", true)
            .put("kdf", KDF)
            .put("iterations", ITERATIONS)
            .put("salt", saltB64)
            .put("cipher", CIPHER)
            .put("nonce", b64(nonce))
            .put("ciphertext", b64(ct))
            .toString(2)
            .toByteArray(StandardCharsets.UTF_8))
    }

    /** Plain envelope; [payload] must not contain credentials, the Tailscale node state, texts or pictures. */
    fun plain(payload: JSONObject): ByteArray {
        require(!hasProtectedParts(payload)) { "protected data must never be in a plain backup" }
        return plainEnvelope(payload)
    }

    /** Parts that only a passphrase-protected file may carry. */
    private fun hasProtectedParts(payload: JSONObject): Boolean {
        val sip = payload.optJSONObject("sip")
        val rows = sip?.optJSONArray("sipAccounts")
        val rowSecrets = rows?.let { accounts ->
            (0 until accounts.length()).any { index ->
                val row = accounts.optJSONObject(index) ?: return@any false
                listOf("password", "signalingProxyPassword", "turnRelayPassword").any { row.optString(it).isNotEmpty() }
            }
        } == true
        return payload.has(NODE_STATE_FIELD) || payload.has("simNames") ||
            payload.has(MESSAGES_FIELD) || payload.has(PICTURES_FIELD) ||
            sip?.has("credentials") == true || rowSecrets
    }

    private fun plainEnvelope(payload: JSONObject): ByteArray = capped(JSONObject()
        .put("format", FORMAT)
        .put("version", VERSION)
        .put("encrypted", false)
        .put("payload", payload)
        .toString(2)
        .toByteArray(StandardCharsets.UTF_8))

    /** Never write a file this codec would refuse to read back. */
    private fun capped(bytes: ByteArray): ByteArray {
        check(bytes.size <= MAX_FILE_BYTES) { "backup too large" }
        return bytes
    }

    /** Reads only the envelope header: does the file need a passphrase? Never decrypts. */
    fun isEncrypted(file: ByteArray): Boolean = parseEnvelope(file).getBoolean("encrypted")

    fun decrypt(file: ByteArray, passphrase: CharArray?): JSONObject {
        val env = parseEnvelope(file)
        if (!env.getBoolean("encrypted")) {
            val payload = env.optJSONObject("payload") ?: throw BackupException(BackupFailure.DAMAGED)
            // This app never writes these without a passphrase, so the file was altered: refuse it.
            if (hasProtectedParts(payload)) throw BackupException(BackupFailure.DAMAGED)
            return payload
        }
        if (passphrase == null || passphrase.isEmpty()) throw BackupException(BackupFailure.PASSPHRASE_REQUIRED)
        try {
            val salt = java.util.Base64.getDecoder().decode(env.getString("salt"))
            val nonce = java.util.Base64.getDecoder().decode(env.getString("nonce"))
            val ct = java.util.Base64.getDecoder().decode(env.getString("ciphertext"))
            val iterations = env.getInt("iterations")
            if (env.getString("kdf") != KDF || env.getString("cipher") != CIPHER ||
                salt.size != SALT_BYTES || nonce.size != NONCE_BYTES || ct.size < TAG_BITS / 8 ||
                iterations !in MIN_ACCEPTED_ITERATIONS..MAX_ACCEPTED_ITERATIONS
            ) throw BackupException(BackupFailure.DAMAGED)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(passphrase, salt, iterations),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(aad(env.getInt("version"), KDF, iterations, env.getString("salt")))
            val plain = cipher.doFinal(ct)
            try {
                return JSONObject(String(plain, StandardCharsets.UTF_8))
            } finally {
                plain.fill(0)
            }
        } catch (e: BackupException) {
            throw e
        } catch (_: AEADBadTagException) {
            throw BackupException(BackupFailure.WRONG_PASSPHRASE)
        } catch (_: JSONException) {
            throw BackupException(BackupFailure.DAMAGED)
        } catch (_: IllegalArgumentException) {
            throw BackupException(BackupFailure.DAMAGED)
        } catch (_: GeneralSecurityException) {
            throw BackupException(BackupFailure.WRONG_PASSPHRASE)
        }
    }

    private fun parseEnvelope(file: ByteArray): JSONObject {
        if (file.size > MAX_FILE_BYTES) throw BackupException(BackupFailure.NOT_A_BACKUP)
        val env = try {
            JSONObject(String(file, StandardCharsets.UTF_8))
        } catch (_: JSONException) {
            throw BackupException(BackupFailure.NOT_A_BACKUP)
        } catch (_: StackOverflowError) {
            throw BackupException(BackupFailure.NOT_A_BACKUP)
        }
        if (env.optString("format") != FORMAT) throw BackupException(BackupFailure.NOT_A_BACKUP)
        val version = env.optInt("version", -1)
        if (version > VERSION) throw BackupException(BackupFailure.NEWER_VERSION)
        if (version < 1 || !env.has("encrypted")) throw BackupException(BackupFailure.DAMAGED)
        if (env.opt("encrypted") !is Boolean) throw BackupException(BackupFailure.DAMAGED)
        return env
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            val raw = SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES").also { raw.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    private fun aad(version: Int, kdf: String, iterations: Int, saltB64: String): ByteArray =
        "$FORMAT|$version|$kdf|$iterations|$CIPHER|$saltB64".toByteArray(StandardCharsets.UTF_8)

    private fun b64(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)
}
