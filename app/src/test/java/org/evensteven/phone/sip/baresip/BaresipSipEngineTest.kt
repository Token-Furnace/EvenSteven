package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BaresipSipEngineTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(
        id: String = "acc-1",
        transport: SipTransport = SipTransport.TLS,
        media: SipMediaEncryption = SipMediaEncryption.SRTP,
        mandatory: Boolean = true,
        enabled: Boolean = true,
        username: String = "alice",
    ) = SipAccount(
        id = id,
        displayName = "Alice",
        username = username,
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = transport,
        mediaEncryption = media,
        mediaEncryptionMandatory = mandatory,
        enabled = enabled,
    )

    private fun startCall(): String {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    // ------------------------------------------------------------ accounts

    @Test
    fun mapsRealSipAccountIdUriAndAuthUser() {
        engine.syncAccounts(listOf(account(id = "real-account-id-42")))
        val native = port.added.single()
        assertEquals("real-account-id-42", native.id)
        assertEquals("sip:alice@example.com", native.uri)
        assertEquals("alice", native.authUser)
        assertEquals(listOf("real-account-id-42" to false), port.registered)
        assertEquals(
            AccountStatus("real-account-id-42", RegistrationState.REGISTERING),
            listener.registrations.last(),
        )
    }

    @Test
    fun unchangedAccountIsNotReadded() {
        engine.syncAccounts(listOf(account()))
        engine.syncAccounts(listOf(account()))
        assertEquals(1, port.added.size)
        assertEquals(1, port.registered.size)
        assertTrue(port.updated.isEmpty())
    }

    @Test
    fun changedAccountIsUpdated() {
        engine.syncAccounts(listOf(account()))
        engine.syncAccounts(listOf(account(username = "bob")))
        assertEquals(1, port.updated.size)
        assertEquals("sip:bob@example.com", port.updated.single().uri)
        assertEquals(2, port.registered.size)
    }

    @Test
    fun missingOrDisabledAccountIsRemoved() {
        engine.syncAccounts(listOf(account(), account(id = "acc-2")))
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf("acc-2"), port.removed)
        engine.syncAccounts(listOf(account(enabled = false)))
        assertTrue("acc-1" in port.removed)
    }

    // ----------------------------------------------------- fail-closed policy

    @Test
    fun mandatoryEncryptionUnavailableFailsClosed() {
        port.caps = port.caps.copy(srtp = false)
        engine.syncAccounts(listOf(account()))
        assertTrue(port.added.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("refusing unencrypted fallback"))
    }

    @Test
    fun mandatoryEncryptionWithNoneMediaIsRejected() {
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.NONE, mandatory = true)))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("media encryption is NONE"))
    }

    @Test
    fun mandatoryEncryptionRequiresTlsSignalling() {
        engine.syncAccounts(listOf(account(transport = SipTransport.UDP, mandatory = true)))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("requires TLS"))
    }

    @Test
    fun missingTlsCapabilityFailsClosed() {
        port.caps = port.caps.copy(tls = false)
        engine.syncAccounts(listOf(account()))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("refusing plaintext signalling"))
    }

    @Test
    fun eachMediaEncryptionCapabilityIsCheckedSeparately() {
        port.caps = port.caps.copy(dtls = false, zrtp = false)
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS)))
        assertTrue(port.added.isEmpty())
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.ZRTP)))
        assertTrue(port.added.isEmpty())
        port.caps = port.caps.copy(dtls = true, zrtp = true)
        engine.syncAccounts(listOf(account(id = "dtls-acc", media = SipMediaEncryption.DTLS)))
        engine.syncAccounts(listOf(account(id = "zrtp-acc", media = SipMediaEncryption.ZRTP)))
        assertEquals(2, port.added.size)
    }

    @Test
    fun explicitPlaintextOptOutIsAllowedAndLogged() {
        engine.syncAccounts(
            listOf(account(transport = SipTransport.UDP, media = SipMediaEncryption.NONE, mandatory = false)),
        )
        assertEquals(1, port.added.size)
        assertTrue(listener.logs.any { it.contains("without encryption") })
    }

    @Test
    fun endedCallCannotRerouteTheNextCall() {
        val ended = startCall()
        assertTrue(engine.hangup(ended))
        port.nextCallId = "call-2"
        val active = engine.makeCall("acc-1", "sip:carol@example.com")!!
        engine.setAudioRoute(active, AudioRoute.EARPIECE)

        engine.setAudioRoute(ended, AudioRoute.SPEAKER)

        assertEquals(listOf(AudioRoute.EARPIECE), port.routesSet)
        assertEquals(AudioRoute.EARPIECE, engine.currentRoute(active))
    }

    @Test
    fun unknownCallCannotReadTheGlobalRoute() {
        startCall()
        engine.setAudioRoute(null, AudioRoute.SPEAKER)
        assertEquals(AudioRoute.SPEAKER, engine.currentRoute(null))
        assertNull(engine.currentRoute("unknown"))
    }

    @Test
    fun unavailableRouteIsNotApplied() {
        port.routes = setOf(AudioRoute.EARPIECE)
        val key = startCall()
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertTrue(port.routesSet.isEmpty())
        assertTrue(listener.logs.any { it.contains("is not available") })
    }

    @Test
    fun availableRouteIsApplied() {
        val key = startCall()
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
        assertEquals(AudioRoute.SPEAKER, engine.currentRoute(key))
    }

    // --------------------------------------------------------------- calls

    @Test
    fun incomingCallLifecycleIsForwarded() {
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.IncomingCall("call-9", "acc-1", "+1555", "Bob", true))
        assertEquals(listOf("call-9:acc-1:+1555:Bob:true"), listener.incoming)
        assertTrue(engine.hasCall("call-9"))

        engine.answer("call-9")
        assertEquals(listOf("call-9" to false), port.answered)

        port.emit(BaresipNativePort.Event.CallRinging("call-9", false))
        port.emit(BaresipNativePort.Event.CallConnected("call-9", "opus"))
        port.emit(BaresipNativePort.Event.RemoteHold("call-9", true))
        assertEquals(listOf("call-9:false"), listener.ringing)
        assertEquals(listOf("call-9:opus"), listener.connected)
        assertEquals(listOf("call-9" to true), listener.remoteHold)

        port.emit(BaresipNativePort.Event.CallEnded("call-9", "normal"))
        assertFalse(engine.hasCall("call-9"))
        assertEquals(listOf("call-9:normal"), listener.ended)
    }

    @Test
    fun outgoingCallEndedRemovesKey() {
        val key = startCall()
        assertTrue(engine.hasCall(key))
        port.emit(BaresipNativePort.Event.CallEnded(key, "busy"))
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun unencryptedMediaOnMandatoryCallTerminatesIt() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.Encryption(key, SipMediaEncryption.NONE))
        assertEquals(listOf(key), port.hungUp)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertTrue(listener.encryptions.isEmpty())
    }

    @Test
    fun encryptedMediaIsForwarded() {
        val key = startCall()
        port.emit(
            BaresipNativePort.Event.Encryption(key, SipMediaEncryption.SRTP, verified = true, sasToken = "1234"),
        )
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, true)), listener.encryptions)
        assertTrue(port.hungUp.isEmpty())
    }

    @Test
    fun unknownCallOperationsAreExplicitNoOps() {
        engine.answer("nope")
        engine.setHold("nope", true)
        engine.sendDtmf("nope", '1')
        engine.setVideoEnabled("nope", true)
        assertFalse(engine.hangup("nope"))
        assertTrue(port.answered.isEmpty())
        assertTrue(port.held.isEmpty())
        assertTrue(port.dtmf.isEmpty())
        assertTrue(listener.logs.any { it.contains("unknown call") })
    }

    @Test
    fun videoOperationsFailExplicitlyWhenUnsupported() {
        port.caps = port.caps.copy(video = false)
        engine.syncAccounts(listOf(account()))
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com", withVideo = true))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        engine.setVideoEnabled(key, true)
        engine.setVideoWindows(null, null)
        engine.respondToRemoteVideoUpgrade(key, true)
        assertFalse(engine.switchCamera())
        assertFalse(engine.canSwitchCamera())
        assertEquals(5, listener.logs.count { it.contains("unsupported") })
        assertTrue(port.videoEnabled.isEmpty())
        assertTrue(port.videoUpgrades.isEmpty())
    }

    @Test
    fun videoOperationsDelegateWhenSupported() {
        val key = startCall()
        engine.setVideoEnabled(key, true)
        engine.setVideoWindows(null, null)
        engine.respondToRemoteVideoUpgrade(key, true)
        assertTrue(engine.switchCamera())
        assertTrue(engine.canSwitchCamera())
        assertEquals(listOf(key to true), port.videoEnabled)
        assertEquals(listOf(key to true), port.videoUpgrades)
    }

    @Test
    fun messagingIsExplicitWhenUnsupportedAndWhenSupported() {
        port.caps = port.caps.copy(messaging = false)
        engine.syncAccounts(listOf(account()))
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        port.caps = port.caps.copy(messaging = true)
        port.messageResult = BaresipNativePort.Result.Ok("m-1")
        assertEquals("m-1", engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        assertNull(engine.sendSipMessage("nope", "sip:bob@example.com", "hi"))
        assertNull(engine.sendSipMessage("acc-1", " ", "hi"))
    }

    @Test
    fun callStatsAreMappedOrNull() {
        val key = startCall()
        val stats = engine.getCallStats(key)
        assertNotNull(stats)
        assertEquals("opus", stats!!.audioCodec)
        assertEquals(48000, stats.audioSampleRateHz)
        assertNull(engine.getCallStats("nope"))
        port.stats = null
        assertNull(engine.getCallStats(key))
        port.caps = port.caps.copy(callStats = false)
        assertNull(engine.getCallStats(key))
    }

    @Test
    fun dtmfValidatesAndNormalizes() {
        val key = startCall()
        engine.sendDtmf(key, '5')
        engine.sendDtmf(key, '#')
        engine.sendDtmf(key, 'a')
        engine.sendDtmf(key, 'x')
        assertEquals(listOf(key to '5', key to '#', key to 'A'), port.dtmf)
        assertTrue(listener.logs.any { it.contains("invalid DTMF") })
    }

    @Test
    fun muteHoldAndCodecsDelegate() {
        val key = startCall()
        engine.setMute(true)
        engine.setHold(key, true)
        assertEquals(listOf(true), port.muted)
        assertEquals(listOf(key to true), port.held)
        assertEquals(2, engine.getAudioCodecs().size)
        val prefs = listOf(AudioCodecPreference("OPUS/48000/2", true))
        engine.applyAudioCodecPreferences(prefs)
        assertEquals(prefs, port.preferences)
    }

    @Test
    fun reRegistrationSignalsDelegate() {
        engine.syncAccounts(listOf(account()))
        port.registered.clear()
        engine.refreshRegistrations()
        engine.onAppForeground()
        engine.onNetworkAvailable()
        engine.onPushWake()
        assertEquals(
            listOf("acc-1" to false, "acc-1" to true, "acc-1" to true, "acc-1" to true),
            port.registered,
        )
    }

    @Test
    fun removeAllAndCloseAreCleanTeardown() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallConnected(key, "opus"))
        engine.removeAll()
        assertTrue(key in port.hungUp)
        assertTrue("acc-1" in port.removed)
        assertFalse(engine.hasCall(key))
        engine.syncAccounts(listOf(account()))
        engine.close()
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun registrationFromRemovedAccountCannotResurrectIt() {
        engine.syncAccounts(listOf(account()))
        val delayed = BaresipNativePort.Event.Registration("acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERED)
        engine.syncAccounts(emptyList())
        val before = listener.registrations.toList()
        port.emit(delayed)
        assertEquals(before, listener.registrations)
    }

    @Test
    fun reusedAccountIdAcceptsOnlyCurrentRegistration() {
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.syncAccounts(emptyList())
        engine.syncAccounts(listOf(account(), account(id = "acc-2")))
        val second = port.attempts.getValue("acc-1")
        val before = listener.registrations.size
        port.emit(BaresipNativePort.Event.Registration("acc-1", first, RegistrationState.REGISTERED))
        port.emit(BaresipNativePort.Event.Registration("acc-2", second, RegistrationState.REGISTERED))
        assertEquals(before, listener.registrations.size)
        port.emit(BaresipNativePort.Event.Registration("acc-1", second, RegistrationState.REGISTERED))
        assertEquals(before + 1, listener.registrations.size)
    }

    @Test
    fun refreshAcceptsInlineResultAndIgnoresSupersededAttempt() {
        port.onRegister = { id, attempt ->
            port.emit(BaresipNativePort.Event.Registration(id, attempt, RegistrationState.REGISTERED))
        }
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.refreshRegistrations()
        port.emit(BaresipNativePort.Event.Registration("acc-1", first, RegistrationState.ERROR))
        assertEquals(
            listOf(RegistrationState.REGISTERING, RegistrationState.REGISTERED, RegistrationState.REGISTERED),
            listener.registrations.map { it.state },
        )
    }

    @Test
    fun failedUpdateCannotRegisterObsoleteCredentialsOnWake() {
        engine.syncAccounts(listOf(account()))
        port.updateResult = BaresipNativePort.Result.Error(400, "private account details")
        engine.syncAccounts(listOf(account(username = "bob")))
        engine.onPushWake()
        assertEquals(1, port.registered.size)
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertTrue(port.callsMade.isEmpty())
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertFalse(listener.registrations.last().detail.contains("private"))
    }

    @Test
    fun failedRegisterInvalidatesAttemptAndRedactsPortMessage() {
        port.caps = port.caps.copy(messaging = true)
        port.registerResult = BaresipNativePort.Result.Error(503, "private account details")
        engine.syncAccounts(listOf(account()))
        val failed = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", failed, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "blocked"))
        assertTrue(port.messages.isEmpty())
        assertFalse(listener.registrations.last().detail.contains("private"))
    }

    @Test
    fun failedAddNeverRegistersOrDials() {
        port.addResult = BaresipNativePort.Result.Error(400, "private details")
        engine.syncAccounts(listOf(account()))
        assertEquals(RegistrationState.ERROR, listener.registrations.single().state)
        assertTrue(port.registered.isEmpty())
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
    }

    @Test
    fun rejectedRefreshIgnoresOldSuccessUntilNextAttempt() {
        port.caps = port.caps.copy(messaging = true)
        engine.syncAccounts(listOf(account()))
        val old = port.attempts.getValue("acc-1")
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.refreshRegistrations()
        port.emit(BaresipNativePort.Event.Registration("acc-1", old, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "blocked"))
        assertTrue(port.messages.isEmpty())
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        port.registerResult = BaresipNativePort.Result.Ok()
        engine.onNetworkAvailable()
        val current = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", current, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.REGISTERED, listener.registrations.last().state)
        assertEquals("call-1", engine.makeCall("acc-1", "sip:bob@example.com"))
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "sip:bob@example.com", "ready"))
        assertEquals("ready", port.messages.single().third)
    }

    @Test
    fun portReattachedToNewEngineIgnoresOldAttempt() {
        engine.syncAccounts(listOf(account()))
        val old = port.attempts.getValue("acc-1")
        engine.close()
        engine = BaresipSipEngine(port, listener)
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.Registration("acc-1", old, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.REGISTERING, listener.registrations.last().state)
    }

    @Test
    fun miscellaneousNativeEventsAreForwarded() {
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.Registration("acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERED, "ok"))
        assertEquals(
            AccountStatus("acc-1", RegistrationState.REGISTERED, "ok"),
            listener.registrations.last(),
        )
        port.emit(BaresipNativePort.Event.AudioDevicesChanged)
        port.emit(BaresipNativePort.Event.SipLog("REGISTER ok"))
        port.emit(BaresipNativePort.Event.MessageReceived("acc-1", "sip:bob", "Bob", "hello", "m-2"))
        port.emitMessageState("m-2", VoipMessageStatus.DELIVERED)
        // video state is forwarded only for a live call; start one first.
        engine.syncAccounts(listOf(account()))
        val liveKey = engine.makeCall("acc-1", "sip:bob@example.com")!!
        port.emit(BaresipNativePort.Event.VideoState(liveKey, true, false, true, true))
        assertEquals(1, listener.audioDevices.size)
        assertEquals(listOf("REGISTER ok"), listener.logs)
        assertEquals(listOf("acc-1:sip:bob:Bob:hello:m-2"), listener.messages)
        assertEquals(listOf("m-2:DELIVERED:"), listener.messageStates)
        assertEquals(listOf("$liveKey:true:false:true:true"), listener.videoStates)
    }
}
