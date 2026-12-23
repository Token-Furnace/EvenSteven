package org.evensteven.phone.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.eventlog.accounts.AccountsKeyManager
import org.evensteven.phone.eventlog.accounts.SipAccountsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Update from a release that kept lines in `evensteven_sip_accounts`
 * preferences: the old data is written here in that release's format, then the
 * new repository is opened over it. Synthetic values only.
 */
@RunWith(AndroidJUnit4::class)
class SipAccountUpgradeTest {
    private val context: Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val oldPrefs
        get() = context.getSharedPreferences(LegacySipAccountImport.PREFS_NAME, Context.MODE_PRIVATE)

    @Before
    fun setUp() = wipe()

    @After
    fun tearDown() = wipe()

    private fun wipe() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.deleteEntry(AccountsKeyManager.KEY_ALIAS)
        keyStore.deleteEntry(LegacySipAccountImport.KEY_ALIAS)
        context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        oldPrefs.edit().clear().commit()
        File(context.noBackupFilesDir, "accounts").listFiles()?.forEach { it.delete() }
    }

    private fun oldKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                LegacySipAccountImport.KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun writeOldStore(passwordOfA: String = "synthetic-a", extraLine: String = "") {
        val existing = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .getKey(LegacySipAccountImport.KEY_ALIAS, null) as SecretKey?
        val key = existing ?: oldKey()
        fun seal(text: String): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val bytes = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(text.toByteArray())
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
        val accounts = """[{"id":"a","username":"1001","password":"$passwordOfA","domain":"pbx.example.invalid"},
            {"id":"b","username":"1002","password":"synthetic-b","domain":"pbx.example.invalid","transport":"SOMETHING_NEW"}$extraLine]"""
        oldPrefs.edit()
            .putString("accounts_enc", seal(accounts))
            .putString("message_relays_enc", seal("""{"a":{"url":"https://relay.example.invalid","token":"relay-t","cert":""}}"""))
            .putString("voipms_3cx_tokens_enc", seal("""{"a":"voip-t"}"""))
            .putString("voipms_3cx_dids_enc", seal("""{"a":"5555550100"}"""))
            .putString("ts_auth_key_enc", seal("ts-key"))
            .putString("ntfy_auth_token_enc", seal("ntfy-t"))
            .commit()
    }

    @Test
    fun updateKeepsLinesAndTokens() {
        writeOldStore()
        val before = oldPrefs.all.toMap()

        val repo = SipAccountRepository(context)

        assertFalse(repo.isStoreUnreadable)
        assertEquals(listOf("a", "b"), repo.getAccounts().map { it.id })
        assertEquals("synthetic-a", repo.getAccount("a")?.password)
        assertTrue(repo.getAccount("b")!!.requiresPolicyReview)
        assertFalse(repo.getAccount("b")!!.enabled)
        assertEquals("relay-t", repo.getMessageRelays()["a"]?.token)
        assertEquals("voip-t", repo.getVoipMsTokens()["a"])
        assertEquals("5555550100", repo.getVoipMsDid("a"))
        assertEquals("ts-key", repo.getTailscaleAuthKey())
        assertEquals("ntfy-t", repo.getNtfyAuthToken())
        assertEquals(before, oldPrefs.all.toMap())
    }

    @Test
    fun deletedLineStaysDeletedAtTheNextStart() {
        writeOldStore()
        assertTrue(SipAccountRepository(context).deleteAccount("a"))

        assertEquals(listOf("b"), SipAccountRepository(context).getAccounts().map { it.id })
    }

    /** Early test builds of #920 wrote the marker "1" and no list of imported items. */
    @Test
    fun aMarkerOfAnEarlyTestBuildDoesNotUndoLaterEdits() {
        writeOldStore()
        SipAccountRepository(context).setTailscaleAuthKey("edited")
        SipAccountsStore.open(context).run {
            assertTrue(setValue("legacy_import_done", "1"))
            assertTrue(setValue("legacy_import_items", null))
            close()
        }

        assertEquals("edited", SipAccountRepository(context).getTailscaleAuthKey())
    }

    @Test
    fun unreadableLinesRefuseWritesAndImportLater() {
        writeOldStore()
        val good = oldPrefs.getString("accounts_enc", null)
        oldPrefs.edit().putString("accounts_enc", "AAAA").commit()

        val failed = SipAccountRepository(context)

        assertTrue(failed.isStoreUnreadable)
        oldPrefs.edit().putString("accounts_enc", good).commit()
        assertEquals(listOf("a", "b"), SipAccountRepository(context).getAccounts().map { it.id })
    }

    @Test
    fun oneDeadSecretDoesNotHideTheLines() {
        writeOldStore()
        val dead = Base64.encodeToString(byteArrayOf(12) + ByteArray(40), Base64.NO_WRAP)
        oldPrefs.edit().putString("ts_auth_key_enc", dead).commit()

        val repo = SipAccountRepository(context)

        assertFalse(repo.isStoreUnreadable)
        assertEquals(listOf("a", "b"), repo.getAccounts().map { it.id })
        assertEquals("", repo.getTailscaleAuthKey())
        assertEquals("ntfy-t", repo.getNtfyAuthToken())
    }

    @Test
    fun changesMadeInTheOldVersionAfterARollbackComeAlong() {
        writeOldStore()
        SipAccountRepository(context).run {
            assertTrue(deleteAccount("b"))
            setNtfyAuthToken("newer-ntfy")
        }
        writeOldStore(
            passwordOfA = "synthetic-changed",
            extraLine = """,{"id":"c","username":"1003","password":"synthetic-c","domain":"pbx.example.invalid"}""",
        )

        repeat(2) {
            val repo = SipAccountRepository(context)
            assertEquals(setOf("a", "c"), repo.getAccounts().map { it.id }.toSet())
            assertEquals("synthetic-changed", repo.getAccount("a")?.password)
            assertEquals("newer-ntfy", repo.getNtfyAuthToken())
        }
    }

    @Test
    fun aLostKeyWithoutLinesDoesNotLockTheStore() {
        assumeTrue("before API 31 a missing key may be a passing error", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        writeOldStore()
        oldPrefs.edit().remove("accounts_enc").commit()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(LegacySipAccountImport.KEY_ALIAS)

        assertFalse(SipAccountRepository(context).isStoreUnreadable)
    }

    @Test
    fun aLostOldKeyOffersAFreshStartOnlyAfterARestartAndKeepsTheOldData() {
        writeOldStore()
        val before = oldPrefs.all.toMap()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(LegacySipAccountImport.KEY_ALIAS)
        val repo = SipAccountRepository(context)
        assertEquals(LineStoreState.UNAVAILABLE, repo.storeState.value)
        assertFalse(repo.startFresh())

        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        val first = keyPrefs.getInt(SipAccountRepository.PREF_OLD_KEY_MISSING, -1)
        assertTrue("the first failure is recorded", first > 0)
        keyPrefs.edit().putInt(SipAccountRepository.PREF_OLD_KEY_MISSING, first - 1).commit()
        assertFalse(repo.retry())
        assertEquals(LineStoreState.LOST, repo.storeState.value)
        assertTrue(repo.startFresh())

        assertEquals(LineStoreState.OK, repo.storeState.value)
        assertTrue(repo.getAccounts().isEmpty())
        assertFalse(SipAccountRepository(context).isStoreUnreadable)
        assertEquals(before, oldPrefs.all.toMap())
    }

    @Test
    fun anOldKeyReplacedByTheOldAppAlsoOffersAFreshStartAfterARestart() {
        writeOldStore()
        val before = oldPrefs.all.toMap()
        // What the old app did after a key loss: a new key under the same alias.
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(LegacySipAccountImport.KEY_ALIAS)
        oldKey()
        val repo = SipAccountRepository(context)
        assertEquals(LineStoreState.UNAVAILABLE, repo.storeState.value)
        assertFalse(repo.startFresh())

        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        val first = keyPrefs.getInt(SipAccountRepository.PREF_OLD_KEY_MISSING, -1)
        assertTrue("the first failure is recorded", first > 0)
        keyPrefs.edit().putInt(SipAccountRepository.PREF_OLD_KEY_MISSING, first - 1).commit()
        assertFalse(repo.retry())
        assertEquals(LineStoreState.LOST, repo.storeState.value)
        assertTrue(repo.startFresh())

        assertTrue(repo.getAccounts().isEmpty())
        assertFalse(SipAccountRepository(context).isStoreUnreadable)
        assertEquals(before, oldPrefs.all.toMap())
    }

    @Test
    fun aLostKeyWithOnlyAnotherSecretKeepsItsRestartMark() {
        assumeTrue("from API 31 a null key is certain", Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        writeOldStore()
        oldPrefs.edit().remove("accounts_enc").commit()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(LegacySipAccountImport.KEY_ALIAS)
        assertEquals(LineStoreState.UNAVAILABLE, SipAccountRepository(context).storeState.value)
        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        val first = keyPrefs.getInt(SipAccountRepository.PREF_OLD_KEY_MISSING, -1)
        keyPrefs.edit().putInt(SipAccountRepository.PREF_OLD_KEY_MISSING, first - 1).commit()

        assertEquals(LineStoreState.LOST, SipAccountRepository(context).storeState.value)
    }

    @Test
    fun setAsideLinesComeBackWhenTheKeyWorksAgain() {
        writeOldStore()
        assertEquals("synthetic-a", SipAccountRepository(context).getAccount("a")?.password)
        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        val blob = keyPrefs.getString(AccountsKeyManager.PREF_WRAPPED_KEY, null)
        keyPrefs.edit().putString(AccountsKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()
        val repo = SipAccountRepository(context)
        assertEquals(LineStoreState.LOST, repo.storeState.value)
        assertFalse(repo.retry())

        keyPrefs.edit().putString(AccountsKeyManager.PREF_WRAPPED_KEY, blob).commit()

        assertTrue(repo.startFresh())
        assertEquals("nothing was given up", "synthetic-a", repo.getAccount("a")?.password)
    }

    /** #1003: the preferences of the older version and their key are still there, but stay out. */
    @Test
    fun startFreshStaysEmptyAndLeavesTheOldPreferencesAlone() {
        writeOldStore()
        val before = oldPrefs.all.toMap()
        assertEquals(2, SipAccountRepository(context).getAccounts().size)
        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        keyPrefs.edit().putString(AccountsKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()
        val repo = SipAccountRepository(context)

        assertTrue(repo.startFresh())

        repeat(2) {
            val next = if (it == 0) repo else SipAccountRepository(context)
            assertEquals(LineStoreState.OK, next.storeState.value)
            assertTrue(next.getAccounts().isEmpty())
            assertTrue(next.getMessageRelays().isEmpty())
            assertTrue(next.getVoipMsTokens().isEmpty())
            assertEquals("", next.getTailscaleAuthKey())
        }
        assertEquals(before, oldPrefs.all.toMap())
        assertTrue(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(LegacySipAccountImport.KEY_ALIAS))

        // Only what an older version changes after a rollback comes along.
        writeOldStore(extraLine = """,{"id":"c","username":"1003","password":"synthetic-c","domain":"pbx.example.invalid"}""")
        assertEquals(listOf("c"), SipAccountRepository(context).getAccounts().map { it.id })
    }

    /** The process dies between the switch to a new key and the first open of the new store. */
    @Test
    fun startFreshKilledBeforeTheNewStoreOpensStaysEmpty() {
        writeOldStore()
        SipAccountRepository(context)
        val keyPrefs = context.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        keyPrefs.edit().putString(AccountsKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()

        assertTrue(SipAccountsStore.open(context).startFresh(LegacySipAccountImport.fingerprint(context)))

        assertTrue(SipAccountRepository(context).getAccounts().isEmpty())
    }

    @Test
    fun twoLinesWithOneIdKeepTheFirst() {
        writeOldStore(extraLine = """,{"id":"a","username":"9","password":"synthetic-x","domain":"pbx.example.invalid"}""")

        assertEquals("synthetic-a", SipAccountRepository(context).getAccount("a")?.password)
    }
}
