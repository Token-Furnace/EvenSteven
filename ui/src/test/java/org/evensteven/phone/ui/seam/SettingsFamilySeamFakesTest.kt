package org.evensteven.phone.ui.seam

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #20 slice 6 settings-family seam exercises at the :ui boundary, driven ONLY
 * through hand-written fakes (no mocking library). Each test drives the branch
 * shapes named in its body; members without a call site stay uncovered:
 * SipAccountSeam getAccounts/retry/startFresh, BackupSeam.createBackup and
 * SpamListsSeam dismissPendingAdd/setBlock/refresh/remove are declared but
 * never invoked, ProviderMessagesSeam.mailboxRevision and the SpamListsSeam
 * list-flow states (lists/pendingAdd/addError/adding/addRefusal/saveFailed)
 * are never read, and the failure halves of BackupSeam inspectRestore/restore,
 * PushUiSeam.currentState's false branch, RingSettingsSeam.settings' non-empty
 * branch, sipAccountsPresent's false half and typedSpamListsPresent's true half
 * are not driven.
 */
class SettingsFamilySeamFakesTest {

    private class FakeSipAccountSeam(
        var topicUrl: String? = null,
        var voipMsDid: String = "",
        var token: String? = null,
        var relay: SeamRelayConfig? = null,
        var relays: Map<String, SeamRelayConfig> = emptyMap(),
        closed: Boolean = false,
        lost: Boolean = false,
    ) : SipAccountSeam {
        val setTopic = mutableListOf<Pair<String, String?>>()
        val setDid = mutableListOf<Pair<String, String?>>()
        val setToken = mutableListOf<Pair<String, String?>>()
        val setRelay = mutableListOf<Pair<String, SeamRelayConfig?>>()
        override val storeClosed: StateFlow<Boolean> = MutableStateFlow(closed)
        override val storeLost: StateFlow<Boolean> = MutableStateFlow(lost)
        override fun getAccounts(): List<SipAccount> = emptyList()
        override fun retry(): Boolean = true
        override fun startFresh(): Boolean = false
        override fun getNtfyTopicUrl(accountId: String): String? = topicUrl
        override fun setNtfyTopicUrl(accountId: String, url: String?): Boolean {
            setTopic.add(accountId to url)
            return url != null
        }
        override fun getVoipMsDid(accountId: String): String = voipMsDid
        override fun setVoipMsDid(accountId: String, did: String?) {
            setDid.add(accountId to did)
        }
        override fun voipMsToken(accountId: String): String? = token
        override fun setVoipMsToken(accountId: String, token: String?) {
            setToken.add(accountId to token)
        }
        override fun messageRelay(accountId: String): SeamRelayConfig? = relay
        override fun setMessageRelay(accountId: String, relay: SeamRelayConfig?) {
            setRelay.add(accountId to relay)
        }
        override fun getMessageRelays(): Map<String, SeamRelayConfig> = relays
    }

    @Test
    fun sipAccountSeam_topicBranches() {
        val fake = FakeSipAccountSeam(topicUrl = "https://ntfy.example/t")
        assertEquals("https://ntfy.example/t", fake.getNtfyTopicUrl("a1"))
        assertTrue(fake.setNtfyTopicUrl("a1", "https://ntfy.example/u"))
        assertEquals("a1" to "https://ntfy.example/u", fake.setTopic.single())
        val empty = FakeSipAccountSeam()
        assertNull(empty.getNtfyTopicUrl("a1"))
        assertFalse(empty.setNtfyTopicUrl("a1", null))
    }

    @Test
    fun sipAccountSeam_didTokenRelayBranches() {
        val fake = FakeSipAccountSeam(voipMsDid = "9025550100", token = "tok", relay = SeamRelayConfig("https://r", "t", ""))
        assertEquals("9025550100", fake.getVoipMsDid("a1"))
        fake.setVoipMsDid("a1", null)
        assertEquals("a1" to null, fake.setDid.single())
        assertEquals("tok", fake.voipMsToken("a1"))
        fake.setVoipMsToken("a1", "new")
        assertEquals("a1" to "new", fake.setToken.single())
        assertEquals(SeamRelayConfig("https://r", "t", ""), fake.messageRelay("a1"))
        fake.setMessageRelay("a1", null)
        assertEquals("a1" to null, fake.setRelay.single())
        assertTrue(fake.getMessageRelays().isEmpty())
        fake.relays = mapOf("a1" to SeamRelayConfig("https://r", "t", "", isUsable = true))
        assertEquals(true, fake.getMessageRelays()["a1"]?.isUsable)
    }

