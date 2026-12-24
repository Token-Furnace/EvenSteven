package org.evensteven.phone.report

import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.evensteven.phone.report.ReportOutcome.Accepted
import org.evensteven.phone.report.ReportOutcome.Failed
import org.evensteven.phone.report.ReportOutcome.Reason.NO_CONNECTION
import org.evensteven.phone.report.ReportOutcome.Reason.REFUSED
import org.evensteven.phone.report.ReportOutcome.Reason.TOO_LONG
import org.evensteven.phone.report.ReportOutcome.Unknown
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Protocol version 1 as written in tools/report-intake/README.md. */
class ReportIntakeTest {

    private class Request(val path: String, val headers: Map<String, String>, val body: ByteArray)

    private val requests = mutableListOf<Request>()
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val signer = object : ReportSigner {
        override fun publicKey(): ByteArray = keys.public.encoded
        override fun sign(message: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run { initSign(keys.private); update(message); sign() }
    }
    private val challenge = ReportAnswer(200, """{"challenge":"abc.def","expiresAt":1}""")
    private val accepted = """{"receipt":"ES-0A1B2C3D","status":"accepted","expiresAt":1}"""

    private fun intake(first: () -> ReportAnswer = { challenge }, second: () -> ReportAnswer) = ReportIntake(
        { path, headers, body ->
            requests += Request(path, headers, body)
            if (path == "/v1/challenge") first() else second()
        },
        signer,
    )

    private fun answer(status: Int, body: String = "") = intake { ReportAnswer(status, body) }.send("text")

    @Test
    fun sendsTheExactTextWithASignedChallenge() {
        val text = "### Description\n\"50%\" / \\ größer \uD83D\uDE00\ttab"
        assertEquals(Accepted("ES-0A1B2C3D"), intake { ReportAnswer(201, accepted) }.send(text))

        val (first, second) = requests
        assertEquals("/v1/challenge", first.path)
        assertEquals(0, first.body.size)
        assertTrue(first.headers.isEmpty())

        assertEquals("/v1/reports", second.path)
        val json = JSONObject(String(second.body))
        assertEquals(setOf("submissionId", "text"), json.keys().asSequence().toSet())
        // The server accepts only this form. The value must stay the same in later versions of the app.
        assertTrue(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(json.getString("submissionId")))
        assertEquals(java.util.UUID.nameUUIDFromBytes("0\n$text".toByteArray()).toString(), json.getString("submissionId"))
        assertEquals(text, json.getString("text"))

        assertEquals(setOf("Content-Type", "X-ES-Key", "X-ES-Challenge", "X-ES-Signature"), second.headers.keys)
        assertEquals("application/json", second.headers["Content-Type"])
        assertEquals("abc.def", second.headers["X-ES-Challenge"])
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(second.headers["X-ES-Key"])))
        val hash = MessageDigest.getInstance("SHA-256").digest(second.body).joinToString("") { "%02x".format(it) }
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update("evensteven-report-v1\nabc.def\n$hash".toByteArray())
            verify(Base64.getDecoder().decode(second.headers["X-ES-Signature"]))
        }
        assertTrue(valid)
    }

    @Test
    fun everyAnswerToTheReport() {
        assertEquals(Accepted("ES-0A1B2C3D"), answer(200, accepted))
        assertEquals(Accepted("ES-0A1B2C3D"), answer(201, accepted))
        for (status in listOf(400, 401, 403, 429)) assertEquals("$status", Failed(REFUSED), answer(status))
        assertEquals(Failed(TOO_LONG), answer(413))
        assertEquals(Unknown(REFUSED), answer(409, """{"error":"submission_changed"}"""))
        assertEquals(Unknown(REFUSED), answer(409, """{"error":"challenge_used"}"""))
        for (status in listOf(302, 404, 500, 502, 503, 524)) assertEquals("$status", Unknown(REFUSED), answer(status))
    }

    @Test
    fun noReceiptMeansNoClaimOfDelivery() {
        for (body in listOf("", "<html>", "{}", """{"receipt":"","status":"accepted"}""", """{"receipt":"ES-0A1B2C3D"}""")) {
            assertEquals(body, Unknown(REFUSED), answer(201, body))
        }
    }

    @Test
    fun withoutAChallengeTheReportStaysOnThePhone() {
        for (status in listOf(302, 403, 429, 500, 503)) {
            assertEquals("$status", Failed(REFUSED), intake({ ReportAnswer(status, "") }) { error("sent") }.send("text"))
        }
        assertEquals(Failed(REFUSED), intake({ ReportAnswer(200, "<html>") }) { error("sent") }.send("text"))
        assertEquals(Failed(NO_CONNECTION), intake({ throw IOException() }) { error("sent") }.send("text"))
        assertTrue(requests.all { it.path == "/v1/challenge" && it.body.isEmpty() })
    }

    @Test
    fun aLostAnswerIsUnknownButALostConnectionIsNot() {
        assertEquals(Unknown(NO_CONNECTION), intake { throw java.net.SocketTimeoutException() }.send("text"))
        assertEquals(Failed(NO_CONNECTION), intake { throw NotConnectedException(IOException()) }.send("text"))
    }

    @Test
    fun keystoreFailureSendsNothing() {
        for (problem in listOf(ProviderException(), IllegalStateException(), java.security.KeyStoreException())) {
            val broken = object : ReportSigner {
                override fun publicKey(): ByteArray = throw problem
                override fun sign(message: ByteArray) = ByteArray(0)
            }
            val intake = ReportIntake({ path, _, _ -> if (path == "/v1/challenge") challenge else error("sent") }, broken)
            assertEquals(Failed(REFUSED), intake.send("text"))
        }
    }

    @Test
    fun theLimitCountsUtf8BytesAndNothingIsShortened() {
        assertTrue(ReportIntake.fits("x".repeat(16_000)))
        assertTrue(ReportIntake.fits("ß".repeat(8_000)))
        assertFalse(ReportIntake.fits("ß".repeat(8_000) + "x"))
        assertFalse(ReportIntake.fits("\"".repeat(12_000)))
        assertEquals(Failed(TOO_LONG), intake { error("sent") }.send("x".repeat(16_001)))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun sendsTheContactEmailWithTheReport() {
        val text = "### Description"
        val email = "user@example.com"
        assertEquals(Accepted("ES-0A1B2C3D"), intake { ReportAnswer(201, accepted) }.send(text, email))

        val second = requests.last()
        assertEquals("/v1/reports", second.path)
        val json = JSONObject(String(second.body))
        assertEquals(setOf("submissionId", "text", "email"), json.keys().asSequence().toSet())
        assertEquals(email, json.getString("email"))
        assertEquals(text, json.getString("text"))
        assertEquals(java.util.UUID.nameUUIDFromBytes("1\n$text\n$email".toByteArray()).toString(), json.getString("submissionId"))
    }

    @Test
    fun aBlankEmailIsNoEmailAtAll() {
        val text = "### Description"
        assertEquals(Accepted("ES-0A1B2C3D"), intake { ReportAnswer(201, accepted) }.send(text, ""))

        val json = JSONObject(String(requests.last().body))
        assertEquals(setOf("submissionId", "text"), json.keys().asSequence().toSet())
        assertEquals(java.util.UUID.nameUUIDFromBytes("0\n$text".toByteArray()).toString(), json.getString("submissionId"))
    }

    @Test
    fun aTextEndingInAnAddressDoesNotCollideWithThatAddressAsEmail() {
        val email = "a@b.co"
        intake { ReportAnswer(201, accepted) }.send("text\n$email")
        intake { ReportAnswer(201, accepted) }.send("text", email)
        val ids = requests.filter { it.path == "/v1/reports" }.map { JSONObject(String(it.body)).getString("submissionId") }
        assertEquals(2, ids.size)
        assertTrue(ids[0] != ids[1])
    }

    @Test
    fun theEmailChangesTheSubmissionIdButNotTheText() {
        val first = intake { ReportAnswer(201, accepted) }.send("text", "a@b.co")
        val second = intake { ReportAnswer(201, accepted) }.send("text", "c@d.co")
        assertEquals(Accepted("ES-0A1B2C3D"), first)
        assertEquals(Accepted("ES-0A1B2C3D"), second)
        val ids = requests.filter { it.path == "/v1/reports" }.map { JSONObject(String(it.body)).getString("submissionId") }
        assertEquals(2, ids.size)
        assertTrue(ids[0] != ids[1])
    }

    @Test
    fun anInvalidEmailNeverLeavesThePhone() {
        val broken = ReportIntake(
            { path, _, _ -> requests += Request(path, emptyMap(), ByteArray(0)); throw IOException() },
            signer,
        )
        assertEquals(Failed(REFUSED), broken.send("text", "not an address"))
        assertTrue(requests.isEmpty())
    }
}
