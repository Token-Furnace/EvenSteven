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
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #49 Leg-B behavioural pin (complement of the merged source-wiring pin
 * [org.evensteven.phone.service.SipLineLabelSnapshotWiringTest], PR #797).
 *
 * Drives the real [UnifiedCallCoordinator] on an Android runtime with real
 * repositories and a fake [SipEngine] injected through the existing
 * `sipEngineFactories` constructor seam - no mocks, no production edits:
 *
 *  1. The engine syncs account "Lab6013" (its INVITE-pending pin).
 *  2. The account is renamed to "EDITEDTEST" in the same
 *     [SipAccountRepository] instance the coordinator reads, BEFORE the
 *     INVITE is delivered (the rename-mid-ring race).
 *  3. The fake engine delivers the INVITE with the snapshot it pinned at
 *     sync time ("Lab6013"), then a second sync delivers the rename (the
 *     in-window REGISTER analogue).
 *  4. The call is answered, connected and ended.
 *  5. The stored history column and the read-back record both still say
 *     "Lab6013" - an INVITE-path or end-path repository re-read turns this
 *     test RED.
 *
 * Runs against synthetic data only: one synthetic account id and one
 * sentinel number. The encrypted SIP prefs blob is byte-restored, and the
 * test history rows are deleted, in tearDown.
 */
