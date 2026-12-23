package org.evensteven.phone.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.SipAccount
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Issue #591 instrumented regression: one bad row must never drop the
 * good saved lines, a whole-store failure must refuse writes with the
 * blob byte-identical, and the healthy path must stay identical.
 *
 * Synthetic accounts only (`*.example.invalid`, synthetic passwords).
 * Runs against the test app's own prefs/Keystore alias and clears both
 * in [setUp]/[tearDown]; it never touches a real line.
 *
 * The refusal Toast itself is shown by MainActivity when a repository
 * write returns false; driving the full settings editor UI from here
 * would be fragile (see SemanticsRegressionTest's note on hosting
 * MainActivity), so these tests pin the repository contract that the
 * Toast hangs off (false return + the localized message resource) and
 * the blob-untouched guarantee.
 */
@RunWith(AndroidJUnit4::class)
class SipAccountRepositoryStoreSafetyTest {

    // Mirrors SipAccountRepository's private on-disk names (stable keys).
    private val prefsName = "evensteven_sip_accounts"
    private val accountsKey = "accounts_enc"
    private val quarantineKey = "accounts_quarantine_enc"
    private val keyAlias = "evensteven_sip_key_v1"

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        prefs().edit().clear().commit()
        deleteKeyAlias()
    }

    @After
    fun tearDown() {
        prefs().edit().clear().commit()
        deleteKeyAlias()
    }

    private fun prefs() = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private fun deleteKeyAlias() {
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(keyAlias)
        }
    }

    private fun repositoryKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptPlain(plainText: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, repositoryKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptPlain(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = combined[0].toInt() and 0xFF
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, repositoryKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
    }

    private fun storedAccountsBlob(): String? = prefs().getString(accountsKey, null)

    private fun putAccountsPlainJson(json: String) {
        assertTrue(
            prefs().edit().putString(accountsKey, encryptPlain(json)).commit()
        )
    }

    private fun synthetic(id: String) = SipAccount(
        id = id,
        displayName = "Synthetic $id",
        username = "user-$id",
        password = "synthetic-$id",
        domain = "pbx.example.invalid"
    )

    /** Seeds 1001/1002/1003 through the real repository and returns it. */
    private fun seedThree(): SipAccountRepository {
        val repo = SipAccountRepository(context)
        assertFalse(repo.isStoreUnreadable)
        assertTrue(repo.saveAccount(synthetic("1001")))
        assertTrue(repo.saveAccount(synthetic("1002")))
        assertTrue(repo.saveAccount(synthetic("1003")))
        assertEquals(listOf("1001", "1002", "1003"), repo.getAccounts().map { it.id })
        assertNotNull(storedAccountsBlob())
        return repo
    }

    private fun seededRowsPlain(): JSONArray =
        JSONArray(decryptPlain(requireNotNull(storedAccountsBlob())))

    @Test
    fun malformedRowGoodRowsSurviveAnySaveAndBadRawIsKept() {
        seedThree()
        val rows = seededRowsPlain()
        val bad = JSONObject()
            .put("id", "1002-malformed")
            .put("username", "user-1002")
            .put("domain", "pbx.example.invalid")
            .put("quarantineMarker", "BAD_ROW_SENTINEL_591")
        // No "password": readAccount fails on this row (the #591 repro).
        putAccountsPlainJson(JSONArray().put(rows.getJSONObject(0)).put(bad).put(rows.getJSONObject(2)).toString())

        val repo = SipAccountRepository(context)
        assertFalse("store with one bad row is readable", repo.isStoreUnreadable)
        assertEquals(listOf("1001", "1003"), repo.getAccounts().map { it.id })
        assertEquals(1, repo.quarantinedRowTexts.size)
        assertTrue(repo.quarantinedRowTexts.single().contains("BAD_ROW_SENTINEL_591"))

        // The exact wipe sequence from #591: toggle/save after the bad load.
        assertTrue(repo.saveAccount(repo.getAccount("1001")!!.copy(enabled = false)))
        assertTrue(repo.saveAccount(synthetic("1004")))

        val reopened = SipAccountRepository(context)
        assertFalse(reopened.isStoreUnreadable)
        assertEquals(listOf("1001", "1003", "1004"), reopened.getAccounts().map { it.id })
        assertFalse(reopened.getAccount("1001")!!.enabled)
        assertTrue(
            "bad raw text must survive the saves",
            reopened.quarantinedRowTexts.any { it.contains("BAD_ROW_SENTINEL_591") }
        )

        // Main blob holds only the good rows; the bad raw text is in the
        // separate encrypted quarantine blob.
        val mainRows = seededRowsPlain()
        assertEquals(3, mainRows.length())
        assertEquals(
            setOf("1001", "1003", "1004"),
            (0 until mainRows.length()).map { mainRows.getJSONObject(it).getString("id") }.toSet()
        )
        val quarantineBlob = prefs().getString(quarantineKey, null)
        assertNotNull("quarantine blob must be persisted", quarantineBlob)
        val quarantined = JSONArray(decryptPlain(requireNotNull(quarantineBlob)))
        assertTrue(
            (0 until quarantined.length()).any {
                quarantined.getString(it).contains("BAD_ROW_SENTINEL_591")
            }
        )
    }

    @Test
    fun nonObjectElementsAreQuarantinedAndGoodRowsSurvive() {
        seedThree()
        val rows = seededRowsPlain()
        putAccountsPlainJson(
            JSONArray().put(rows.getJSONObject(0)).put("junk-sentinel-591").put(42)
                .put(rows.getJSONObject(2)).toString()
        )

        val repo = SipAccountRepository(context)
        assertFalse(repo.isStoreUnreadable)
        assertEquals(listOf("1001", "1003"), repo.getAccounts().map { it.id })
        assertEquals(listOf("junk-sentinel-591", "42"), repo.quarantinedRowTexts)

        assertTrue(repo.saveAccount(repo.getAccount("1003")!!.copy(displayName = "Renamed")))
        val reopened = SipAccountRepository(context)
        assertEquals(listOf("1001", "1003"), reopened.getAccounts().map { it.id })
        assertEquals(listOf("junk-sentinel-591", "42"), reopened.quarantinedRowTexts)
    }

    @Test
    fun truncatedPlaintextRefusesWritesAndLeavesBlobByteIdentical() {
        seedThree()
        val plain = decryptPlain(requireNotNull(storedAccountsBlob()))
        putAccountsPlainJson(plain.dropLast(10))
        val blobBefore = storedAccountsBlob()

        val repo = SipAccountRepository(context)
        assertTrue(repo.isStoreUnreadable)
        assertFalse(repo.saveAccount(synthetic("1004")))
        assertFalse(repo.saveAccount(repo.getAccounts().firstOrNull()?.copy(enabled = false) ?: synthetic("1001")))
        assertFalse(repo.deleteAccount("1001"))
        assertEquals("blob must be byte-identical after refused writes", blobBefore, storedAccountsBlob())
        // The visible message MainActivity shows on a refused write.
        assertTrue(context.getString(R.string.sip_account_store_unreadable).isNotBlank())
    }

    @Test
    fun truncatedBlobRefusesWritesAndLeavesBlobByteIdentical() {
        seedThree()
        val truncated = requireNotNull(storedAccountsBlob()).dropLast(8)
        assertTrue(prefs().edit().putString(accountsKey, truncated).commit())
        val blobBefore = storedAccountsBlob()

        val repo = SipAccountRepository(context)
        assertTrue(repo.isStoreUnreadable)
        assertFalse(repo.saveAccount(synthetic("1004")))
        assertFalse(repo.deleteAccount("1001"))
        assertEquals(blobBefore, storedAccountsBlob())
    }

    @Test
    fun keystoreAliasRemovalRefusesWritesAndLeavesBlobByteIdentical() {
        seedThree()
        deleteKeyAlias()
        val blobBefore = storedAccountsBlob()
        assertNotNull(blobBefore)

        val repo = SipAccountRepository(context)
        assertTrue("alias loss must mark the store unreadable", repo.isStoreUnreadable)
        assertFalse(repo.saveAccount(synthetic("1004")))
        assertFalse(repo.deleteAccount("1001"))
        assertEquals("blob must be byte-identical after refused writes", blobBefore, storedAccountsBlob())
    }

    @Test
    fun controlNormalToggleAndSaveKeepAllRows() {
        val repo = seedThree()
        assertTrue(repo.saveAccount(repo.getAccount("1002")!!.copy(enabled = false)))

        val reopened = SipAccountRepository(context)
        assertFalse(reopened.isStoreUnreadable)
        assertEquals(listOf("1001", "1002", "1003"), reopened.getAccounts().map { it.id })
        assertFalse(reopened.getAccount("1002")!!.enabled)
        assertTrue(reopened.getAccount("1001")!!.enabled)
        assertTrue(reopened.quarantinedRowTexts.isEmpty())
        assertEquals(null, prefs().getString(quarantineKey, null))
    }

    @Test
    fun mailboxAddressesSurviveBackupAndRestore() {
        val repo = seedThree()
        assertTrue(repo.setNtfyTopicUrl("1001", "https://ntfy.example/synthetic"))
        val backup = repo.exportSnapshot(includeCredentials = true)
        assertFalse(repo.exportSnapshot(includeCredentials = false).toString().contains("ntfy.example"))
        assertTrue(repo.setNtfyTopicUrl("1001", null))
        assertTrue(repo.restoreSnapshot(backup))
        assertEquals("https://ntfy.example/synthetic", repo.getNtfyTopicUrls()["1001"])
        assertEquals("https://ntfy.example/synthetic", SipAccountRepository(context).getNtfyTopicUrls()["1001"])
    }
}
