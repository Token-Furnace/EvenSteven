package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.TransportLivenessPolicy
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755: BaresipSipEngine keepalive wiring pins (module-local fake —
 * the app-module FakeBaresipPort is not visible from this pure-JVM module).
 * Pinned behaviour, all above the port:
 * - the keepalive chain arms with the FIRST established registration only;
 * - a probe (port.register refresh=true) is issued when the policy says due,
 *   never before the interval boundary;
 * - a dead-transport verdict publishes the honest ERROR state once per
 *   episode (never "Online • OK") and keeps probing;
 * - a fresh successful registration ends the episode and re-anchors the
 *   liveness clock.
 */
class BaresipKeepaliveWiringTest {

    private var clockMs = 1_000_000L
    private val scheduled = mutableListOf<Runnable>()
    private val scheduledDelays = mutableListOf<Long>()
    private val port = StubPort()
    private val listener = StubListener()
    private val engine = BaresipSipEngine(
        port = port,
        listener = listener,
        eventPoster = { it.run() },
        monotonicClockMs = { clockMs },
        delayedScheduler = { runnable, delayMs ->
            scheduled += runnable
            scheduledDelays += delayMs
        },
    )

    private fun account(id: String = "acc-1") = SipAccount(
        id = id,
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        enabled = true,
    )

    /** Runs the oldest scheduled tick (the tick re-arms itself). */
    private fun fireTick(): Long {
        assertTrue("keepalive tick was not scheduled", scheduled.isNotEmpty())
        val delayMs = scheduledDelays.removeAt(0)
        scheduled.removeAt(0).run()
        return delayMs
    }

    /** Runs the scheduled runnable at [index], returning the delay it was posted with. */
    private fun fireScheduledAt(index: Int): Long {
        assertTrue("no scheduled runnable at $index", index in scheduled.indices)
        val delayMs = scheduledDelays.removeAt(index)
        scheduled.removeAt(index).run()
        return delayMs
    }

    private fun establish(): Long {
        engine.syncAccounts(listOf(account()))
        val attempt = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", attempt, RegistrationState.REGISTERED))
        return attempt
    }

