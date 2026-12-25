package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class RemoteControlEnvelopeGuardTest {

    private data class SignedFixture(
        val keyId: String,
        val publicKeyX509: ByteArray,
        val privateKeyPkcs8: ByteArray,
        val envelope: RemoteControlEnvelope,
        val verifier: Ed25519SignatureVerifier,
    )

    private fun makeFixture(
        requestId: String = "req-1",
        timestampMs: Long = 1_000_000L,
        nonce: String = "nonce-1",
        keyId: String = "key-1",
        action: String = "dial",
        targetNumber: String? = "+15550199",
        payloadCanonicalJson: String = "{\"source\":\"test\"}",
    ): SignedFixture {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val unsigned = RemoteControlEnvelope(
            requestId = requestId,
            timestampMs = timestampMs,
            nonce = nonce,
            keyId = keyId,
            action = action,
            targetNumber = targetNumber,
            payloadCanonicalJson = payloadCanonicalJson,
            signatureBase64 = "",
        )
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update(unsigned.canonicalSigningPayload())
        val signatureBase64 = Base64.getEncoder().encodeToString(sig.sign())
        val signed = unsigned.copy(signatureBase64 = signatureBase64)
        val verifier = Ed25519SignatureVerifier(mapOf(keyId to kp.public.encoded))
        return SignedFixture(
            keyId = keyId,
            publicKeyX509 = kp.public.encoded,
            privateKeyPkcs8 = kp.private.encoded,
            envelope = signed,
            verifier = verifier,
        )
    }

    private fun guard(
        verifier: RemoteControlSignatureVerifier,
        now: Long = 1_000_000L,
        maxSkewMs: Long = 30_000L,
        nonceTtlMs: Long = 120_000L,
        idempotencyTtlMs: Long = 300_000L,
        maxNonceEntries: Int = 10_000,
        maxIdempotencyEntries: Int = 10_000,
        clock: () -> Long = { now },
        // #689: when null, the monotonic clock tracks the wall fake (legacy harness
        // behaviour, so pre-existing TTL tests still drive expiry by advancing `now`).
        // Jump tests pass a separate deterministic monotonic supplier.
        elapsedClock: (() -> Long)? = null,
    ): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
        verifier = verifier,
        clockMs = clock,
        maxSkewMs = maxSkewMs,
        nonceTtlMs = nonceTtlMs,
        idempotencyTtlMs = idempotencyTtlMs,
        maxNonceEntries = maxNonceEntries,
        maxIdempotencyEntries = maxIdempotencyEntries,
        elapsedMs = elapsedClock ?: clock,
    )

    @Test
    fun validEd25519SignVerifyRoundTripAccepted() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)
        val accepted = out as GuardOutcome.Accepted
        assertEquals("req-1", accepted.envelope.requestId)
        assertEquals("dial", accepted.envelope.action)
    }

    @Test
    fun tamperedRequestIdRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(requestId = "req-OTHER"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedTimestampRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(timestampMs = fx.envelope.timestampMs + 1))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedNonceRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(nonce = "nonce-other"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedActionRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(action = "sendSms"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedTargetRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(targetNumber = "+15550000"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedPayloadRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(payloadCanonicalJson = "{\"source\":\"evil\"}"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedSignatureRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val badSig = Base64.getEncoder().encodeToString(ByteArray(64) { 7 })
        val out = g.evaluate(fx.envelope.copy(signatureBase64 = badSig))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun unknownKeyIdRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(keyId = "unknown-key"))
        // signature was computed for key-1 but we claim unknown-key; verifier won't find key
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun timestampFutureSkewBoundary() {
        val fx = makeFixture(timestampMs = 1_030_000L)
        val g = guard(fx.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)

        val fx2 = makeFixture(requestId = "req-2", timestampMs = 1_030_001L, nonce = "nonce-2")
        val g2 = guard(fx2.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out2 = g2.evaluate(fx2.envelope)
        assertTrue(out2 is GuardOutcome.RejectedTimestampSkew)
    }

    @Test
    fun timestampPastSkewBoundary() {
        val fx = makeFixture(timestampMs = 970_000L)
        val g = guard(fx.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)

        val fx2 = makeFixture(requestId = "req-2", timestampMs = 969_999L, nonce = "nonce-2")
        val g2 = guard(fx2.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out2 = g2.evaluate(fx2.envelope)
        assertTrue(out2 is GuardOutcome.RejectedTimestampSkew)
    }

    @Test
    fun nonceReplayRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val first = g.evaluate(fx.envelope)
        assertTrue(first is GuardOutcome.Accepted)

        // Same envelope again (same nonce, same requestId) -> idempotent duplicate, not nonce replay.
        // To test nonce replay specifically, use a different requestId but same nonce.
        val fx2 = makeFixture(requestId = "req-2", nonce = "nonce-1") // same nonce, different requestId
        // Need same key/verifier to be meaningful; rebuild with same key.
        val kp = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        // Easier: use a fresh guard with a fake verifier that always accepts, to isolate nonce logic.
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g2 = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g2.evaluate(e1) is GuardOutcome.Accepted)
        val replay = g2.evaluate(e2)
        assertTrue(replay is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun differentNonceSameKeyAccepted() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-A", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-B", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(e2) is GuardOutcome.Accepted)
    }

    @Test
    fun sameNonceDifferentKeyAccepted() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-A", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-A", "k2", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(e2) is GuardOutcome.Accepted)
    }

    @Test
    fun invalidSignatureDoesNotBurnNonce() {
        val fx = makeFixture()
        var now = fx.envelope.timestampMs
        val g = guard(fx.verifier, clock = { now })
        // First attempt: bad signature
        val bad = fx.envelope.copy(signatureBase64 = Base64.getEncoder().encodeToString(ByteArray(64) { 1 }))
        val outBad = g.evaluate(bad)
        assertTrue(outBad is GuardOutcome.RejectedInvalidSignature)

        // Second attempt: same requestId+nonce but correct signature should succeed (nonce not burned).
        val outGood = g.evaluate(fx.envelope)
        assertTrue(outGood is GuardOutcome.Accepted)
    }

    @Test
    fun nonceEvictionAfterTtlAllowsReuse() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, nonceTtlMs = 100L, idempotencyTtlMs = 100L)
        val e1 = RemoteControlEnvelope("r1", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)

        // Same nonce, different requestId, within TTL -> replay
        val e2 = RemoteControlEnvelope("r2", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e2) is GuardOutcome.RejectedNonceReplay)

        // Advance past TTL; old nonce should be evicted.
        now += 101L
        val e3 = RemoteControlEnvelope("r3", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e3)
        assertTrue("expected Accepted after TTL eviction but got $out", out is GuardOutcome.Accepted)
    }

    @Test
    fun lruNonceEvictionBoundsMemory() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, nonceTtlMs = 1_000_000L, maxNonceEntries = 2, idempotencyTtlMs = 1_000_000L)
        assertTrue(g.evaluate(RemoteControlEnvelope("r1", now, "n1", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(RemoteControlEnvelope("r2", now, "n2", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        // This pushes out n1 (oldest) because maxNonceEntries=2
        assertTrue(g.evaluate(RemoteControlEnvelope("r3", now, "n3", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        // n1 should have been evicted and thus reusable
        val out = g.evaluate(RemoteControlEnvelope("r4", now, "n1", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue("expected n1 to be evicted/reusable but got $out", out is GuardOutcome.Accepted)
        // n3 should still be remembered (replay)
        val replay = g.evaluate(RemoteControlEnvelope("r5", now, "n3", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue(replay is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun identicalRequestIdReturnsDuplicateIdempotent() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{\"a\":1}", "sig")
        val first = g.evaluate(e)
        assertTrue(first is GuardOutcome.Accepted)

        // Same requestId, same action/target/payload, different nonce (shouldn't matter - idempotency wins first)
        val dup = g.evaluate(e.copy(nonce = "n2", signatureBase64 = "sig2"))
        assertTrue(dup is GuardOutcome.DuplicateIdempotent)
        val d = dup as GuardOutcome.DuplicateIdempotent
        assertEquals("r1", d.requestId)
        assertTrue(d.cachedOutcome is GuardOutcome.Accepted)
    }

    @Test
    fun conflictingRequestIdDifferentPayloadRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{\"a\":1}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)

        val conflict = g.evaluate(e.copy(payloadCanonicalJson = "{\"a\":2}", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun conflictingRequestIdDifferentActionRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        val conflict = g.evaluate(e.copy(action = "hangup", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun conflictingRequestIdDifferentTargetRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        val conflict = g.evaluate(e.copy(targetNumber = "+15550000", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun emergencyNumber911Rejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "911", "{}", "sig")
        val out = g.evaluate(e)
        assertTrue(out is GuardOutcome.RejectedEmergencyNumber)
    }

    @Test
    fun emergencyNumberVariantsRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val cases = listOf(
            "9-1-1",
            "tel:911",
            "sip:112@pbx.local",
            "urn:service:sos",
            "112",
            "999",
            "000",
            "08",
            "110",
            "118",
            "119",
            "995",
            "(911)",
            "+911",
            "tel:112",
            "sip:999@example.com",
            "911abc",
            "URN:SERVICE:SOS:ambulance",
            // Parameterized emergency URIs (ccpump defect on #496): params must
            // not smuggle emergency numbers past the hard-block.
            "tel:112;phone-context=+1",
            "tel:999;phone-context=+44",
            "sip:112;user=phone@pbx.local",
            "112;phone-context=emergency",
            "tel:000;phone-context=+61",
            "tel:110;phone-context=+81",
            "tel:118;phone-context=+39",
            "tel:119;phone-context=+81",
            "tel:995;phone-context=+65",
            "tel:08;phone-context=+33",
            "sip:999@pbx.local?Subject=hi",
            "112#123",
            "tel:112#123",
            "911#",
        )
        var i = 0
        for (target in cases) {
            i++
            val g = guard(acceptAll, now = 1_000_000L)
            val e = RemoteControlEnvelope("r$i", 1_000_000L, "n$i", "k1", "dial", target, "{}", "sig")
            val out = g.evaluate(e)
            assertTrue("Expected emergency rejection for '$target' but got $out", out is GuardOutcome.RejectedEmergencyNumber)
        }
    }

    @Test
    fun nonEmergencyNumbersAllowed() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val cases = listOf(
            "555-0199",
            "9115550100",
            "+15550199",
            "1234567890",
            "0800", // not 08 exactly
            "5551234;ext=89", // param truncation must not over-block ordinary numbers
            "tel:+15551234567;ext=9",
            "5551234#999", // '#' tail truncation must not over-block ordinary numbers
        )
        var i = 0
        for (target in cases) {
            i++
            val g = guard(acceptAll, now = 1_000_000L)
            val e = RemoteControlEnvelope("r$i", 1_000_000L, "n$i", "k1", "dial", target, "{}", "sig")
            val out = g.evaluate(e)
            assertTrue("Expected Accepted for '$target' but got $out", out is GuardOutcome.Accepted)
        }
    }

    @Test
    fun emergencyBlockHappensBeforeDispatchAndCannotBeOverridden() {
        // Even with a valid signature and fresh nonce/request, emergency is blocked.
        val fx = makeFixture(targetNumber = "911")
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.RejectedEmergencyNumber)
    }

    @Test
    fun toStringRedactsSensitiveFields() {
        val fx = makeFixture(targetNumber = "+15551234567", payloadCanonicalJson = "{\"secret\":true}")
        val s = fx.envelope.toString()
        assertFalse("target leaked in toString: $s", s.contains("5551234567"))
        assertFalse("payload leaked in toString: $s", s.contains("secret"))
        assertFalse("signature leaked in toString: $s", s.contains(fx.envelope.signatureBase64))
        assertTrue(s.contains("<redacted>"))
        assertTrue(s.contains("requestId=req-1"))
    }

    @Test
    fun outcomeToStringDoesNotLeakTargetOrPayload() {
        val accepted = GuardOutcome.Accepted(
            RemoteControlEnvelope("r1", 1L, "n", "k", "dial", "+15551234567", "{\"secret\":1}", "SIGBASE64")
        )
        val s = accepted.toString()
        assertFalse(s.contains("5551234567"))
        assertFalse(s.contains("secret"))
        assertFalse(s.contains("SIGBASE64"))

        val emergency = GuardOutcome.RejectedEmergencyNumber("r2")
        val es = emergency.toString()
        assertFalse(es.contains("911"))
        assertTrue(es.contains("r2"))
    }

    @Test
    fun blankRequiredFieldsRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val base = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(base.copy(requestId = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(keyId = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(action = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(signatureBase64 = "")) is GuardOutcome.RejectedInvalidEnvelope)
    }

    @Test
    fun blankNonceRejectedAsReplay() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e)
        assertTrue(out is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun canonicalPayloadIsDeterministicAndLengthPrefixed() {
        val e1 = RemoteControlEnvelope("r1", 1L, "n", "k", "a", "t", "{}", "s")
        val e2 = RemoteControlEnvelope("r1", 1L, "n", "k", "a", "t", "{}", "s")
        assertTrue(e1.canonicalSigningPayload().contentEquals(e2.canonicalSigningPayload()))

        // Field boundary collision check: different field splits must not produce same bytes.
        val a = RemoteControlEnvelope("ab", 1L, "c", "k", "a", null, "{}", "s")
        val b = RemoteControlEnvelope("a", 1L, "bc", "k", "a", null, "{}", "s")
        assertFalse(a.canonicalSigningPayload().contentEquals(b.canonicalSigningPayload()))
    }

    @Test
    fun idempotencyTtlEvictsAndAllowsNewEntry() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, idempotencyTtlMs = 100L, nonceTtlMs = 100L)
        val e = RemoteControlEnvelope("r1", now, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        // same requestId within TTL -> duplicate
        assertTrue(g.evaluate(e.copy(nonce = "n2")) is GuardOutcome.DuplicateIdempotent)

        now += 101L
        // after TTL, idempotency entry evicted; nonce also evicted; new request with same id is treated fresh
        val e2 = RemoteControlEnvelope("r1", now, "n2", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e2)
        assertTrue("expected fresh Accepted after idempotency TTL but got $out", out is GuardOutcome.Accepted)
    }

    @Test
    fun malformedSignatureBase64Rejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(signatureBase64 = "not-base64!!!"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun emergencyCheckNormalizesPrefixesAndSeparators() {
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("911"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("9-1-1"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("(911)"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("tel:911"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("sip:112@pbx.local"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("urn:service:sos"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("911abc"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget("555-0199"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget("9115550100"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget(null))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget(""))
    }

    // #689: wall-clock jumps must not move monotonic TTL expiry in either direction.
    // Envelope timestamps below always track the (jumped) wall clock so the skew
    // check passes; only the separate monotonic fake represents real elapsed time.

    @Test
    fun forwardWallJumpDoesNotExpireNonceOrIdempotencyEarly() {
        var wall = 1_000_000L
        var mono = 500_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(
            acceptAll, clock = { wall }, elapsedClock = { mono },
            nonceTtlMs = 120_000L, idempotencyTtlMs = 300_000L,
        )
        val e1 = RemoteControlEnvelope("r1", wall, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)

        // Forward wall jump (+1h) with only 1s of real (monotonic) elapsed time.
        wall += 3_600_000L
        mono += 1_000L

        // Idempotency: same requestId/payload (timestamp tracks jumped wall) is still
        // a DUPLICATE within the real TTL — old wall-TTL code would have evicted it.
        val dup = g.evaluate(e1.copy(timestampMs = wall, nonce = "nonce-other"))
        assertTrue("expected DuplicateIdempotent after forward wall jump but got $dup", dup is GuardOutcome.DuplicateIdempotent)

        // Nonce replay: different requestId, same nonce, still RejectedNonceReplay.
        val replay = g.evaluate(
            RemoteControlEnvelope("r2", wall, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        )
        assertTrue("expected RejectedNonceReplay after forward wall jump but got $replay", replay is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun backwardWallJumpDoesNotImmortaliseNonceOrIdempotency() {
        var wall = 1_000_000L
        var mono = 500_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(
            acceptAll, clock = { wall }, elapsedClock = { mono },
            nonceTtlMs = 100L, idempotencyTtlMs = 100L,
        )
        val e1 = RemoteControlEnvelope("r1", wall, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)

        // Backward wall jump (-1h), no real time elapsed: entries still live.
        wall -= 3_600_000L
        val dup = g.evaluate(e1.copy(timestampMs = wall, nonce = "nonce-other"))
        assertTrue("expected DuplicateIdempotent before real TTL but got $dup", dup is GuardOutcome.DuplicateIdempotent)

        // Real (monotonic) time passes TTL while wall stays jumped-back: entries must
        // expire at the real TTL — old wall-TTL code would never evict them here.
        mono += 101L
        val fresh = g.evaluate(
            RemoteControlEnvelope("r1", wall, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        )
        assertTrue("expected fresh Accepted after real TTL despite backward wall jump but got $fresh", fresh is GuardOutcome.Accepted)
    }

    @Test
    fun skewCheckStaysWallBasedRegardlessOfMonotonicState() {
        var wall = 1_000_000L
        var mono = 0L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(
            acceptAll, clock = { wall }, elapsedClock = { mono },
            maxSkewMs = 30_000L,
        )
        // Old (wall) timestamp is skew-rejected even though monotonic time has
        // barely moved — skew is never rescued by the elapsed clock.
        val stale = g.evaluate(
            RemoteControlEnvelope("r-stale", wall - 30_001L, "n-stale", "k1", "dial", "+15550199", "{}", "sig")
        )
        assertTrue("expected RejectedTimestampSkew for stale wall timestamp but got $stale", stale is GuardOutcome.RejectedTimestampSkew)

        // Accept a fresh envelope, then jump ONLY the wall clock forward while
        // the monotonic clock is frozen: the same wall timestamp is now outside
        // the wall skew window and must be rejected on skew (before any
        // idempotency/nonce lookup), even though no monotonic TTL has elapsed.
        val fresh = RemoteControlEnvelope("r1", wall, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(fresh) is GuardOutcome.Accepted)
        wall += 3_600_000L
        val afterJump = g.evaluate(fresh)
        assertTrue("expected RejectedTimestampSkew after forward wall jump but got $afterJump", afterJump is GuardOutcome.RejectedTimestampSkew)

        // Conversely, a timestamp inside the (jumped) wall skew window is not
        // rejected on skew just because monotonic time advanced far past any TTL.
        mono += 86_400_000L
        val inWindow = RemoteControlEnvelope("r2", wall, "nonce-Y", "k1", "dial", "+15550199", "{}", "sig")
        val inWindowOut = g.evaluate(inWindow)
        assertTrue("expected Accepted inside wall skew window but got $inWindowOut", inWindowOut is GuardOutcome.Accepted)
    }

    @Test
    fun expiredEntriesEvictedEvenWhenInsertionOrderInverted() {
        // Full-drain defense (#689): head-only drain assumes expiries are in
        // insertion order. If a (misbehaving/regressed) injected elapsed
        // supplier ever inverts that order, an expired entry behind a live
        // head must still be evicted — not stranded until the head expires.
        val wall = 1_000_000L
        var mono = 0L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(
            acceptAll, clock = { wall }, elapsedClock = { mono },
            nonceTtlMs = 100L, idempotencyTtlMs = 100L,
        )
        // A inserted first at mono=1000 (expires 1100); B inserted second at
        // mono=0 after a regression (expires 100) — expiry order inverted.
        mono = 1_000L
        assertTrue(g.evaluate(RemoteControlEnvelope("rA", wall, "nonce-A", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        mono = 0L
        assertTrue(g.evaluate(RemoteControlEnvelope("rB", wall, "nonce-B", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)

        // mono=500: B (expiry 100) is expired, A (expiry 1100) is still live
        // and sits ahead of B in both queues.
        mono = 500L
        // Idempotency: rB must have been evicted despite the live head A.
        val freshB = g.evaluate(RemoteControlEnvelope("rB", wall, "nonce-C", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue("expected fresh Accepted for expired rB but got $freshB", freshB is GuardOutcome.Accepted)
        // Nonce: nonce-B must have been evicted despite the live head nonce-A.
        val reuseB = g.evaluate(RemoteControlEnvelope("rB2", wall, "nonce-B", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue("expected nonce-B reusable after expiry but got $reuseB", reuseB is GuardOutcome.Accepted)
        // Live head A must NOT have been over-evicted.
        val replayA = g.evaluate(RemoteControlEnvelope("rA2", wall, "nonce-A", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue("expected nonce-A still replay-protected but got $replayA", replayA is GuardOutcome.RejectedNonceReplay)
    }
}
