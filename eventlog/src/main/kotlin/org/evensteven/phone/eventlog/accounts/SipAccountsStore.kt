package org.evensteven.phone.eventlog.accounts

import android.content.Context
import android.util.Log
import org.evensteven.phone.model.SipAccount
import java.util.concurrent.Callable

/**
 * Encrypted SIP-accounts store (#851 step 3, store C), backed by
 * [SipAccountsDatabase] (Room + SQLCipher) and [AccountsKeyManager].
 *
 * Safety contract, preserved from the legacy `SipAccountRepository`:
 * - **Atomic publish**: every multi-row write runs in one Room transaction;
 *   a failure rolls back and the old rows stay. Callers see `false` and a
 *   constant-token log line, never an exception.
 * - **Unreadable store refuses writes**: when the key material is unusable
 *   ([State.QUARANTINED]) reads are empty and every write is refused; the
 *   database files were set aside, never deleted. Only an explicit
 *   [resetQuarantined] replaces the key.
 * - **One bad line never drops the good ones**: a row that cannot be mapped
 *   is moved to the `quarantined_rows` table (id + value-free reason) and the
 *   other lines load normally.
 * - **Never log secrets**: only constant tokens, no ids, names, hosts,
 *   passwords or tokens.
 */
class SipAccountsStore private constructor(
    private val context: Context,
    private val keyManager: AccountsKeyManager?,
    private var database: SipAccountsDatabase?,
    initialState: State,
) {
    /** Lifecycle of the encrypted store. */
    enum class State { OK, QUARANTINED, UNAVAILABLE }

    @Volatile
    var state: State = initialState
        private set

    /** True when the stored lines cannot be read or written. */
    val isQuarantined: Boolean get() = state != State.OK

    private val dao: SipAccountsDao? get() = database?.accountsDao()

    /** Lines in insertion order; empty while quarantined. */
    fun getAccounts(): List<SipAccount> {
        val db = database ?: return emptyList()
        val dao = db.accountsDao()
        return try {
            val accounts = mutableListOf<SipAccount>()
            for (row in dao.accounts()) {
                try {
                    accounts += row.toAccount()
                } catch (e: Exception) {
                    quarantineRow(db, row.id, e.javaClass.simpleName)
                }
            }
            accounts
        } catch (e: Exception) {
            // A read failure cannot wipe anything: writes are per-row upserts,
            // never a whole-store rewrite.
            Log.w(TAG, "sip_accounts_read_failed")
            emptyList()
        }
    }

    fun getAccount(id: String): SipAccount? = getAccounts().firstOrNull { it.id == id }

    /**
     * Upserts one line. Returns false when refused (quarantined store or a
     * failed transaction); a `requiresPolicyReview` line is deliberately a
     * no-op that reports success, matching the legacy repository.
     */
    fun saveAccount(account: SipAccount): Boolean {
        if (account.requiresPolicyReview) return true
        val db = database ?: return refuseWrite()
        return try {
            db.runInTransaction(Callable {
                db.accountsDao().upsertAccount(account.toRow())
                Unit
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_account_save_failed")
            false
        }
    }

    /** Deletes the line and its relay/token/DID rows in one transaction. */
    fun deleteAccount(accountId: String): Boolean {
        val db = database ?: return refuseWrite()
        return try {
            db.runInTransaction(Callable {
                val dao = db.accountsDao()
                dao.deleteAccount(accountId)
                dao.deleteRelay(accountId)
                dao.deleteVoipMsToken(accountId)
                dao.deleteVoipMsDid(accountId)
                Unit
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_account_delete_failed")
            false
        }
    }

    // ---- single values (account-adjacent secrets) ----------------------

    fun getValue(key: String): String? = try {
        dao?.kv(key)
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_value_read_failed")
        null
    }

    /** Null removes [key]. False when refused. */
    fun setValue(key: String, value: String?): Boolean {
        val db = database ?: return refuseWrite()
        return try {
            db.runInTransaction(Callable {
                val dao = db.accountsDao()
                if (value == null) dao.deleteKv(key) else dao.putKv(AccountKvRow(key, value))
                Unit
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_account_value_write_failed")
            false
        }
    }

    // ---- per-line secrets ---------------------------------------------

    fun getMessageRelays(): Map<String, MessageRelayRecord> = try {
        dao?.relays()?.associate {
            it.accountId to MessageRelayRecord(it.url, it.token, it.certSha256)
        }.orEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_relays_read_failed")
        emptyMap()
    }

    fun setMessageRelay(accountId: String, relay: MessageRelayRecord?): Boolean =
        writePerAccount("relay") { dao ->
            if (relay == null) dao.deleteRelay(accountId)
            else dao.upsertRelay(MessageRelayRow(accountId, relay.url, relay.token, relay.certSha256))
        }

    fun getVoipMsTokens(): Map<String, String> = try {
        dao?.voipMsTokens()?.associate { it.accountId to it.token }.orEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_voipms_tokens_read_failed")
        emptyMap()
    }

    fun setVoipMsToken(accountId: String, token: String?): Boolean =
        writePerAccount("voipms_token") { dao ->
            if (token == null) dao.deleteVoipMsToken(accountId)
            else dao.upsertVoipMsToken(VoipMsTokenRow(accountId, token))
        }

    fun getVoipMsDids(): Map<String, String> = try {
        dao?.voipMsDids()?.associate { it.accountId to it.did }.orEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_voipms_dids_read_failed")
        emptyMap()
    }

    fun setVoipMsDid(accountId: String, did: String?): Boolean =
        writePerAccount("voipms_did") { dao ->
            if (did == null) dao.deleteVoipMsDid(accountId)
            else dao.upsertVoipMsDid(VoipMsDidRow(accountId, did))
        }

    private fun writePerAccount(what: String, write: (SipAccountsDao) -> Unit): Boolean {
        val db = database ?: return refuseWrite()
        return try {
            db.runInTransaction(Callable {
                write(db.accountsDao())
                Unit
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_account_${what}_write_failed")
            false
        }
    }

    // ---- upgrade -------------------------------------------------------

    /**
     * Copies the old store into this one, once, in one transaction. Everything is
     * read back before the done marker is written; rows already here are kept.
     * If [read] or any write fails, nothing is kept and the store refuses writes
     * for this process, so the next launch tries again over an untouched old file.
     */
    fun importOnce(read: () -> LegacyAccounts?) {
        val db = database ?: return
        try {
            val dao = db.accountsDao()
            if (dao.kv(KEY_IMPORTED) != null) return
            val old = read()
            db.runInTransaction(Callable {
                if (old != null) copy(dao, old)
                dao.putKv(AccountKvRow(KEY_IMPORTED, "1"))
                Unit
            })
        } catch (e: Exception) {
            Log.w(TAG, "sip_accounts_import_failed (${e.javaClass.simpleName}); writes refused")
            close()
            state = State.UNAVAILABLE
        }
    }

    private fun copy(dao: SipAccountsDao, old: LegacyAccounts) {
        val present = dao.accounts().map { it.id }.toSet()
        val rows = old.accounts.filterNot { it.id in present }.map { it.toImportRow() }
        rows.forEach(dao::upsertAccount)
        val relays = dao.relays().map { it.accountId }.toSet()
        old.relays.filterKeys { it !in relays }.forEach { (id, r) ->
            dao.upsertRelay(MessageRelayRow(id, r.url, r.token, r.certSha256))
        }
        val tokens = dao.voipMsTokens().map { it.accountId }.toSet()
        old.voipMsTokens.filterKeys { it !in tokens }.forEach { (id, t) -> dao.upsertVoipMsToken(VoipMsTokenRow(id, t)) }
        val dids = dao.voipMsDids().map { it.accountId }.toSet()
        old.voipMsDids.filterKeys { it !in dids }.forEach { (id, d) -> dao.upsertVoipMsDid(VoipMsDidRow(id, d)) }
        old.values.forEach { (key, value) -> if (dao.kv(key) == null) dao.putKv(AccountKvRow(key, value)) }
        repeat(old.unreadableRows) { dao.putQuarantined(QuarantinedRow("old-$it", "unreadable_before_update")) }
        val stored = dao.accounts().associateBy { it.id }
        check(rows.all { stored[it.id] == it }) { "imported lines do not read back" }
        check(old.accounts.all { it.id in stored }) { "an old line is missing" }
        // Every relay, token, number and value must be there too, or the import is rolled back.
        check(dao.relays().map { it.accountId }.containsAll(old.relays.keys)) { "a relay is missing" }
        check(dao.voipMsTokens().map { it.accountId }.containsAll(old.voipMsTokens.keys)) { "a token is missing" }
        check(dao.voipMsDids().map { it.accountId }.containsAll(old.voipMsDids.keys)) { "a number is missing" }
        check(old.values.keys.all { dao.kv(it) != null }) { "a value is missing" }
    }

    // ---- quarantine ----------------------------------------------------

    /**
     * Value-free descriptions of quarantined lines (`id=<id> reason=<class>`).
     * The legacy store returned the raw JSON row text, which could contain
     * passwords; that text is deliberately not reproduced in the new store.
     */
    val quarantinedRowTexts: List<String>
        get() = try {
            dao?.quarantined()?.map { "id=${it.accountId} reason=${it.reason}" }.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }

    /**
     * Explicit destructive reset of a QUARANTINED store (future "re-enter
     * lines" settings action): drops the old key material and set-aside files
     * and starts a new empty database. False when not quarantined or failed.
     */
    @Synchronized
    fun resetQuarantined(): Boolean {
        if (state != State.QUARANTINED) return false
        val keys = keyManager ?: return false
        return try {
            val passphrase = keys.reset()
            database?.close()
            database = SipAccountsDatabase.open(context, passphrase)
            state = State.OK
            // Only once the new database is open is the old copy disposable:
            // a failed open must not destroy the set-aside evidence.
            AccountsQuarantine.deleteSetAside(context)
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_accounts_reset_failed")
            false
        }
    }

    fun close() {
        database?.close()
        database = null
    }

    private fun quarantineRow(db: SipAccountsDatabase, accountId: String, reason: String) {
        try {
            db.runInTransaction(Callable {
                val dao = db.accountsDao()
                dao.putQuarantined(QuarantinedRow(accountId, reason))
                dao.deleteAccount(accountId)
                Unit
            })
            Log.w(TAG, "sip_account_rows_quarantined")
        } catch (e: Exception) {
            // Keep the row in place; a later load retries.
            Log.w(TAG, "sip_account_quarantine_failed")
        }
    }

    private fun refuseWrite(): Boolean {
        Log.w(TAG, "sip_account_save_refused_unreadable_store")
        return false
    }

    companion object {
        private const val TAG = "EvenStevenSipAccounts"
        private const val KEY_IMPORTED = "legacy_import_done"

        /** Opens the store, quarantining (never deleting) on unusable key material. */
        fun open(context: Context): SipAccountsStore {
            val appContext = context.applicationContext
            val result = openAccounts(
                createKeys = { AccountsKeyManager(appContext) },
                databaseExists = { SipAccountsDatabase.databaseFile(appContext).exists() },
                openDatabase = { SipAccountsDatabase.open(appContext, it) },
            )
            return when (result) {
                is AccountsOpenResult.Ready ->
                    SipAccountsStore(appContext, result.keys, result.database, State.OK)

                is AccountsOpenResult.Quarantined -> {
                    // Marked first: the next launch must not read the moved file as a first run.
                    result.keys.markOpened()
                    val moved = AccountsQuarantine.setAside(appContext, System.currentTimeMillis())
                    Log.w(
                        TAG,
                        "sip_accounts_quarantined: ${result.reason}; set aside ${moved.size} file(s); " +
                            "writes refused until resetQuarantined()",
                    )
                    SipAccountsStore(appContext, result.keys, null, State.QUARANTINED)
                }

                is AccountsOpenResult.Unavailable -> {
                    // Possibly temporary: nothing is moved, the next launch tries again.
                    Log.w(TAG, "sip_accounts_unavailable (${result.cause.javaClass.simpleName}); writes refused")
                    SipAccountsStore(appContext, null, null, State.UNAVAILABLE)
                }
            }
        }
    }
}