    @Test
    fun chainArmsOnlyAfterEstablishedRegistration() {
        engine.syncAccounts(listOf(account()))
        assertTrue("chain must not arm before the first registration", scheduled.isEmpty())
        // A stale-attempt registration event is dropped by the existing
        // attemptId guard and must not arm the chain either.
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1") + 999, RegistrationState.REGISTERED,
            ),
        )
        assertTrue("stale attempt must not arm the chain", scheduled.isEmpty())
        establish()
        assertEquals("chain must arm with the policy interval", 1, scheduled.size)
    }

    @Test
    fun noProbeBeforeIntervalBoundary() {
        establish()
        clockMs += TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS - 1
        fireTick()
        assertEquals(
            "only the initial announce registration, no probe yet",
            listOf("acc-1" to false),
            port.registered,
        )
    }

    @Test
    fun probeIssuedWhenDue() {
        establish()
        clockMs += TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS
        fireTick()
        assertEquals(
            "initial announce + one refresh probe at the boundary",
            listOf("acc-1" to false, "acc-1" to true),
            port.registered,
        )
        // The probe must not flap the UI state (announce=false).
        assertEquals(
            listOf(RegistrationState.REGISTERING, RegistrationState.REGISTERED),
            listener.registrations.map { it.state },
        )
    }

    @Test
    fun deadTransportPublishesHonestStateOnceAndKeepsProbing() {
        establish()
        clockMs += TransportLivenessPolicy.DEAD_AFTER_MS
        fireTick()
        val honest = listener.registrations.last()
        assertEquals("acc-1", honest.accountId)
        assertEquals("dead transport must never read Online", RegistrationState.ERROR, honest.state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, honest.detail)
        assertTrue("dead verdict must also probe", port.registered.contains("acc-1" to true))

        // Same episode: a second tick must not re-publish, but keeps probing.
        val publishedBefore = listener.registrations.size
        clockMs += 1_000
        fireTick()
        assertEquals("no duplicate honest-state publish", publishedBefore, listener.registrations.size)
        assertEquals(2, port.registered.count { it.first == "acc-1" && it.second })
    }

    @Test
    fun probeRegisteringEventDoesNotEndDeadEpisode() {
        // Checker E1 follow-up: the probe's own REGISTERING event must
        // neither clear dead-episode suppression nor overwrite the honest
        // ERROR (pre-fix it published REGISTERING and the next tick
        // re-published ERROR — a flap).
        establish()
        clockMs += TransportLivenessPolicy.DEAD_AFTER_MS
        fireTick()
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)

        val probeAttempt = port.attempts.getValue("acc-1")
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", probeAttempt, RegistrationState.REGISTERING,
            ),
        )
        assertEquals(
            "honest ERROR held over probe REGISTERING",
            RegistrationState.ERROR,
            listener.registrations.last().state,
        )
        assertEquals(
            TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL,
            listener.registrations.last().detail,
        )

        // Suppression still held: the next tick does not re-publish.
        val publishedBefore = listener.registrations.size
        clockMs += 1_000
        fireTick()
        assertEquals("no duplicate honest publish after held episode", publishedBefore, listener.registrations.size)
    }

    @Test
    fun freshRegistrationEndsEpisodeAndReanchorsClock() {
        establish()
        clockMs += TransportLivenessPolicy.DEAD_AFTER_MS
        fireTick()
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)

        // The probe succeeds: native REGISTERED for the probe's attempt.
        val probeAttempt = port.attempts.getValue("acc-1")
        port.emit(
            BaresipNativePort.Event.Registration("acc-1", probeAttempt, RegistrationState.REGISTERED),
        )
        assertEquals(RegistrationState.REGISTERED, listener.registrations.last().state)

        // Fresh traffic is alive: no honest publish on the next due tick.
        val publishedBefore = listener.registrations.size
        clockMs += TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS
        fireTick()
        assertEquals("alive transport must not publish ERROR", publishedBefore, listener.registrations.size)
        assertTrue("alive transport still probes", port.registered.contains("acc-1" to true))

        // Dead again after a full stale window: a NEW episode publishes again.
        clockMs += TransportLivenessPolicy.DEAD_AFTER_MS - TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS + 1_000
        fireTick()
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
    }

    @Test
    fun neverRegisteredEngineHasNoScheduledWork() {
        // No registration ever succeeds: the chain never arms and no probe
        // is issued by the keepalive mechanism (initial registration and its
        // failure paths own that account).
        engine.syncAccounts(listOf(account()))
        assertTrue(scheduled.isEmpty())
        engine.close()
        assertTrue(scheduled.isEmpty())
    }

    // --------------------------- transport-failure signals (#755 acceptance 2)

    @Test
    fun failedWriteWithFreshTrafficPublishesHonestDeadAndReRegistersAtOnce() {
        establish()
        val publishedBefore = listener.registrations.size
        val registeredBefore = port.registered.size
        port.sendResult = BaresipNativePort.Result.Error(0, "connection reset by peer")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000 // fresh traffic: the stale window is nowhere near reached
        fireTick()
        // RED on base: fresh traffic keeps liveness ALIVE, no honest publish,
        // no re-register until the interval boundary.
        assertEquals(
            "explicit failure must publish honest dead at any recency",
            publishedBefore + 1,
            listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
        assertEquals(
            "failure verdict must re-register immediately despite fresh traffic",
            registeredBefore + 1,
            port.registered.size,
        )
        assertTrue(port.registered.last().second) // refresh probe, announce=false
    }

    @Test
    fun providerRefusedSendWithSipAnswerIsNotTransportFailure() {
        establish()
        val publishedBefore = listener.registrations.size
        val registeredBefore = port.registered.size
        port.sendResult = BaresipNativePort.Result.Error(480, "Recipient has no message storage")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "server-answered refusal must not publish a dead verdict",
            publishedBefore,
            listener.registrations.size,
        )
        assertEquals(
            "server-answered refusal must not re-register out of schedule",
            registeredBefore,
            port.registered.size,
        )
    }

    @Test
    fun registrationSocketErrorKeepsServerDetailAndHoldsEpisode() {
        establish()
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.ERROR,
                "connection reset by peer",
            ),
        )
        // The ERROR publish itself reports the episode; the server's own words
        // must survive (never overwritten by "connection lost").
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals("connection reset by peer", listener.registrations.last().detail)
        val publishedBefore = listener.registrations.size
        clockMs += 1_000
        fireTick()
        assertEquals(
            "dead episode already reported: no duplicate publish",
            publishedBefore,
            listener.registrations.size,
        )
    }

    // ------------------------------------------- synchronous failure retry

    @Test
    fun syncFailureSchedulesImmediateRetryRungAndFiringItReRegisters() {
        // RED on base: non-Ok port.register only published ERROR and nulled
        // attemptId, so scheduled stayed empty and no retry ever ran.
        port.registerResult = BaresipNativePort.Result.Error(503, "private details")
        engine.syncAccounts(listOf(account()))
        assertEquals("one immediate retry rung must be scheduled", 1, scheduled.size)
        assertEquals("attempt 1 is immediate", 0L, scheduledDelays.single())
        assertEquals(listOf("acc-1" to false), port.registered)
        assertEquals(
            "one retry log line for attempt 1",
            listOf("evensteven: registration retry scheduled in 0s (attempt 1/6)"),
            listener.logs.filter { it.contains("registration retry") },
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)

        // Firing the rung re-registers (port still fails -> attempt 2 queued).
        assertEquals(0L, fireTick())
        assertEquals(
            "firing the rung must call port.register again",
            listOf("acc-1" to false, "acc-1" to false),
            port.registered,
        )
        assertEquals(listOf(3_000L), scheduledDelays)
    }

    @Test
    fun retryLadderIsCappedForeverWithDeterministicJitterAfterFastAttempts() {
        // RED on base: no rung is ever scheduled after a failed register.
        val jitter = baresipRecoveryJitterMs("acc-1")
        assertEquals("jitter pins Java String.hashCode formula", 2_429L, jitter)
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.syncAccounts(listOf(account()))
        val delays = mutableListOf(scheduledDelays.single())
        repeat(9) {
            assertEquals("exactly one retry rung queued at a time", 1, scheduled.size)
            fireTick()
            delays += scheduledDelays.single()
        }
        assertEquals(
            listOf(
                0L, 3_000L, 6_000L, 12_000L, 20_000L, 30_000L,
                30_000L + jitter, 30_000L + jitter, 30_000L + jitter, 30_000L + jitter,
            ),
            delays,
        )
        assertEquals("attempt 10 still re-arms (capped forever)", 10, port.registered.size)
        val retryLogs = listener.logs.filter { it.contains("registration retry") }
        assertEquals(10, retryLogs.size)
        assertTrue(retryLogs[0].contains("0s") && retryLogs[0].contains("attempt 1/6"))
        assertTrue(retryLogs[5].contains("30s") && retryLogs[5].contains("attempt 6/6"))
        assertTrue(retryLogs[6].contains("32s") && retryLogs[6].contains("attempt 7, capped"))
        assertTrue(retryLogs[9].contains("attempt 10, capped"))
        assertTrue(
            "retry logs must never include account credentials",
            listener.logs.none {
                it.contains("secret") || it.contains("alice") || it.contains("example.com")
            },
        )
    }

    @Test
    fun nativeRegistrationErrorEventAloneSchedulesNoRung() {
        // Double-REGISTER guard: native sipreg retries launched REGISTERs
        // itself, so a native ERROR event must stay publish-only.
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf("acc-1" to false), port.registered)
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.ERROR, "503",
            ),
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertTrue("native ERROR must not schedule any rung", scheduled.isEmpty())
        assertEquals(listOf("acc-1" to false), port.registered)
    }

    @Test
    fun registeredSuccessCancelsQueuedRungAndResetsAttemptCounter() {
        establish()
        assertEquals("keepalive tick only", listOf(30_000L), scheduledDelays)

        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.refreshRegistrations()
        assertEquals(listOf(30_000L, 0L), scheduledDelays)
        fireScheduledAt(1) // attempt 1 rung -> fails -> attempt 2 queued
        assertEquals(listOf(30_000L, 3_000L), scheduledDelays)
        val queuedRungIndex = 1

        // A later explicit register succeeds at the port; the queued rung is
        // still pending until the establishing REGISTERED event arrives.
        port.registerResult = BaresipNativePort.Result.Ok()
        engine.refreshRegistrations()
        val currentAttempt = port.attempts.getValue("acc-1")
        assertEquals(listOf(30_000L, 3_000L), scheduledDelays)

        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", currentAttempt, RegistrationState.REGISTERED,
            ),
        )
        val registrationsAfterSuccess = port.registered.size
        fireScheduledAt(queuedRungIndex) // stale rung must be a no-op
        assertEquals(
            "REGISTERED success must cancel the queued rung",
            registrationsAfterSuccess,
            port.registered.size,
        )

        // Counter reset: the next failure starts again at attempt 1 (0 ms).
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.refreshRegistrations()
        assertEquals(0L, scheduledDelays.last())
        assertTrue(listener.logs.last().contains("attempt 1/6"))
    }

    @Test
    fun keepaliveTickSuppressesProbeWhileRungQueuedButStillPublishesDeadVerdict() {
        establish()
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.refreshRegistrations() // queues retry rung at 0 ms
        assertEquals(listOf(30_000L, 0L), scheduledDelays)
        val registeredBeforeTick = port.registered.size
        val publicationsBeforeTick = listener.registrations.size

        clockMs += TransportLivenessPolicy.DEAD_AFTER_MS
        // Index 0 is the keepalive tick armed by establish(); index 1 is the rung.
        assertEquals(30_000L, fireScheduledAt(0))

        val deadPublish = listener.registrations.last()
        assertEquals("dead verdict must still publish", publicationsBeforeTick + 1, listener.registrations.size)
        assertEquals(RegistrationState.ERROR, deadPublish.state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, deadPublish.detail)
        assertEquals(
            "probe must be suppressed while a retry rung is queued",
            registeredBeforeTick,
            port.registered.size,
        )
        assertEquals("rung still queued plus re-armed tick", listOf(0L, 30_000L), scheduledDelays)
    }

    @Test
    fun removeAccountCancelsQueuedRung() {
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf(0L), scheduledDelays)
        val registeredBeforeRemove = port.registered.size
        engine.syncAccounts(emptyList())
        fireTick() // stale rung must be a no-op
        assertEquals(registeredBeforeRemove, port.registered.size)
    }

    @Test
    fun closeCancelsQueuedRung() {
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf(0L), scheduledDelays)
        val registeredBeforeClose = port.registered.size
        engine.close()
        fireTick() // stale rung must be a no-op after close
        assertEquals(registeredBeforeClose, port.registered.size)
    }

    // ------------------------------------------------------------- fakes

    private class StubListener : VoipEngineListener {
        val registrations = mutableListOf<AccountStatus>()
        val logs = mutableListOf<String>()
        override fun onRegistrationChanged(status: AccountStatus) {
            registrations += status
        }

        override fun onIncomingCall(
            callKey: String,
            accountId: String,
            number: String,
            name: String,
            hasVideoOffer: Boolean,
            hasDisplayName: Boolean,
            accountSnapshot: IncomingAccountSnapshot?,
            addressHidden: Boolean,
        ) = Unit

        override fun onCallRinging(callKey: String, earlyMedia: Boolean) = Unit
        override fun onCallConnected(callKey: String, codecName: String) = Unit
        override fun onCallEnded(callKey: String, reason: String) = Unit
        override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) = Unit
        override fun onAudioDevicesChanged() = Unit
        override fun onSipLog(line: String) {
            logs += line
        }
    }

    /** Minimal module-local port fake: records registrations, emits nothing on its own. */
    private class StubPort : BaresipNativePort {
        private var listener: ((BaresipNativePort.Event) -> Unit)? = null
        val attempts = mutableMapOf<String, Long>()
        val registered = mutableListOf<Pair<String, Boolean>>()
        var registerResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
        var sendResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()

        fun emit(event: BaresipNativePort.Event) {
            listener?.invoke(event)
        }

        override fun capabilities() = BaresipNativePort.Capabilities(
            tls = true, srtp = true, dtls = true, zrtp = true,
            audio = true, hold = true, dtmf = true, audioRoute = true,
            messaging = true,
        )

        override fun initialize(config: BaresipNativePort.Config) = BaresipNativePort.Result.Ok()
        override fun shutdown() { }
        override fun addAccount(account: BaresipNativePort.Account) = BaresipNativePort.Result.Ok()
        override fun updateAccount(account: BaresipNativePort.Account) = BaresipNativePort.Result.Ok()
        override fun removeAccount(accountId: String) = BaresipNativePort.Result.Ok()
        override fun register(accountId: String, refresh: Boolean, attemptId: Long): BaresipNativePort.Result {
            registered += accountId to refresh
            attempts[accountId] = attemptId
            return registerResult
        }

        override fun makeCall(accountId: String, target: String, video: Boolean) =
            BaresipNativePort.Result.Ok("call-1", BaresipNativePort.mintCallEpoch())

        override fun answer(callId: String, video: Boolean) = BaresipNativePort.Result.Ok()
        override fun decline(callId: String, epoch: Long, busy: Boolean) = BaresipNativePort.Result.Ok()
        override fun hangup(callId: String, epoch: Long) = BaresipNativePort.Result.Ok()
        override fun hold(callId: String, hold: Boolean) = BaresipNativePort.Result.Ok()
        override fun setMute(muted: Boolean) = BaresipNativePort.Result.Ok()
        override fun sendDtmf(callId: String, digit: Char) = BaresipNativePort.Result.Ok()
        override fun setAudioRoute(route: AudioRoute) = BaresipNativePort.Result.Ok()
        override fun availableRoutes(): Set<AudioRoute> = emptySet()
        override fun currentRoute(callId: String?): AudioRoute? = null
        override fun callStats(callId: String): BaresipNativePort.CallStats? = null
        override fun setVideoEnabled(callId: String, enabled: Boolean) = BaresipNativePort.Result.Ok()
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) = BaresipNativePort.Result.Ok()
        override fun respondToVideoUpgrade(callId: String, accept: Boolean) = BaresipNativePort.Result.Ok()
        override fun switchCamera() = BaresipNativePort.Result.Ok()
        override fun canSwitchCamera() = false
        override fun verifyZrtpSas(callId: String, verified: Boolean) = BaresipNativePort.Result.Ok()
        override fun sendMessage(accountId: String, target: String, body: String) = sendResult

        override fun audioCodecs(): List<BaresipNativePort.Codec> = emptyList()
        override fun applyCodecPreferences(preferences: List<AudioCodecPreference>) { }
        override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
            this.listener = listener
        }
    }
}
