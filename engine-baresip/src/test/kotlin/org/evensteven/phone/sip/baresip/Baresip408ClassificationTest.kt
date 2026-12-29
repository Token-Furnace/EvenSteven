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
 * Issue #755 acceptance 2 / review #1501: a 408 missing reply is the
 * REGISTER_TIMEOUT transport-failure class regardless of the phrase or an
 * empty detail, at every failure seam, so a fresh registration can never mask
 * it. Provider refusals (480/503) stay distinct (server answered).
 *
 * RED on the reviewed head a9916b7081: the classification dropped
 * Error(408,""), odd-phrase 408s and bare "408" event details to null, so the
 * sticky failure (honest dead verdict + prompt re-register) was skipped.
 */
class Baresip408ClassificationTest {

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
        id = id, displayName = "Alice", username = "alice", password = "secret",
        domain = "example.com", port = 5061, transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP, mediaEncryptionMandatory = true,
        enabled = true,
    )

    private fun checkProviderReply(detail: String) {
        establish()
        val attempt = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", attempt, RegistrationState.ERROR, detail))
        assertEquals(detail, listener.registrations.last().detail)
        port.emit(BaresipNativePort.Event.Registration("acc-1", attempt, RegistrationState.REGISTERING))
        assertEquals(detail, RegistrationState.REGISTERING, listener.registrations.last().state)
    }

    @Test fun provider503Event() = checkProviderReply("503 Service Unavailable")
    @Test fun provider503EventWithReference() = checkProviderReply("503 Service Unavailable (ref 408)")
    @Test fun provider403EventWithExtension() = checkProviderReply("403 Account ext408 blocked")

    private fun fireTick(): Long {
        assertTrue("keepalive tick was not scheduled", scheduled.isNotEmpty())
        val delayMs = scheduledDelays.removeAt(0)
        scheduled.removeAt(0).run()
        return delayMs
    }

    private fun establish(): Long {
        engine.syncAccounts(listOf(account()))
        val attempt = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", attempt, RegistrationState.REGISTERED))
        return attempt
    }

    // ------------------------------------------------ 408 shapes: sendMessage seam

    @Test
    fun send408EmptyMessageIsStickyRegisterTimeoutPublishesHonestDeadAndReRegisters() {
        establish()
        val publishedBefore = listener.registrations.size
        val registeredBefore = port.registered.size
        port.sendResult = BaresipNativePort.Result.Error(408, "")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000 // fresh traffic
        fireTick()
        assertEquals(
            "empty 408 must publish honest dead at any recency",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
        assertEquals(
            "empty 408 must re-register immediately despite fresh traffic",
            registeredBefore + 1, port.registered.size,
        )
        assertTrue(port.registered.last().second)
    }

    @Test
    fun send408OddPhraseIsStickyRegisterTimeout() {
        establish()
        val publishedBefore = listener.registrations.size
        port.sendResult = BaresipNativePort.Result.Error(408, "408 Temporarily Unavailable")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "odd-phrase 408 must publish honest dead",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    @Test
    fun send408BareDetailIsStickyRegisterTimeout() {
        establish()
        val publishedBefore = listener.registrations.size
        port.sendResult = BaresipNativePort.Result.Error(0, "408")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "bare 408 detail must publish honest dead",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    @Test
    fun send408RequestTimeoutPhraseIsStickyRegisterTimeout() {
        establish()
        val publishedBefore = listener.registrations.size
        port.sendResult = BaresipNativePort.Result.Error(408, "408 Request Timeout")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "408 Request Timeout must publish honest dead",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
    }

    // ------------------------------------------------ 408 shapes: sync register seam

    @Test
    fun syncRegister408EmptyKeepsStickyAcrossBlankRegFailEvent() {
        establish()
        // A socket-dead sticky must survive a later blank native REGISTER_FAIL
        // (shim emits text ?: "") instead of being erased before the tick.
        port.sendResult = BaresipNativePort.Result.Error(0, "connection reset by peer")
        engine.sendSipMessage("acc-1", "bob", "hello")
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.ERROR, "",
            ),
        )
        val publishedBefore = listener.registrations.size
        clockMs += 1_000
        fireTick()
        assertEquals(
            "blank REGISTER_FAIL must not mask a live socket-dead sticky",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    @Test
    fun syncRegister408EmptyIsStickyRegisterTimeout() {
        establish()
        port.registerResult = BaresipNativePort.Result.Error(408, "")
        engine.refreshRegistrations()
        val publishedBefore = listener.registrations.size
        clockMs += 1_000
        fireTick()
        assertEquals(
            "sync 408 empty must publish honest dead at fresh recency",
            publishedBefore + 1, listener.registrations.size,
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    // ------------------------------------------------ 408 shapes: registration event seam

    @Test
    fun registrationError408BareDetailHoldsDeadEpisodeOverProbeRegistering() {
        establish()
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.ERROR, "408",
            ),
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals("408", listener.registrations.last().detail)
        // The probe's own REGISTERING must not read Online/Registering for a
        // transport known dead by a bare 408: the episode holds the honest ERROR.
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERING,
            ),
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    @Test
    fun registrationError408RequestTimeoutHoldsDeadEpisodeOverProbeRegistering() {
        establish()
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.ERROR,
                "408 Request Timeout",
            ),
        )
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERING,
            ),
        )
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertEquals(TransportLivenessPolicy.DEAD_TRANSPORT_DETAIL, listener.registrations.last().detail)
    }

    // ------------------------------------------------ provider refusal stays distinct

    @Test
    fun provider480CleanStartStillDistinctFrom408Class() {
        establish()
        val publishedBefore = listener.registrations.size
        port.sendResult = BaresipNativePort.Result.Error(480, "Temporarily Unavailable")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "provider 480 must stay distinct: no dead publish",
            publishedBefore, listener.registrations.size,
        )
    }

    @Test
    fun provider503CleanStartStillDistinctFrom408Class() {
        establish()
        val publishedBefore = listener.registrations.size
        port.sendResult = BaresipNativePort.Result.Error(503, "Service Unavailable")
        engine.sendSipMessage("acc-1", "bob", "hello")
        clockMs += 1_000
        fireTick()
        assertEquals(
            "provider 503 must stay distinct: no dead publish",
            publishedBefore, listener.registrations.size,
        )
    }

    // ------------------------------------------------ helpers (module-local fakes)

    private class StubListener : VoipEngineListener {
        val registrations = mutableListOf<AccountStatus>()
        override fun onRegistrationChanged(status: AccountStatus) { registrations += status }
        override fun onIncomingCall(
            callKey: String, accountId: String, number: String, name: String,
            hasVideoOffer: Boolean, hasDisplayName: Boolean,
            accountSnapshot: IncomingAccountSnapshot?,
            addressHidden: Boolean,
        ) = Unit
        override fun onCallRinging(callKey: String, earlyMedia: Boolean) = Unit
        override fun onCallConnected(callKey: String, codecName: String) = Unit
        override fun onCallEnded(callKey: String, reason: String) = Unit
        override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) = Unit
        override fun onAudioDevicesChanged() = Unit
        override fun onSipLog(line: String) { }
    }

    private class StubPort : BaresipNativePort {
        private var listener: ((BaresipNativePort.Event) -> Unit)? = null
        val attempts = mutableMapOf<String, Long>()
        val registered = mutableListOf<Pair<String, Boolean>>()
        var registerResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
        var sendResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()

        fun emit(event: BaresipNativePort.Event) { listener?.invoke(event) }

        override fun capabilities() = BaresipNativePort.Capabilities(
            tls = true, srtp = true, dtls = true, zrtp = true,
            audio = true, hold = true, dtmf = true, audioRoute = true, messaging = true,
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
        override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) { this.listener = listener }
    }
}