    @Test
    fun sipAccountSeam_storeFlowBranches() {
        assertFalse(FakeSipAccountSeam().storeClosed.value)
        assertTrue(FakeSipAccountSeam(closed = true).storeClosed.value)
        assertFalse(FakeSipAccountSeam().storeLost.value)
        assertTrue(FakeSipAccountSeam(lost = true).storeLost.value)
    }

    private class FakeProviderMessagesSeam(var sawOther: Boolean = false, var gap: Boolean = false) : ProviderMessagesSeam {
        val changed = mutableListOf<String>()
        val invalidated = mutableListOf<String>()
        override val mailboxRevision: StateFlow<Int> = MutableStateFlow(0)
        override fun mailboxSawOtherNumber(accountId: String): Boolean = sawOther
        override fun mailboxGap(accountId: String): Boolean = gap
        override fun sourceChanged(accountId: String) {
            changed.add(accountId)
        }
        override fun invalidatePort(accountId: String) {
            invalidated.add(accountId)
        }
    }

    @Test
    fun providerMessagesSeam_branches() {
        val fake = FakeProviderMessagesSeam(sawOther = true)
        assertTrue(fake.mailboxSawOtherNumber("a1"))
        fake.sourceChanged("a1")
        fake.invalidatePort("a1")
        assertEquals(listOf("a1"), fake.changed)
        assertEquals(listOf("a1"), fake.invalidated)
        assertFalse(FakeProviderMessagesSeam().mailboxSawOtherNumber("a1"))
    }

    private class FakeSettingsSeam : SettingsSeam {
        val calls = mutableListOf<String>()
        override fun setBatteryExemptionAsked() {
            calls.add("batteryAsked")
        }
        override fun setFsiExplainerDismissed(dismissed: Boolean) {
            calls.add("fsi:$dismissed")
        }
        override fun setPushEnabled(enabled: Boolean) {
            calls.add("push:$enabled")
        }
        override fun setPushWakeChoice(choiceName: String) {
            calls.add("wake:$choiceName")
        }
        override fun setPushMode(modeName: String) {
            calls.add("mode:$modeName")
        }
        override fun setPushDistributorPackage(packageName: String) {
            calls.add("dist:$packageName")
        }
        override fun setPushNtfyConfig(serverUrl: String, topic: String) {
            calls.add("ntfy:$serverUrl/$topic")
        }
        override fun setPushRfc8599Enabled(enabled: Boolean) {
            calls.add("rfc:$enabled")
        }
        override fun setPushWebPushEncrypted(enabled: Boolean) {
            calls.add("webpush:$enabled")
        }
        override fun ntfyServerUrl(): String = "https://ntfy.example"
    }

    @Test
    fun settingsSeam_writerBranches() {
        val fake = FakeSettingsSeam()
        fake.setFsiExplainerDismissed(true)
        fake.setPushEnabled(false)
        fake.setPushWakeChoice("ALWAYS_ON")
        fake.setPushMode("UNIFIED_PUSH")
        fake.setPushDistributorPackage("pkg")
        fake.setPushNtfyConfig("https://s", "topic")
        fake.setPushRfc8599Enabled(true)
        fake.setPushWebPushEncrypted(false)
        assertEquals(
            listOf("fsi:true", "push:false", "wake:ALWAYS_ON", "mode:UNIFIED_PUSH", "dist:pkg", "ntfy:https://s/topic", "rfc:true", "webpush:false"),
            fake.calls,
        )
        assertEquals("https://ntfy.example", fake.ntfyServerUrl())
    }

    private class FakePushUiSeam : PushUiSeam {
        val wakes = mutableListOf<String>()
        val switches = mutableListOf<String>()
        override fun handleIncomingPushWake() {
            wakes.add("wake")
        }
        override fun beginDistributorSwitch(previousDistributor: String) {
            switches.add(previousDistributor)
        }
        override fun currentDisplayEndpoint(): String = "display"
        override fun currentShareableEndpoint(): String = "share"
        override fun currentState(): SeamPushRuntimeState = SeamPushRuntimeState(connected = true)
        override fun observeState(listener: (SeamPushRuntimeState) -> Unit): () -> Unit {
            listener(SeamPushRuntimeState(connected = false))
            return {}
        }
        override fun startOrUpdate() {
            wakes.add("lifecycle")
        }
        override fun discoverDistributors(): List<SeamPushDistributor> =
            listOf(SeamPushDistributor("pkg", "label"))
        override fun getOrCreateKeys(): SeamWebPushKeys = SeamWebPushKeys(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        override fun getNtfyAuthToken(): String = "token"
        override fun setNtfyAuthToken(token: String) {
            wakes.add("token:$token")
        }
    }

