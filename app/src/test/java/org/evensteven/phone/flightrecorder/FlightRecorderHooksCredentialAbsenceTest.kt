package org.evensteven.phone.flightrecorder

import org.evensteven.flightrecorder.FlightEvent
import org.evensteven.flightrecorder.FlightSource
import org.evensteven.flightrecorder.RecorderCode
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec B.2 credential-absence test: a SIP REGISTER/401/REGISTER exchange and an
 * account object are fed through every recorder entry point; the password, the
 * digest response= value and the token strings must not occur in the output,
 * while the non-secret fields (method, status, call-id, cseq, timing, account
 * identity) must - otherwise the feed is vacuous.
 *
 * The credential strings are fed as plain strings through serializable `f`
 * fields (not only inside objects the codec drops), under field names that name
 * a credential: FlightCodec refuses those BY CONSTRUCTION (spec B.2 "the event
 * API has no field type that takes a credential"), so the event never reaches a
 * record. A canary string under a safe field name in its own event proves the
 * serializable path really serializes, so the absence above is the refusal, not
 * a dropped pipeline.
 */
class FlightRecorderHooksCredentialAbsenceTest {

    private val password = "SIPsecret-hunter2"
    private val digestResponse = "deadbeefcafe0123"
    private val proxyPassword = "socks5-proxy-pass-99"
    private val turnPassword = "turn-pass-77"
    private val pushToken = "voipms-token-ABCDEF123456"
    private val webPushKey = "webpush-key-xyz789"
    private val canary = "canary-serializable-ok-77"

    private class SecretsBag(
        val password: String,
        val digestResponse: String,
        val proxyPassword: String,
        val turnPassword: String,
        val pushToken: String,
        val webPushKey: String,
    )

    private val register = "REGISTER sip:pbx.lab SIP/2.0"
    private val status401 = "401 Unauthorized"
    private val register2 = "REGISTER (retry) sip:pbx.lab SIP/2.0"
    private val callId = "labcall-4242@pbx"
    private val cseq = "1 REGISTER"
    private val authorizationLine = "Authorization: Digest username=\"labuser\", response=$digestResponse, nonce=abc"

    @Test
    fun credentialsNeverReachTheOutput() {
        val root = File("/var/tmp/opencode/flight-cred-${System.nanoTime()}").apply { mkdirs() }
        val fake = FakeFlightPlatform(root)
        fake.roleHeld = true
        FlightRecorderHooks.testPlatform = fake
        try {
            FlightRecorderHooks.recording = false
            FlightRecorderHooks.start(null)
            assertTrue(FlightRecorderHooks.recording)

            val account = SipAccount(
                displayName = "lab line",
                username = "labuser",
                authUsername = "labauth",
                password = password,
                domain = "pbx.lab",
                signalingProxyPassword = proxyPassword,
                turnRelayPassword = turnPassword,
            )

            // every recorder entry point, fed with the exchange / account the way
            // the SIP side must record it (method, status, call-id, cseq, timing)
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.000Z", mono = 1000L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf(
                        "method" to register,
                        "status" to status401,
                        "call_id" to callId,
                        "cseq" to cseq,
                        "timing_ms" to 12,
                    ),
                )
            )
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.001Z", mono = 1001L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("method" to register2, "status" to "200 OK", "call_id" to callId),
                )
            )
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.002Z", mono = 1002L, boot = 7L, pid = 1,
                    src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
                    f = mapOf("from" to "+15551234567", "account_user" to account.username, "domain" to account.domain),
                )
            )
            FlightRecorderHooks.noteSmsRxDeliver(1003L)
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.003Z", mono = 1004L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("account_label" to account.effectiveLabel, "port" to account.port),
                )
            )
            // the account object itself, fed through the entry points inside
            // credential-bearing objects (a leak would have to serialize the object)
            val secretsBag = SecretsBag(password, digestResponse, proxyPassword, turnPassword, pushToken, webPushKey)
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.004Z", mono = 1005L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("account_object" to account, "secrets_bag" to secretsBag),
                )
            )
            // the credential strings themselves, fed as plain strings through
            // serializable fields (the codec serializes strings, so only the
            // construction refusal keeps them out) - one event per credential
            FlightRecorderHooks.record(credentialEvent(1006L, "password", password))
            FlightRecorderHooks.record(credentialEvent(1007L, "auth", digestResponse))
            FlightRecorderHooks.record(credentialEvent(1008L, "proxy_authorization", proxyPassword))
            FlightRecorderHooks.record(credentialEvent(1009L, "turn_password", turnPassword))
            FlightRecorderHooks.record(credentialEvent(1010L, "push_token", pushToken))
            FlightRecorderHooks.record(credentialEvent(1011L, "webpush_key", webPushKey))
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.012Z", mono = 1012L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("authorization" to authorizationLine),
                )
            )
            // casing and free-form spellings: the refusal is a case-insensitive structural
            // pattern, not an exact lowercase deny-list
            FlightRecorderHooks.record(credentialEvent(1015L, "Authorization", authorizationLine))
            FlightRecorderHooks.record(credentialEvent(1016L, "auth_token", digestResponse))
            FlightRecorderHooks.record(credentialEvent(1017L, "response", digestResponse))
            FlightRecorderHooks.record(credentialEvent(1018L, "note-to-password", password))
            FlightRecorderHooks.record(credentialEvent(1019L, "API_KEY", webPushKey))
            FlightRecorderHooks.record(credentialEvent(1020L, "note", canary))
            // the REGISTER/401 exchange's raw lines, fed through serializable fields
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.013Z", mono = 1013L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("raw_register" to register, "raw_401" to status401),
                )
            )
            // canary under a safe field name: proves the serializable path writes strings
            FlightRecorderHooks.record(
                FlightEvent(
                    seq = 0L, wall = "2026-12-20T00:00:00.014Z", mono = 1014L, boot = 7L, pid = 1,
                    src = FlightSource.RECORDER, code = RecorderCode.MARK,
                    f = mapOf("probe_canary" to canary),
                )
            )

            // the extra-receivers seam entry points, fed the same account context
            val seam = object : FlightRecorderExtraSmsReceivers {
                override fun register(context: android.content.Context?, hooks: FlightRecorderHooks) {
                    hooks.record(
                        FlightEvent(
                            seq = 0L, wall = "w", mono = 1005L, boot = 7L, pid = 1,
                            src = FlightSource.RECORDER, code = RecorderCode.MARK,
                            f = mapOf("seam_user" to account.username),
                        )
                    )
                    hooks.record(
                        FlightEvent(
                            seq = 0L, wall = "w", mono = 1006L, boot = 7L, pid = 1,
                            src = FlightSource.RECORDER, code = RecorderCode.MARK,
                            f = mapOf("secrets_bag" to secretsBag),
                        )
                    )
                    hooks.record(
                        FlightEvent(
                            seq = 0L, wall = "w", mono = 1007L, boot = 7L, pid = 1,
                            src = FlightSource.RECORDER, code = RecorderCode.MARK,
                            f = mapOf("password" to password),
                        )
                    )
                }
                override fun unregister(context: android.content.Context?, hooks: FlightRecorderHooks) { }
            }
            seam.register(null, FlightRecorderHooks)

            FlightRecorderHooks.stop()

            val all = File(fake.filesDir, ".").walkTopDown()
                .filter { it.isFile }
                .flatMap { it.readLines() }
                .toList()
            val blob = all.joinToString("\n")

            // the credentials are absent by construction
            assertFalse("password must not appear", blob.contains(password))
            assertFalse("digest response= must not appear", blob.contains(digestResponse))
            assertFalse("proxy password must not appear", blob.contains(proxyPassword))
            assertFalse("turn password must not appear", blob.contains(turnPassword))
            assertFalse("push token must not appear", blob.contains(pushToken))
            assertFalse("webpush key must not appear", blob.contains(webPushKey))
            assertFalse("Authorization header must not appear", blob.contains("Authorization: Digest"))
            assertFalse("response= field must not appear", blob.contains("response="))

            // the feed itself is present, so the absence above is not vacuous
            assertTrue("register method recorded", blob.contains("REGISTER sip:pbx.lab"))
            assertTrue("401 recorded", blob.contains("401 Unauthorized"))
            assertTrue("call-id recorded", blob.contains(callId))
            assertTrue("cseq recorded", blob.contains(cseq))
            assertTrue("account user recorded", blob.contains("labuser"))
            assertTrue("domain recorded", blob.contains("pbx.lab"))
            assertTrue("seam entry recorded", blob.contains("seam_user"))
            assertTrue("canary serialized through f", blob.contains(canary))
        } finally {
            FlightRecorderHooks.stop()
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }

    private fun credentialEvent(mono: Long, key: String, value: String): FlightEvent =
        FlightEvent(
            seq = 0L, wall = "2026-12-20T00:00:00.000Z", mono = mono, boot = 7L, pid = 1,
            src = FlightSource.RECORDER, code = RecorderCode.MARK,
            f = mapOf(key to value),
        )
}
