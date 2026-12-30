package org.evensteven.phone.sip

import org.evensteven.phone.data.SettingsSnapshotMapper
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #47 regression proof with two counting factories. The registry is
 * the production construction seam the coordinator calls from
 * `ensureEngine()`; the coordinator itself needs an Android runtime (the
 * module ships host JUnit only), so its wiring — registry construction,
 * unavailable-string surfacing, no leftover single-lambda seam — is pinned
 * by source assertions in [EngineSwitchSynchronizationTest].
 */
class SipEngineFactoryRegistryTest {

    private class NoopListener : VoipEngineListener {
        override fun onRegistrationChanged(status: AccountStatus) = Unit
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
        override fun onSipLog(line: String) = Unit
        override fun onSipMessageReceived(
            accountId: String, fromAddress: String, fromName: String, body: String, messageId: String,
        ) = Unit
        override fun onSipMessageStateChanged(
            messageId: String, status: VoipMessageStatus, errorDetail: String,
        ) = Unit
    }

    /** Minimal engine recording account syncs (registrations) and shutdown. */
    private class FakeEngine(val listener: VoipEngineListener) : SipEngine {
        var syncAccountsCalls = 0
        var shutdownCalls = 0
        override fun getAudioCodecs(): List<AudioCodecInfo> = emptyList()
        override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) = Unit
        override fun sendSipMessage(accountId: String, target: String, body: String): String? = null
        override fun syncAccounts(list: List<SipAccount>) { syncAccountsCalls++ }
        override fun refreshRegistrations() = Unit
        override fun onAppForeground() = Unit
        override fun onNetworkAvailable() = Unit
        override fun onPushWake() = Unit
        override fun removeAll() = Unit
        override fun shutdown(): Boolean { shutdownCalls++; return true }
        override fun makeCall(
            accountId: String, target: String, withVideo: Boolean, onCreated: (String) -> Unit,
        ): String? = null
        override fun answer(key: String, withVideo: Boolean) = Unit
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) = Unit
        override fun setVideoEnabled(key: String, enabled: Boolean) = Unit
        override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) = Unit
        override fun switchCamera(): Boolean = false
        override fun canSwitchCamera(): Boolean = false
        override fun verifyZrtpSas(key: String, verified: Boolean) = Unit
        override fun decline(key: String, busy: Boolean): Boolean = false
        override fun hangup(key: String): Boolean = false
        override fun hasCall(key: String): Boolean = false
        override fun getCallStats(key: String): SipCallStatsSnapshot? = null
        override fun setMute(muted: Boolean) = Unit
        override fun setHold(key: String, hold: Boolean): Boolean = false
        override fun sendDtmf(key: String, digit: Char): Boolean = false
        override fun setAudioRoute(key: String?, route: AudioRoute) = Unit
        override fun availableRoutes(): Set<AudioRoute> = emptySet()
        override fun currentRoute(key: String?): AudioRoute? = null
    }

    private class CountingFactory(private val fail: Boolean = false) {
        var calls = 0
        var lastEngine: FakeEngine? = null
        val createdEngines = mutableListOf<FakeEngine>()
        val create: (VoipEngineListener) -> SipEngine = { listener ->
            calls++
            if (fail) throw IllegalStateException("factory-boom-secret")
            FakeEngine(listener).also {
                lastEngine = it
                createdEngines.add(it)
            }
        }
    }

    private fun registryWith(
        linphone: CountingFactory,
        baresip: CountingFactory?,
    ): SipEngineFactoryRegistry = SipEngineFactoryRegistry(
        buildMap {
            put(SipEngineKind.LINPHONE, linphone.create)
            if (baresip != null) put(SipEngineKind.BARESIP, baresip.create)
        }
    )

    private val listener = NoopListener()

    @Test
    fun startupWithAbsentPersistedChoiceUsesLinphoneDefaultOnly() {
        val linphone = CountingFactory()
        val baresip = CountingFactory()
        val registry = registryWith(linphone, baresip)

        val result = registry.createSelected(rawPresent = false, raw = null, listener = listener)

        assertTrue(result is SipEngineFactoryRegistry.CreateResult.Created)
        assertEquals(
            SipEngineKind.LINPHONE,
            (result as SipEngineFactoryRegistry.CreateResult.Created).kind,
        )
        assertEquals(1, linphone.calls)
        assertEquals("unselected factory must not run at startup", 0, baresip.calls)
    }

    @Test
    fun persistedSelectionIsHonoredAfterRestart() {
        // First run: user persisted BARESIP. The persisted store is modeled
        // as the raw key/value map SettingsRepository reads back through
        // SettingsSnapshotMapper (decode pinned separately); a restart is a
        // fresh registry + fresh counting factories over the same map.
        val persisted = mapOf<String, Any?>(
            SettingsSnapshotMapper.KEY_SIP_ENGINE_CHOICE to "BARESIP",
        )
        val restored = SettingsSnapshotMapper.map(persisted)
        assertEquals("BARESIP", restored.sipEngineChoiceRaw)

        val linphone = CountingFactory()
        val baresip = CountingFactory()
        val registry = registryWith(linphone, baresip)
        val result = registry.createSelected(
            rawPresent = restored.sipEngineChoiceRaw != null,
            raw = restored.sipEngineChoiceRaw,
            listener = listener,
        )

        assertEquals(
            SipEngineKind.BARESIP,
            (result as SipEngineFactoryRegistry.CreateResult.Created).kind,
        )
        assertEquals(1, baresip.calls)
        assertEquals("default factory must not run after restart", 0, linphone.calls)
    }

    @Test
    fun absentImplementationForSelectedKindIsUnavailableWithZeroFactoryCalls() {
        val linphone = CountingFactory()
        // No BARESIP factory in this build (production today).
        val registry = registryWith(linphone, baresip = null)

        val result = registry.createSelected(rawPresent = true, raw = "BARESIP", listener = listener)

        assertEquals(
            SipEngineFactoryRegistry.CreateResult.Unavailable(
                SelectionUnavailableReason.NOT_AVAILABLE
            ),
            result,
        )
        assertEquals("no fallback engine may start", 0, linphone.calls)
        assertEquals(null, linphone.lastEngine)
    }

    @Test
    fun unknownPersistedValueIsUnavailableWithZeroFactoryCalls() {
        val linphone = CountingFactory()
        val baresip = CountingFactory()
        val registry = registryWith(linphone, baresip)

        val result = registry.createSelected(rawPresent = true, raw = "bogus", listener = listener)

        assertEquals(
            SipEngineFactoryRegistry.CreateResult.Unavailable(
                SelectionUnavailableReason.UNKNOWN_VALUE
            ),
            result,
        )
        assertEquals(0, linphone.calls)
        assertEquals(0, baresip.calls)
    }

    @Test
    fun emptyFactoryMapIsUnavailableForAbsentDefaultToo() {
        val registry = SipEngineFactoryRegistry(emptyMap())

        val result = registry.createSelected(rawPresent = false, raw = null, listener = listener)

        assertEquals(
            SipEngineFactoryRegistry.CreateResult.Unavailable(
                SelectionUnavailableReason.NOT_AVAILABLE
            ),
            result,
        )
    }

    @Test
    fun failedInitializationStartsNoOtherEngineAndRegistersNoAccount() {
        val linphone = CountingFactory()
        val baresip = CountingFactory(fail = true)
        val registry = registryWith(linphone, baresip)

        val result = registry.createSelected(rawPresent = true, raw = "BARESIP", listener = listener)

        val failed = result as SipEngineFactoryRegistry.CreateResult.Failed
        assertEquals(SipEngineKind.BARESIP, failed.kind)
        assertEquals("IllegalStateException", failed.errorCategory)
        assertTrue(
            "throwable message must not leak into the category",
            !failed.errorCategory.contains("secret"),
        )
        assertEquals(1, baresip.calls)
        assertEquals(
            "zero calls to the unselected factory when the selected engine fails",
            0, linphone.calls,
        )
        assertEquals(null, linphone.lastEngine)
        // Issue #47 "registers no account": the failing factory threw before any
        // engine instance existed, so neither factory ever handed out an engine
        // and no engine could sync (register) accounts.
        assertEquals(
            "failed factory must not have created an engine instance",
            emptyList<FakeEngine>(), baresip.createdEngines,
        )
        assertEquals(
            "unselected factory must not have created an engine instance",
            emptyList<FakeEngine>(), linphone.createdEngines,
        )
        assertEquals(null, baresip.lastEngine)
        assertEquals(
            "no engine instance exists, so no account sync may have run",
            0,
            (baresip.createdEngines + linphone.createdEngines).sumOf { it.syncAccountsCalls },
        )
    }

    @Test
    fun switchingWhileCallRingingIsDeferredThenAppliesAfterCallEnds() {
        val linphone = CountingFactory()
        val baresip = CountingFactory()
        val registry = registryWith(linphone, baresip)

        // Running engine: Linphone, created at startup (absent choice).
        val started = registry.createSelected(rawPresent = false, raw = null, listener = listener)
            as SipEngineFactoryRegistry.CreateResult.Created
        val ringingEngine = started.engine

        // User persists BARESIP while a call is ringing (active) / an
        // outgoing request is pending. The coordinator applies this same
        // gate in ensureEngine(): DEFERRED keeps the bound instance and
        // constructs nothing.
        val deferred = registry.decideSwitch(
            rawPresent = true, raw = "BARESIP",
            currentKind = SipEngineKind.LINPHONE, hasActiveOrPendingCall = true,
        )
        assertEquals(EngineSelection.EngineSwitchDecision.DEFERRED_ACTIVE_CALL, deferred)
        assertEquals("no switch construction while ringing", 0, baresip.calls)
        assertEquals(1, linphone.calls)
        assertSame(
            "call stays bound to the instance created at its start",
            ringingEngine, linphone.lastEngine,
        )

        // Call ended: the same persisted choice now switches on restart.
        // (Coordinator disposes the old instance at its #46 boundary first;
        // creation itself is this registry call.)
        val ready = registry.decideSwitch(
            rawPresent = true, raw = "BARESIP",
            currentKind = SipEngineKind.LINPHONE, hasActiveOrPendingCall = false,
        )
        assertEquals(EngineSelection.EngineSwitchDecision.SWITCH_ON_RESTART, ready)
        val switched = registry.createSelected(rawPresent = true, raw = "BARESIP", listener = listener)
            as SipEngineFactoryRegistry.CreateResult.Created
        assertEquals(SipEngineKind.BARESIP, switched.kind)
        assertEquals(1, baresip.calls)
        assertEquals(1, linphone.calls)
    }

    @Test
    fun unavailableSelectionWhileRunningKeepsCurrentWithoutConstructing() {
        val linphone = CountingFactory()
        val registry = registryWith(linphone, baresip = null)
        val started = registry.createSelected(rawPresent = false, raw = null, listener = listener)
            as SipEngineFactoryRegistry.CreateResult.Created

        val decision = registry.decideSwitch(
            rawPresent = true, raw = "BARESIP",
            currentKind = SipEngineKind.LINPHONE, hasActiveOrPendingCall = false,
        )

        assertEquals(EngineSelection.EngineSwitchDecision.UNAVAILABLE, decision)
        assertEquals("current engine untouched, nothing else constructed", 1, linphone.calls)
        assertSame(started.engine, linphone.lastEngine)
    }

    @Test
    fun createdEngineReceivesTheListenerPassedForThatInstance() {
        val linphone = CountingFactory()
        val baresip = CountingFactory()
        val registry = registryWith(linphone, baresip)
        val bindingLike = NoopListener()

        val result = registry.createSelected(
            rawPresent = true, raw = "BARESIP", listener = bindingLike,
        ) as SipEngineFactoryRegistry.CreateResult.Created

        assertSame(bindingLike, (result.engine as FakeEngine).listener)
        assertEquals(0, (result.engine as FakeEngine).syncAccountsCalls)
        assertEquals(0, linphone.calls)
    }

}
