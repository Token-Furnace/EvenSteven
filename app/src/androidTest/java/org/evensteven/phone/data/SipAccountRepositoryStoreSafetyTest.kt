package org.evensteven.phone.data

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.eventlog.accounts.AccountsKeyManager
import org.evensteven.phone.eventlog.accounts.SipAccountsStore
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore

/**
 * #851 step 3 instrumented regression for the encrypted SIP-accounts store:
 * round-trip CRUD, key-loss quarantine (never a silent wipe), write refusal,
 * explicit reset, per-line secret cascade, field fidelity and no plaintext at
 * rest. Synthetic accounts only (`*.example.invalid`, fixture passwords).
 *
 * OWED-RUN: phones are off limits and no emulator is claimed for this PR;
 * this suite compiles here but is honestly not executed yet.
 */
@RunWith(AndroidJUnit4::class)
class SipAccountRepositoryStoreSafetyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        wipe()
    }

    @After
    fun tearDown() {
        wipe()
    }

    /** Mirrors the store's on-disk names (stable contract, like the old prefs pins). */
    private fun accountsDir(): File = File(context.noBackupFilesDir, "accounts")

    private fun databaseFile(): File = File(accountsDir(), "accounts.db")

    private fun wipe() {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(AccountsKeyManager.KEY_ALIAS) }
        context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        accountsDir().listFiles()?.forEach { it.delete() }
        context.getSharedPreferences(LegacySipAccountImport.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun synthetic(id: String) = SipAccount(
        id = id,
        displayName = "Synthetic $id",
        callerIdName = "  Caller \"$id\"  ",
        username = "user-$id",
        password = "synthetic-password-$id",
        domain = "pbx.example.invalid",
        signalingProxyType = org.evensteven.phone.model.SignalingProxyType.SOCKS5,
        signalingProxyHost = "socks.example.invalid",
        signalingProxyPort = 1080,
        signalingProxyUsername = "synthetic-socks-user",
        signalingProxyPassword = "synthetic-socks-pass-$id",
        signalingProxyAuthRequired = true,
        turnRelayHost = "turn.example.invalid",
        turnRelayPort = 5349,
        turnRelayUsername = "synthetic-turn-user",
        turnRelayPassword = "synthetic-turn-pass-$id",
        enabled = true,
    )

    @Test
    fun freshStoreIsEmptyAndWritable() {
        val repo = SipAccountRepository(context)
        assertFalse(repo.isStoreUnreadable)
        assertTrue(repo.getAccounts().isEmpty())
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertEquals(listOf("1001"), repo.getAccounts().map { it.id })
    }

    /** Settings backup (#783) reads and writes the encrypted store, and can be undone. */
    @Test
    fun backupRestoresLinesAndSecretsAndCanBeUndone() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        repo.setVoipMsToken("1001", "synthetic-token")
        repo.setNtfyAuthToken("synthetic-ntfy")
        val backup = repo.exportSnapshot(includeCredentials = true)
        assertTrue(repo.deleteAccount("1001"))
        assertTrue(repo.saveAccount(synthetic("1002")))
        repo.setNtfyAuthToken("synthetic-ntfy-later")
        val undo = repo.checkpoint()

        assertTrue(repo.restoreSnapshot(backup))
        assertEquals(listOf("1001"), SipAccountRepository(context).getAccounts().map { it.id })
        assertEquals("synthetic-token", repo.getVoipMsTokens()["1001"])
        assertEquals("synthetic-ntfy", repo.getNtfyAuthToken())

        undo()
        assertEquals(listOf("1002"), SipAccountRepository(context).getAccounts().map { it.id })
        assertTrue(repo.getVoipMsTokens().isEmpty())
        assertEquals("synthetic-ntfy-later", repo.getNtfyAuthToken())
    }

    @Test
    fun roundTripAcrossReopen() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertTrue(repo.saveAccount(synthetic("1002")))
        val reopened = SipAccountRepository(context)
        assertFalse(reopened.isStoreUnreadable)
        assertEquals(listOf("1001", "1002"), reopened.getAccounts().map { it.id })
        val account = reopened.getAccount("1001")!!
        assertEquals("Caller 1001", account.callerIdName)
        assertEquals("synthetic-password-1001", account.password)
        assertEquals("synthetic-socks-pass-1001", account.signalingProxyPassword)
        assertEquals("synthetic-turn-pass-1001", account.turnRelayPassword)
        assertEquals(1080, account.signalingProxyPort)
        assertEquals(5349, account.turnRelayPort)
    }

    @Test
    fun keyLossQuarantinesAndRefusesWritesWithoutWiping() {
        assumeTrue("before API 31 a missing key may be a passing error", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertTrue(repo.setNtfyTopicUrl("1001", "https://ntfy.example/kept"))
        val dbBefore = databaseFile().length()
        assertTrue(dbBefore > 0)
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .deleteEntry(AccountsKeyManager.KEY_ALIAS)

        val reopened = SipAccountRepository(context)
        assertTrue("alias loss must quarantine", reopened.isStoreUnreadable)
        assertTrue(reopened.getAccounts().isEmpty())
        assertFalse(reopened.saveAccount(synthetic("1004")))
        assertFalse(reopened.deleteAccount("1001"))
        assertFalse(reopened.setNtfyTopicUrl("1001", "https://ntfy.example/refused"))
        assertTrue(reopened.getNtfyTopicUrls().isEmpty())
        // The old database was set aside, not deleted.
        val setAside = accountsDir().listFiles()!!
            .filter { it.name.contains(".quarantine-") }
        assertTrue("set-aside copy must exist", setAside.isNotEmpty())
        assertTrue(setAside.sumOf { it.length() } > 0)
    }

    @Test
    fun explicitResetStartsEmptyAndWritable() {
        assumeTrue("before API 31 a missing key may be a passing error", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .deleteEntry(AccountsKeyManager.KEY_ALIAS)
        val reopened = SipAccountRepository(context)
        assertTrue(reopened.isStoreUnreadable)
        assertTrue(reopened.startFresh())
        assertFalse(reopened.isStoreUnreadable)
        assertTrue(reopened.getAccounts().isEmpty())
        assertTrue(reopened.saveAccount(synthetic("2001")))
        assertEquals(listOf("2001"), SipAccountRepository(context).getAccounts().map { it.id })
    }

    /** SQLite opens an empty file as a new database without any error. */
    @Test
    fun anEmptiedFileIsReportedAsALoss() {
        assertTrue(SipAccountRepository(context).saveAccount(synthetic("1001")))
        accountsDir().listFiles()!!.filter { it != databaseFile() }.forEach { it.delete() }
        databaseFile().writeBytes(ByteArray(0))

        val repo = SipAccountRepository(context)

        assertEquals(LineStoreState.LOST, repo.storeState.value)
        assertFalse(repo.retry())
        assertTrue(repo.startFresh())
        assertTrue(repo.saveAccount(synthetic("new")))
    }

    @Test
    fun damageInsideTheFileIsReportedAndOffersAFreshStart() {
        val store = SipAccountsStore.open(context)
        repeat(80) { assertTrue(store.saveAccount(synthetic("line-$it"))) }
        store.close()
        RandomAccessFile(databaseFile(), "rw").use { file ->
            val from = file.length() / 2 / 4096 * 4096
            file.seek(from)
            file.write(ByteArray((file.length() - from).toInt()) { 0x42 })
        }
        val damagedBytes = databaseFile().readBytes()

        val repo = SipAccountRepository(context)

        assertEquals(LineStoreState.LOST, repo.storeState.value)
        // Refused write must not overwrite or "repair" the damaged store in place.
        assertFalse(repo.saveAccount(synthetic("new")))
        val setAside = accountsDir().listFiles()!!
            .filter { it.name.contains(".quarantine-") && !it.name.endsWith("-wal") && !it.name.endsWith("-shm") }
        assertTrue("damaged db must be set aside, not deleted", setAside.isNotEmpty())
        assertTrue("set-aside copy must stay byte-identical after refused save",
            setAside.any { it.readBytes().contentEquals(damagedBytes) })

        assertTrue(repo.startFresh())
        assertTrue(repo.saveAccount(synthetic("new")))
        assertEquals(listOf("new"), SipAccountRepository(context).getAccounts().map { it.id })
        assertTrue(accountsDir().listFiles()!!.any { it.name.contains(".quarantine-") && it.length() > 0 })
    }

    private val keyPrefs get() = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)

    /** The Keystore then answers null for the key, as for a passing error or a lost key. */
    private fun hideKey() = keyPrefs.edit().putString(AccountsKeyManager.PREF_KEY_ALIAS, "synthetic_missing_alias").commit()

    private fun pretendPhoneRestart() {
        val first = keyPrefs.getInt(AccountsKeyManager.PREF_KEY_MISSING, -1)
        assertTrue("the first failure is recorded", first > 0)
        keyPrefs.edit().putInt(AccountsKeyManager.PREF_KEY_MISSING, first - 1).commit()
    }

    @Test
    fun aPassingKeystoreErrorIsRepairedByRetryAndNothingIsReset() {
        assumeTrue("from API 31 a null key is certain", Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        assertTrue(SipAccountRepository(context).saveAccount(synthetic("1001")))
        hideKey()
        val repo = SipAccountRepository(context)
        assertEquals(LineStoreState.UNAVAILABLE, repo.storeState.value)
        assertFalse(repo.retry())
        assertFalse("no fresh start before a restart", repo.startFresh())
        pretendPhoneRestart()
        assertFalse(repo.retry())
        assertEquals(LineStoreState.LOST, repo.storeState.value)

        keyPrefs.edit().remove(AccountsKeyManager.PREF_KEY_ALIAS).commit()
        assertTrue(repo.startFresh())

        assertEquals(LineStoreState.OK, repo.storeState.value)
        assertEquals("the key came back, so the line stays", listOf("1001"), repo.accounts.value.map { it.id })
        assertEquals("the first failure is forgotten", -1, keyPrefs.getInt(AccountsKeyManager.PREF_KEY_MISSING, -1))
    }

    @Test
    fun aLostKeyStartsFreshAndTheOldLinesCanStillBeOpened() {
        assertTrue(SipAccountRepository(context).saveAccount(synthetic("1001")))
        hideKey()
        val repo = SipAccountRepository(context)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            pretendPhoneRestart()
            assertFalse(repo.retry())
        }
        assertEquals(LineStoreState.LOST, repo.storeState.value)

        assertTrue(repo.startFresh())

        assertTrue(repo.accounts.value.isEmpty())
        assertTrue(repo.saveAccount(synthetic("2001")))
        assertEquals(listOf("2001"), SipAccountRepository(context).getAccounts().map { it.id })
        val database = accountsDir().listFiles()!!
            .single { it.name.contains(".quarantine-") && !it.name.endsWith("-wal") && !it.name.endsWith("-shm") }
        val blob = keyPrefs.all.entries.single { it.key.startsWith(AccountsKeyManager.PREF_KEPT_KEY) }.value as String
        assertTrue(keyPrefs.getString(AccountsKeyManager.PREF_KEY_ALIAS, null)!!.startsWith(AccountsKeyManager.KEY_ALIAS + "_"))

        // The old key comes back: the kept file opens with the kept wrapped key and the first alias.
        listOf("", "-wal", "-shm").forEach {
            File(databaseFile().path + it).delete()
            File(database.path + it).renameTo(File(databaseFile().path + it))
        }
        keyPrefs.edit().putString(AccountsKeyManager.PREF_WRAPPED_KEY, blob).remove(AccountsKeyManager.PREF_KEY_ALIAS).commit()
        assertEquals("synthetic-password-1001", SipAccountRepository(context).getAccount("1001")?.password)
    }

    @Test
    fun deleteCascadesToRelayTokenAndDid() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        repo.setMessageRelay("1001", MessageRelayConfig("https://relay.example.invalid", "fixture-relay-token"))
        repo.setVoipMsToken("1001", "fixture-voipms-token")
        repo.setVoipMsDid("1001", "5551234567")
        assertEquals("fixture-relay-token", repo.getMessageRelays()["1001"]!!.token)
        assertTrue(repo.deleteAccount("1001"))
        val reopened = SipAccountRepository(context)
        assertTrue(reopened.getAccounts().isEmpty())
        assertNull(reopened.getMessageRelays()["1001"])
        assertNull(reopened.getVoipMsTokens()["1001"])
        assertNull(reopened.getVoipMsDids()["1001"])
    }

    @Test
    fun mailboxAddressesSurviveBackupAndRestore() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertTrue(repo.setNtfyTopicUrl("1001", " https://ntfy.example/synthetic "))
        val backup = repo.exportSnapshot(includeCredentials = true)
        assertFalse(repo.exportSnapshot(includeCredentials = false).toString().contains("ntfy.example"))
        assertTrue(repo.setNtfyTopicUrl("1001", null))
        assertTrue(repo.setNtfyTopicUrl("1002", "https://ntfy.example/not-in-the-backup"))
        assertTrue(repo.restoreSnapshot(backup))
        val restored = mapOf("1001" to "https://ntfy.example/synthetic")
        assertEquals(restored, repo.getNtfyTopicUrls())
        assertEquals(restored, SipAccountRepository(context).getNtfyTopicUrls())

        // A backup without credentials leaves the stored addresses alone.
        assertTrue(repo.restoreSnapshot(repo.exportSnapshot(includeCredentials = false)))
        assertEquals(restored, repo.getNtfyTopicUrls())

        val undo = repo.checkpoint()
        assertTrue(repo.setNtfyTopicUrl("1001", null))
        undo()
        assertEquals(restored, repo.getNtfyTopicUrls())
        assertFalse(databaseFile().readBytes().toString(Charsets.ISO_8859_1).contains("ntfy.example"))
    }

    @Test
    fun deletingALineDeletesOnlyItsMailboxAddress() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertTrue(repo.saveAccount(synthetic("1002")))
        assertTrue(repo.setNtfyTopicUrl("1001", "https://ntfy.example/one"))
        assertTrue(repo.setNtfyTopicUrl("1002", "https://ntfy.example/two"))
        assertTrue(repo.deleteAccount("1001"))
        assertNull(repo.getNtfyTopicUrl("1001"))
        assertEquals(mapOf("1002" to "https://ntfy.example/two"), SipAccountRepository(context).getNtfyTopicUrls())
    }

    @Test
    fun accountAdjacentSecretsRoundTripAndAreNeverPlaintextOnDisk() {
        val repo = SipAccountRepository(context)
        assertTrue(repo.saveAccount(synthetic("1001")))
        repo.setTailscaleAuthKey("fixture-ts-auth-key")
        repo.setNtfyAuthToken("fixture-ntfy-token")
        repo.setMessageRelay("1001", MessageRelayConfig("https://relay.example.invalid", "fixture-relay-token"))
        repo.setVoipMsToken("1001", "fixture-voipms-token")
        repo.setVoipMsDid("1001", "5551234567")
        val keys = repo.getOrCreateWebPushKeys()

        val reopened = SipAccountRepository(context)
        assertEquals("fixture-ts-auth-key", reopened.getTailscaleAuthKey())
        assertEquals("fixture-ntfy-token", reopened.getNtfyAuthToken())
        assertEquals("fixture-relay-token", reopened.getMessageRelays()["1001"]!!.token)
        assertEquals("fixture-voipms-token", reopened.getVoipMsTokens()["1001"])
        assertEquals("5551234567", reopened.getVoipMsDid("1001"))
        val rereadKeys = reopened.getOrCreateWebPushKeys()
        assertEquals(keys.privateKeyPkcs8.toList(), rereadKeys.privateKeyPkcs8.toList())

        val file = databaseFile()
        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        for (secret in listOf(
            "fixture-ts-auth-key", "fixture-ntfy-token", "fixture-relay-token",
            "fixture-voipms-token", "synthetic-password-1001",
            "synthetic-socks-pass-1001", "synthetic-turn-pass-1001",
        )) {
            assertFalse("plaintext '$secret' at rest", bytes.contains(secret))
        }
    }

    // Row-level quarantine (a stored enum text no longer known) is covered by
    // the host-JVM SipAccountRowTest mapping test; driving it here would need
    // Room types on the app test classpath, which :eventlog deliberately does
    // not expose. The DAO-level instrumented case is OWED with the rest.
}