@RunWith(AndroidJUnit4::class)
class SipLineLabelSnapshotInstrumentedTest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private lateinit var context: Context
    private lateinit var sipRepository: SipAccountRepository
    private lateinit var callLogRepository: UnifiedCallLogRepository
    private lateinit var glyph: NothingGlyphManager
    private lateinit var coordinator: UnifiedCallCoordinator
    private lateinit var account: SipAccount
    private var fake: FakeEngine? = null
    private var prefsBackup: Map<String, String?> = emptyMap()

    private val sipPrefsName = "evensteven_sip_accounts"
    private val callKey = "legb49-call-1"

    /** Shared fake factory: exactly one engine is created per coordinator. */
    private val factory: (VoipEngineListener) -> SipEngine = { listener ->
        FakeEngine(listener).also { fake = it }
    }

    @Before
    fun setUp() {
        context = instrumentation.targetContext.applicationContext
        // Byte-identical restore of the encrypted account blob on teardown:
        // the test must never disturb real/fixture lines on the emulator.
        val prefs = context.getSharedPreferences(sipPrefsName, Context.MODE_PRIVATE)
        prefsBackup = prefs.all.mapValues { (it.value as? String) }

        sipRepository = SipAccountRepository(context)
        val simRepository = SimRepository(context)
        callLogRepository = UnifiedCallLogRepository(context, simRepository, sipRepository)
        glyph = NothingGlyphManager(context)
        account = SipAccount(
            id = ACCOUNT_ID,
            displayName = "Lab6013",
            username = "6013",
            password = SYNTHETIC_PASSWORD,
            domain = "example.invalid",
            enabled = true,
        )
        assertTrue("seed account must be policy-clean", !account.requiresPolicyReview)
        // One synthetic account on top of the existing store (saveAccount
        // keeps every other record); removed/restored on teardown.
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
            // Both bundled kinds map to the same fake so a persisted engine
            // choice on the emulator cannot make the test non-deterministic.
            sipEngineFactories = mapOf(
                SipEngineKind.LINPHONE to factory,
                SipEngineKind.BARESIP to factory,
            ),
        )
        // Creates the fake engine through the production factory registry
        // (this path writes no persisted setting).
        onMain { coordinator.syncSipAccounts(listOf(account)) }
        assertNotNull("fake engine must be constructed", fake)
        pollUntil("engine kind must be reported active") {
            coordinator.sipEngineSettings.value.active != null
        }
    }

    @After
    fun tearDown() {
        runCatching { onMain { coordinator.stopAllSip() } }
        runCatching { glyph.stop() }
        runCatching {
            callLogRepository.writableDatabase.delete(
                "sip_call_logs", "remote_number = ?", arrayOf(SENTINEL_NUMBER)
            )
        }
        // Deliberately not closing the helper: addSipCallRecord's IO refresh may
        // still be running, and closing under it would crash the test process.
        runCatching { sipRepository.deleteAccount(ACCOUNT_ID) }
        val prefs = context.getSharedPreferences(sipPrefsName, Context.MODE_PRIVATE)
        prefs.edit().apply {
            prefsBackup.forEach { (key, value) ->
                if (value == null) remove(key) else putString(key, value)
            }
        }.commit()
    }

    @Test
    fun inviteSnapshotLabelSurvivesMidRingRenameThroughAnswerAndEnd() {
        val engine = checkNotNull(fake)
        val beforeId = maxSipRowId()

        // 1) INVITE-pending pin: the engine has synced "Lab6013".
        assertEquals("Lab6013", engine.lastSynced.first { it.id == ACCOUNT_ID }.effectiveLabel)

        // 2) Rename the SAME repository instance the coordinator reads, with
        //    no engine sync yet: the INVITE is still pending.
        assertTrue(
            "rename must persist on the coordinator's repository",
            sipRepository.saveAccount(account.copy(displayName = "EDITEDTEST"))
        )
        assertEquals("EDITEDTEST", sipRepository.getAccount(ACCOUNT_ID)?.displayName)
        assertEquals("EDITEDTEST", sipRepository.getAccount(ACCOUNT_ID)?.effectiveLabel)

        // 3) INVITE arrives carrying the pinned snapshot ("Lab6013"), derived
        //    by the fake from its pre-rename sync - not handed in by the test.
        assertNull("no cellular leg may busy-gate the INVITE", coordinator.cellularCallManager.snapshot.value.primary)
        onMain { engine.fireIncoming(callKey, ACCOUNT_ID) }
        assertEquals("fake must pin the pre-rename label", "Lab6013", engine.lastSnapshot?.lineLabel)
        assertEquals(
            "published line label must be the INVITE snapshot, not the renamed account",
            "Lab6013",
            coordinator.callState.value.primaryCall?.lineLabel
        )

        // 4) In-window REGISTER analogue: the rename reaches the engine
        //    while the call still rings. The published call must not move.
        val syncsBefore = engine.syncCalls
        onMain { coordinator.syncSipAccounts(sipRepository.getAccounts()) }
        assertTrue("rename must trigger another engine sync", engine.syncCalls > syncsBefore)
        assertEquals(
            "engine must have seen the renamed account in-window",
            "EDITEDTEST",
            engine.lastSynced.first { it.id == ACCOUNT_ID }.effectiveLabel
        )
        assertEquals(
            "mid-ring REGISTER must not re-label the ringing call",
            "Lab6013",
            coordinator.callState.value.primaryCall?.lineLabel
        )

        // 5) Answer + connect + end.
        onMain { coordinator.answerSipCall(callKey) }
        assertEquals("engine answer must be requested", listOf(callKey), engine.answeredKeys)
        assertEquals("answer preserves the label", "Lab6013", coordinator.callState.value.primaryCall?.lineLabel)
        assertEquals(CallPhase.CONNECTING, coordinator.callState.value.primaryCall?.phase)

        onMain { engine.fireConnected(callKey) }
        assertEquals(CallPhase.ACTIVE, coordinator.callState.value.primaryCall?.phase)
        assertEquals("connect preserves the label", "Lab6013", coordinator.callState.value.primaryCall?.lineLabel)

        onMain { engine.fireEnded(callKey) }

        // 6) Stored column (raw DB, scoped row) and read-back record (merged
        //    flow through SipHistoryLineLabel.resolve) both keep the snapshot.
        val row = pollStoredRow(beforeId)
        assertEquals("stored history label must be the INVITE snapshot", "Lab6013", row.accountLabel)
        assertEquals("stored history row must be this account", ACCOUNT_ID, row.accountId)
        assertEquals(1, sipRowCountAfter(beforeId))

        val record = pollRecord()
        assertEquals("read-back label must be the INVITE snapshot", "Lab6013", record.lineLabel)
        assertEquals(CallLineId.Sip(ACCOUNT_ID), record.lineId)
        assertEquals("the call was answered, not missed", CallDirection.INCOMING, record.direction)
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun pollUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        throw AssertionError("timed out: $what")
    }

    private fun maxSipRowId(): Long =
        callLogRepository.readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(id), 0) FROM sip_call_logs WHERE remote_number=?",
            arrayOf(SENTINEL_NUMBER)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    private fun sipRowCountAfter(beforeId: Long): Int =
        callLogRepository.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM sip_call_logs WHERE remote_number=? AND account_id=? AND id>?",
            arrayOf(SENTINEL_NUMBER, ACCOUNT_ID, beforeId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    private data class StoredRow(val accountLabel: String, val accountId: String)

    private fun pollStoredRow(beforeId: Long): StoredRow {
        var row: StoredRow? = null
        pollUntil("stored sip_call_logs row") {
            callLogRepository.readableDatabase.rawQuery(
                "SELECT account_label, account_id FROM sip_call_logs " +
                    "WHERE remote_number=? AND account_id=? AND id>? ORDER BY id DESC LIMIT 1",
                arrayOf(SENTINEL_NUMBER, ACCOUNT_ID, beforeId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    row = StoredRow(cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty())
                }
            }
            row != null
        }
        return checkNotNull(row)
    }

    private fun pollRecord(): UnifiedCallRecord {
        var record: UnifiedCallRecord? = null
        pollUntil("merged call-log record") {
            record = callLogRepository.callLogs.value.firstOrNull {
                it.remoteNumber == SENTINEL_NUMBER && it.transportType == CallTransportType.SIP
            }
            record != null
        }
        return checkNotNull(record)
    }

    /**
     * Fake SIP engine: copies the shape of the existing host fake
     * (SipEngineFactoryRegistryTest.FakeEngine) and records what the
     * coordinator drives. The INVITE snapshot is derived from the account
     * meta captured by the LAST syncAccounts - exactly the engine-side pin -
     * so the test cannot hand itself the label it wants to prove.
     */
    private class FakeEngine(val listener: VoipEngineListener) : SipEngine {
        val liveKeys = mutableSetOf<String>()
        val answeredKeys = mutableListOf<String>()
        var syncCalls = 0
            private set
        var lastSynced: List<SipAccount> = emptyList()
            private set
        var lastSnapshot: IncomingAccountSnapshot? = null
            private set

        fun fireIncoming(callKey: String, accountId: String) {
            val meta = lastSynced.first { it.id == accountId }
            val snapshot = IncomingAccountSnapshot(
                lineLabel = meta.effectiveLabel,
                transportLabel = meta.transport.label,
                mediaEncryption = meta.mediaEncryption,
                enabledAtPin = meta.enabled,
                audioOnlyProvider = false,
            )
            lastSnapshot = snapshot
            liveKeys += callKey
            listener.onIncomingCall(
                callKey = callKey,
                accountId = accountId,
                number = SENTINEL_NUMBER,
                name = "Lab peer",
                hasVideoOffer = false,
                hasDisplayName = false,
                accountSnapshot = snapshot,
            )
        }

        fun fireConnected(callKey: String) = listener.onCallConnected(callKey, "opus")

        fun fireEnded(callKey: String) {
            liveKeys -= callKey
            listener.onCallEnded(callKey, "Call ended")
        }

        override fun syncAccounts(list: List<SipAccount>) {
            syncCalls++
            lastSynced = list
        }

        override fun isLiveIncomingCall(key: String): Boolean = key in liveKeys
        override fun answer(key: String, withVideo: Boolean) {
            answeredKeys += key
        }

        override fun availableRoutes(): Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        override fun shutdown(): Boolean = true

        // Unused surface of the interface for this test.
        override fun getAudioCodecs(): List<AudioCodecInfo> = emptyList()
        override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) = Unit
        override fun sendSipMessage(accountId: String, target: String, body: String): String? = null
        override fun refreshRegistrations() = Unit
        override fun onAppForeground() = Unit
        override fun onNetworkAvailable() = Unit
        override fun onPushWake() = Unit
        override fun removeAll() = Unit
        override fun makeCall(
            accountId: String,
            target: String,
            withVideo: Boolean,
            onCreated: (String) -> Unit,
        ): String? = null
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) = Unit
        override fun setVideoEnabled(key: String, enabled: Boolean) = Unit
        override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) = Unit
        override fun switchCamera(): Boolean = false
        override fun canSwitchCamera(): Boolean = false
        override fun verifyZrtpSas(key: String, verified: Boolean) = Unit
        override fun decline(key: String, busy: Boolean): Boolean = false
        override fun hangup(key: String): Boolean = false
        override fun hasCall(key: String): Boolean = key in liveKeys
        override fun getCallStats(key: String): SipCallStatsSnapshot? = null
        override fun setMute(muted: Boolean) = Unit
        override fun setHold(key: String, hold: Boolean): Boolean = false
        override fun sendDtmf(key: String, digit: Char): Boolean = false
        override fun setAudioRoute(key: String?, route: AudioRoute) = Unit
        override fun currentRoute(key: String?): AudioRoute? = null
    }

    private companion object {
        const val ACCOUNT_ID = "legb49-synthetic-account"
        const val SYNTHETIC_PASSWORD = "synthetic-not-a-secret"
        const val SENTINEL_NUMBER = "+15550149999"
    }
}
