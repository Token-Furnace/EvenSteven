package org.evensteven.phone

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #1241 / review #1488: own-network-loss grace at the service seam on an
 * Android runtime, real [UnifiedCallCoordinator] + fake engine (harness shape
 * of SipLineLabelSnapshotInstrumentedTest).
 *
 * - duplicate loss-driven ends deduplicated against the pending grace: no
 *   early finalize before expiry, exactly one termination;
 * - service termination counts sampled at 29/30/31 s from the loss;
 * - caller hang-up during loss processes at once and cancels the pending
 *   grace end (no late second termination);
 * - recovery cancels the pending end; the call survives.
 */
@RunWith(AndroidJUnit4::class)
class GraceDedupBoundaryInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private lateinit var context: Context
    private lateinit var sipRepository: SipAccountRepository
    private lateinit var callLogRepository: UnifiedCallLogRepository
    private lateinit var glyph: NothingGlyphManager
    private lateinit var coordinator: UnifiedCallCoordinator
    private lateinit var account: SipAccount
    private var fake: FakeEngine? = null

    private val callKey = "grace-incoming-1"
    private val ACCOUNT_ID = "grace-acct-1"

    private val factory: (VoipEngineListener) -> SipEngine = { listener ->
        FakeEngine(listener).also { fake = it }
    }

    @Before
    fun setUp() {
        context = instrumentation.targetContext.applicationContext
        sipRepository = SipAccountRepository(context)
        val simRepository = SimRepository(context)
        callLogRepository = UnifiedCallLogRepository(context, simRepository, sipRepository)
        glyph = NothingGlyphManager(context)
        account = SipAccount(
            id = ACCOUNT_ID, displayName = "Grace", username = "1", password = "synth",
            domain = "example.invalid", enabled = true,
        )
        sipRepository.deleteAccount(ACCOUNT_ID)
        assertTrue("synthetic account must save", sipRepository.saveAccount(account))
        coordinator = UnifiedCallCoordinator(
            context = context,
            simRepository = simRepository,
            sipAccountRepository = sipRepository,
            settingsRepository = SettingsRepository(context),
            ringSettingsRepository = RingSettingsRepository(context),
            callLogRepository = callLogRepository,
            glyphManager = glyph,
            sipEngineFactories = mapOf(
                SipEngineKind.LINPHONE to factory,
                SipEngineKind.BARESIP to factory,
            ),
        )
        onMain { coordinator.syncSipAccounts(listOf(account)) }
        assertNotNull("fake engine must be constructed", fake)
        pollTrue("engine active") { coordinator.sipEngineSettings.value.active != null }
    }

    @After
    fun tearDown() {
        runCatching { onMain { coordinator.stopAllSip() } }
        runCatching { glyph.stop() }
        runCatching { sipRepository.deleteAccount(ACCOUNT_ID) }
    }

    private fun onMain(block: () -> Unit) {
        instrumentation.runOnMainSync { block() }
    }

    private fun pollTrue(label: String, giveUpMs: Long = 10_000L, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + giveUpMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return
            Thread.sleep(50)
        }
        error("poll timeout: $label")
    }

    private fun ringIncoming() {
        onMain { checkNotNull(fake).fireIncoming(callKey, ACCOUNT_ID) }
        pollTrue("incoming ringing") {
            coordinator.callState.value.primaryCall?.phase == CallPhase.INCOMING
        }
    }

    private fun terminated(): Boolean = coordinator.sipActiveCall == null

    private fun sleepUntil(ms: Long) {
        val now = System.currentTimeMillis()
        if (ms > now) Thread.sleep(ms - now)
    }

    @Test
    fun duplicateLossEndsDedupeAgainstPendingGraceAndTerminatesOnceAtExpiry() {
        ringIncoming()
        val t0 = System.currentTimeMillis()
        onMain { coordinator.onOwnNetworkLost() }
        val engine = checkNotNull(fake)
        onMain { engine.fireEnded(callKey, "Call ended") } // loss-driven: held
        assertTrue("held end must keep the call ringing", !terminated())
        onMain { engine.fireEnded(callKey, "Call ended") } // duplicate loss-driven
        // Service termination counts: 29 s -> 0, 30 s -> 0 (owed at 30 s; the
        // ringing timer's 1,000 ms buffer lands the attempt ~31 s), then one.
        sleepUntil(t0 + 29_000)
        assertEquals("no termination at 29 s", false, terminated())
        sleepUntil(t0 + 30_500)
        assertEquals("no termination at 30 s", false, terminated())
        sleepUntil(t0 + 33_000)
        assertTrue("terminated once at expiry", terminated())
        sleepUntil(t0 + 36_000)
        assertTrue("still terminated, no duplicate storm", terminated())
    }

    @Test
    fun hangupDuringLossProcessesAtOnceAndCancelsPendingGraceEnd() {
        ringIncoming()
        val t0 = System.currentTimeMillis()
        onMain { coordinator.onOwnNetworkLost() }
        val engine = checkNotNull(fake)
        onMain { engine.fireEnded(callKey, "Call ended") } // held inside grace
        assertTrue("held end must keep the call ringing", !terminated())
        onMain { coordinator.declineSipCall(callKey) } // explicit hang-up during loss
        onMain { engine.fireEnded(callKey, "486 Busy Here") }
        sleepUntil(t0 + 5_000)
        assertTrue("explicit hang-up must terminate at once", terminated())
        sleepUntil(t0 + 34_000)
        assertTrue("still terminated, no late duplicate", terminated())
    }

    @Test
    fun recoveryCancelsPendingGraceEndAndCallSurvives() {
        ringIncoming()
        val t0 = System.currentTimeMillis()
        onMain { coordinator.onOwnNetworkLost() }
        val engine = checkNotNull(fake)
        onMain { engine.fireEnded(callKey, "Call ended") } // held inside grace
        assertTrue("held end must keep the call ringing", !terminated())
        onMain { coordinator.onOwnNetworkBack() }
        sleepUntil(t0 + 34_000)
        assertEquals("recovery must cancel the pending end: call survives", false, terminated())
    }

    private class FakeEngine(val listener: VoipEngineListener) : SipEngine {
        val liveKeys = mutableSetOf<String>()

        fun fireIncoming(callKey: String, accountId: String) {
            liveKeys += callKey
            listener.onIncomingCall(
                callKey = callKey,
                accountId = accountId,
                number = "15550000111",
                name = "Grace peer",
                hasVideoOffer = false,
                hasDisplayName = false,
                accountSnapshot = IncomingAccountSnapshot(
                    lineLabel = "Grace",
                    transportLabel = "tls",
                    mediaEncryption = SipMediaEncryption.SRTP,
                    enabledAtPin = true,
                    audioOnlyProvider = false,
                ),
            )
        }

        fun fireEnded(callKey: String, reason: String) {
            liveKeys -= callKey
            listener.onCallEnded(callKey, reason)
        }

        override fun syncAccounts(list: List<SipAccount>) { }
        override fun isLiveIncomingCall(key: String): Boolean = key in liveKeys
        override fun answer(key: String, withVideo: Boolean) { }
        override fun decline(key: String, busy: Boolean): Boolean = true
        override fun hangup(key: String): Boolean = true
        override fun hasCall(key: String): Boolean = key in liveKeys
        override fun availableRoutes(): Set<AudioRoute> = emptySet()
        override fun shutdown(): Boolean = true
        override fun getAudioCodecs(): List<AudioCodecInfo> = emptyList()
        override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) { }
        override fun sendSipMessage(accountId: String, target: String, body: String): String? = null
        override fun refreshRegistrations() { }
        override fun onAppForeground() { }
        override fun onNetworkAvailable() { }
        override fun onPushWake() { }
        override fun removeAll() { }
        override fun makeCall(
            accountId: String, target: String, withVideo: Boolean, onCreated: (String) -> Unit,
        ): String? = null
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) { }
        override fun setVideoEnabled(key: String, enabled: Boolean) { }
        override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) { }
        override fun switchCamera(): Boolean = false
        override fun canSwitchCamera(): Boolean = false
        override fun verifyZrtpSas(key: String, verified: Boolean) { }
        override fun getCallStats(key: String): SipCallStatsSnapshot? = null
        override fun setMute(muted: Boolean) { }
        override fun setHold(key: String, hold: Boolean): Boolean = false
        override fun sendDtmf(key: String, digit: Char): Boolean = false
        override fun setAudioRoute(key: String?, route: AudioRoute) { }
        override fun currentRoute(key: String?): AudioRoute? = null
    }
}