    @Test
    fun pushUiSeam_branches() {
        val fake = FakePushUiSeam()
        fake.handleIncomingPushWake()
        fake.beginDistributorSwitch("old")
        assertEquals("display", fake.currentDisplayEndpoint())
        assertEquals("share", fake.currentShareableEndpoint())
        assertTrue(fake.currentState().connected)
        var seen: SeamPushRuntimeState? = null
        fake.observeState { seen = it }
        assertFalse(seen!!.connected)
        fake.startOrUpdate()
        assertEquals(SeamPushDistributor("pkg", "label"), fake.discoverDistributors().single())
        // SeamWebPushKeys markers are one-byte sentinels (1/2/3), not 3-byte payloads.
        assertEquals(1, fake.getOrCreateKeys().privateKeyPkcs8.size)
        assertEquals(1, fake.getOrCreateKeys().publicKey.size)
        assertEquals(1, fake.getOrCreateKeys().authSecret.size)
        assertEquals("token", fake.getNtfyAuthToken())
        fake.setNtfyAuthToken("t2")
        assertTrue(fake.wakes.contains("token:t2"))
        assertEquals(listOf("old"), fake.switches)
    }

    private class FakeRingSettingsSeam : RingSettingsSeam {
        val tones = mutableListOf<String>()
        val cleared = mutableListOf<String>()
        val sets = mutableListOf<Pair<String, org.evensteven.phone.ui.ring.AccountRingSettings>>()
        override val settings: StateFlow<Map<String, org.evensteven.phone.ui.ring.AccountRingSettings>> =
            MutableStateFlow(emptyMap())
        override fun set(accountKey: String, value: org.evensteven.phone.ui.ring.AccountRingSettings) {
            sets.add(accountKey to value)
        }
        override fun importCustomTone(accountKey: String, uri: android.net.Uri): Result<String> {
            tones.add(accountKey)
            return if (tones.size % 2 == 1) Result.success("ok") else Result.failure(IllegalStateException("no"))
        }
        override fun clearCustomTone(accountKey: String) {
            cleared.add(accountKey)
        }
    }

    @Test
    fun ringSettingsSeam_branches() {
        val fake = FakeRingSettingsSeam()
        assertTrue(fake.settings.value.isEmpty())
        fake.set("k", org.evensteven.phone.ui.ring.AccountRingSettings.DEFAULT)
        assertEquals("k", fake.sets.single().first)
        assertTrue(fake.importCustomTone("k", stubUri()).isSuccess)
        assertTrue(fake.importCustomTone("k", stubUri()).isFailure)
        fake.clearCustomTone("k")
        assertEquals(listOf("k"), fake.cleared)
    }

    private class FakeCallCoordinatorSeam : CallCoordinatorSeam {
        val synced = mutableListOf<List<SipAccount>>()
        override fun syncSipAccounts(accounts: List<SipAccount>) {
            synced.add(accounts)
        }
    }

    @Test
    fun callCoordinatorSeam_branches() {
        val fake = FakeCallCoordinatorSeam()
        fake.syncSipAccounts(emptyList())
        fake.syncSipAccounts(listOf(SipAccount(id = "a1", displayName = "A", username = "a", password = "p", domain = "example.invalid")))
        assertEquals(2, fake.synced.size)
        assertTrue(fake.synced[1].single().id == "a1")
    }

    private class FakeRemoteControlKeySeam(var count: Int = 0) : RemoteControlKeySeam {
        override fun pairedKeyCount(): Int = count
    }

    @Test
    fun remoteControlKeySeam_branches() {
        assertEquals(0, FakeRemoteControlKeySeam().pairedKeyCount())
        assertEquals(5, FakeRemoteControlKeySeam(count = 5).pairedKeyCount())
    }

    private class FakeBackupSeam : BackupSeam {
        var needs = true
        val restarted = mutableListOf<Boolean>()
        override suspend fun createBackup(passphrase: CharArray?): ByteArray = byteArrayOf(1)
        override fun needsPassphrase(file: ByteArray): Boolean = needs
        override fun inspectRestore(file: ByteArray, passphrase: CharArray?): Result<SeamBackupInspection> =
            Result.success(SeamBackupInspection(tailscaleNodeState = true))
        override suspend fun restore(file: ByteArray, passphrase: CharArray?): Result<SeamRestoreSummary> =
            Result.success(
                SeamRestoreSummary(
                    lines = 2, tailscaleSettings = true, tailscaleSignIn = false, preferences = 1, credentialsIncluded = true,
                    texts = 4, pictures = 3, historyFailed = false,
                )
            )
        override fun restartServices(context: Context, restartTailscale: Boolean) {
            restarted.add(restartTailscale)
        }
        override fun sipAccountsPresent(): Boolean = true
        override fun typedSpamListsPresent(): Boolean = false
    }

