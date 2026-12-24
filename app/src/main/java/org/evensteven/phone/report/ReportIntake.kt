package org.evensteven.phone.report

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

/** What is known after the user tapped Send. */
sealed interface ReportOutcome {
    /** The intake stored the report and gave this receipt. The only outcome that means "delivered". */
    data class Accepted(val receipt: String) : ReportOutcome

    /** Nothing was stored. */
    data class Failed(val reason: Reason) : ReportOutcome

    /** The report left the phone, but no receipt came back. It may or may not be stored. */
    data class Unknown(val reason: Reason) : ReportOutcome

    enum class Reason { NO_CONNECTION, REFUSED, TOO_LONG }
}

/** Status and body of one answer. */
class ReportAnswer(val status: Int, val body: String)

/** Thrown when the request body cannot have reached the server. */
class NotConnectedException(cause: IOException) : IOException(cause)

fun interface ReportTransport {
    @Throws(IOException::class)
    fun post(path: String, headers: Map<String, String>, body: ByteArray): ReportAnswer
}

/** The key this install signs its reports with. */
interface ReportSigner {
    /** X.509 SubjectPublicKeyInfo. */
    fun publicKey(): ByteArray

    /** SHA256withECDSA, DER. */
    fun sign(message: ByteArray): ByteArray
}

/**
 * Issue #828: the private report intake, protocol version 1
 * (tools/report-intake/README.md). Fetch a challenge, sign it together with the
 * report, send both. Blocking: call it off the main thread, and only after the
 * user tapped Send. It never repeats a request by itself.
 */
class ReportIntake(private val transport: ReportTransport, private val signer: ReportSigner) {

    /**
     * The submission ID is made from the text, or from the text together with the
     * contact e-mail when the user gave one. So the same report from this install always has the
     * same ID, also after a restart, and the intake answers a repeat with the first receipt.
     */
    fun send(text: String, email: String? = null): ReportOutcome {
        if (!fits(text, email)) return ReportOutcome.Failed(ReportOutcome.Reason.TOO_LONG)
        val mail = email?.takeIf { it.isNotBlank() }
        if (mail != null && !ReportEmail.isValid(mail)) {
            return ReportOutcome.Failed(ReportOutcome.Reason.REFUSED)
        }
        val body = bodyFor(text, mail)

        // Up to here the report has not left the phone, so every problem means "failed".
        val headers = try {
            val answer = transport.post("/v1/challenge", emptyMap(), ByteArray(0))
            if (answer.status != 200) return ReportOutcome.Failed(reasonFor(answer.status))
            signedHeaders(JSONObject(answer.body).getString("challenge"), body)
        } catch (_: IOException) {
            return ReportOutcome.Failed(ReportOutcome.Reason.NO_CONNECTION)
        } catch (_: JSONException) {
            return ReportOutcome.Failed(ReportOutcome.Reason.REFUSED)
        } catch (_: GeneralSecurityException) {
            return ReportOutcome.Failed(ReportOutcome.Reason.REFUSED)
        } catch (_: RuntimeException) { // Android Keystore reports some failures this way
            return ReportOutcome.Failed(ReportOutcome.Reason.REFUSED)
        }

        return try {
            outcomeOf(transport.post("/v1/reports", headers, body))
        } catch (_: NotConnectedException) {
            ReportOutcome.Failed(ReportOutcome.Reason.NO_CONNECTION)
        } catch (_: IOException) {
            ReportOutcome.Unknown(ReportOutcome.Reason.NO_CONNECTION)
        }
    }

    private fun signedHeaders(challenge: String, body: ByteArray): Map<String, String> {
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val message = "evensteven-report-v1\n$challenge\n$bodyHash"
        val base64 = Base64.getEncoder()
        return mapOf(
            "Content-Type" to "application/json",
            "X-ES-Key" to base64.encodeToString(signer.publicKey()),
            "X-ES-Challenge" to challenge,
            "X-ES-Signature" to base64.encodeToString(signer.sign(message.toByteArray())),
        )
    }

    private fun outcomeOf(answer: ReportAnswer): ReportOutcome {
        val json = try { JSONObject(answer.body) } catch (_: JSONException) { JSONObject() }
        val reason = reasonFor(answer.status)
        return when (answer.status) {
            200, 201 -> json.optString("receipt").takeIf { RECEIPT.matches(it) && json.optString("status") == "accepted" }
                ?.let { ReportOutcome.Accepted(it) } ?: ReportOutcome.Unknown(reason)
            400, 401, 403, 413, 429 -> ReportOutcome.Failed(reason)
            // 409 is not a failure: "challenge_used" means this request arrived twice, and
            // "submission_changed" that a report with this ID is stored already.
            // 503 also covers a storage failure in the middle of saving. Anything else is not from our protocol.
            else -> ReportOutcome.Unknown(reason)
        }
    }

    private fun reasonFor(status: Int) =
        if (status == 413) ReportOutcome.Reason.TOO_LONG else ReportOutcome.Reason.REFUSED

    companion object {
        private const val ADDRESS = "https://reports.aitokenfurnace.com"

        /** Shown to the user as the destination. */
        val HOST = ADDRESS.removePrefix("https://")
        const val MAX_TEXT_BYTES = 16_000

        /** The intake's limit for the whole request; quotes and line breaks take two bytes in JSON. */
        const val MAX_BODY_BYTES = 24_000
        private val RECEIPT = Regex("ES-[0-9A-Z]{8}")

        fun fits(text: String, email: String? = null): Boolean =
            text.toByteArray().size <= MAX_TEXT_BYTES && bodyFor(text, email).size <= MAX_BODY_BYTES

        private fun bodyFor(text: String, email: String?): ByteArray {
            val json = JSONObject()
                .put("submissionId", submissionId(text, email).toString())
                .put("text", text)
            email?.takeIf { it.isNotBlank() }?.let { json.put("email", it) }
            return json.toString().toByteArray()
        }

        /**
         * Same report, same ID: with an e-mail the text alone is not enough.
         * The leading "0"/"1" keeps the two forms apart: without it, a report
         * whose text ends in "\n<address>" would get the same ID as the
         * shorter text sent with that address as its e-mail.
         */
        private fun submissionId(text: String, email: String?): UUID {
            val address = email?.takeIf { it.isNotBlank() }
            val seed = if (address != null) "1\n$text\n$address" else "0\n$text"
            return UUID.nameUUIDFromBytes(seed.toByteArray())
        }

        /** null in builds without a client certificate: they have no Send button and never contact the intake. */
        fun of(context: Context): ReportIntake? = from { context.assets.open(it) }

        internal fun from(openAsset: (String) -> InputStream): ReportIntake? =
            ReportClientCertificate.load(openAsset)?.let {
                ReportIntake(HttpsReportTransport(ADDRESS, it.socketFactory()), ReportInstallKey)
            }
    }
}