    @Test
    fun backupSeam_branches() {
        val fake = FakeBackupSeam()
        fake.needs = true
        assertTrue(fake.needsPassphrase(byteArrayOf()))
        fake.needs = false
        assertFalse(fake.needsPassphrase(byteArrayOf()))
        assertTrue(fake.inspectRestore(byteArrayOf(), null).getOrThrow().tailscaleNodeState)
        val summary = kotlinx.coroutines.runBlocking { fake.restore(byteArrayOf(), null).getOrThrow() }
        assertEquals(2, summary.lines)
        assertEquals(4, summary.textsShown)
        assertEquals(3, summary.picturesShown)
        assertFalse(summary.historyFailed)
        fake.restartServices(stubContext(), restartTailscale = true)
        fake.restartServices(stubContext(), restartTailscale = false)
        assertEquals(listOf(true, false), fake.restarted)
        assertTrue(fake.sipAccountsPresent())
        assertFalse(fake.typedSpamListsPresent())
    }

    private class FakeSpamListsSeam : SpamListsSeam {
        val scheduled = mutableListOf<Context>()
        override val lists: StateFlow<List<SeamSpamListRow>> = MutableStateFlow(emptyList())
        override val pendingAdd: StateFlow<SeamPendingAdd?> = MutableStateFlow(null)
        override val addError: StateFlow<SeamSpamListError?> = MutableStateFlow(null)
        override val adding: StateFlow<Boolean> = MutableStateFlow(false)
        override val addRefusal: StateFlow<SeamSpamListRefusal?> = MutableStateFlow(null)
        override val saveFailed: StateFlow<Boolean> = MutableStateFlow(false)
        override fun beginAdd(offer: SeamSpamListOffer): Boolean = offer.url.isNotEmpty()
        override fun confirmAddValid(pending: SeamPendingAdd): Boolean = pending.ref != null
        override fun dismissPendingAdd() {}
        override fun setBlock(id: String, block: Boolean) {}
        override fun refresh(id: String, userAsked: Boolean) {}
        override fun remove(id: String) {}
        override fun schedule(context: Context) {
            scheduled.add(context)
        }
        override fun maxLists(): Int = 10
        override fun refusal(offerUrl: String, listUrls: List<String>, listCount: Int): SeamSpamListRefusal? =
            when {
                listUrls.contains(offerUrl) -> SeamSpamListRefusal.DUPLICATE
                listCount >= 10 -> SeamSpamListRefusal.FULL
                else -> null
            }
    }

    @Test
    fun spamListsSeam_branches() {
        val fake = FakeSpamListsSeam()
        assertTrue(fake.beginAdd(SeamSpamListOffer(name = "n", url = "u", termsUrl = "t")))
        assertFalse(fake.beginAdd(SeamSpamListOffer(name = "n", url = "", termsUrl = "t")))
        assertFalse(fake.confirmAddValid(SeamPendingAdd("n", 0, 0, 0)))
        assertTrue(fake.confirmAddValid(SeamPendingAdd("n", 0, 0, 0, ref = Any())))
        fake.schedule(stubContext())
        assertEquals(1, fake.scheduled.size)
        assertEquals(10, fake.maxLists())
        assertEquals(SeamSpamListRefusal.DUPLICATE, fake.refusal("u", listOf("u"), 1))
        assertEquals(SeamSpamListRefusal.FULL, fake.refusal("other", emptyList(), 10))
        assertNull(fake.refusal("other", emptyList(), 1))
    }

    // android.net.Uri is abstract with a package-private Stub!-throwing ctor and
    // the SDK stubs expose no concrete subclass, so allocate the test-local
    // concrete double SeamTestUri instead (fakes never dereference the uri).
    private fun stubUri(): android.net.Uri = stubInstance(android.net.SeamTestUri::class.java)
    private fun stubContext(): Context = stubInstance(android.content.ContextWrapper::class.java)
    private fun <T> stubInstance(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe")
        theUnsafe.isAccessible = true
        val unsafe = theUnsafe.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return allocate.invoke(unsafe, type) as T
    }
}
