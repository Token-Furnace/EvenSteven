package org.evensteven.phone.eventlog.accounts

import android.content.Context
import android.util.Log
import org.evensteven.phone.eventlog.SetAsideFiles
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
 *   [startFresh] begins with a new key.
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

    /** Lines in insertion order; empty while quarantined or when the read fails. */
    fun getAccounts(): List<SipAccount> = readAccounts().orEmpty()

    /** Like [getAccounts], but null when the read fails: that is not the same as having no lines. */
    fun readAccounts(): List<SipAccount>? {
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
            null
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

    /**
     * Deletes the line and its relay/token/DID rows, and the account's mailbox
     * topic URL and fetch cursor (empty clears), in one transaction.
     */
    fun deleteAccount(accountId: String): Boolean {
        val db = database ?: return refuseWrite()
        return try {
            db.runInTransaction(Callable {
                val dao = db.accountsDao()
                dao.deleteAccount(accountId)
                dao.deleteRelay(accountId)
                dao.deleteVoipMsToken(accountId)
                dao.deleteVoipMsDid(accountId)
                dao.deleteKv(KEY_NTFY_TOPIC_URL_PREFIX + accountId)
                dao.deleteKv(KEY_PROVIDER_CURSOR_PREFIX + accountId)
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

    // ---- mailbox topic URLs and fetch cursors (slice f2, #738) -----------

    /**
     * ntfy topic URLs by account id for the voip.ms webhook mailbox, in the
     * encrypted kv store like the single values above: a topic is a secret
     * anyone could post to. Blank rows are skipped, the good rows still
     * load; one bad row never drops the good ones.
     */
    fun getNtfyTopicUrls(): Map<String, String> = try {
        dao?.allKv().orEmpty()
            .filter { it.key.startsWith(KEY_NTFY_TOPIC_URL_PREFIX) && it.value.isNotBlank() }
            .associate { it.key.removePrefix(KEY_NTFY_TOPIC_URL_PREFIX) to it.value }
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_ntfy_topic_urls_read_failed")
        emptyMap()
    }

    /** Null removes [accountId]'s topic URL. False when refused. */
    fun setNtfyTopicUrl(accountId: String, url: String?): Boolean =
        writePerAccount("ntfy_topic_url") { dao ->
            val key = KEY_NTFY_TOPIC_URL_PREFIX + accountId
            if (url == null) dao.deleteKv(key) else dao.putKv(AccountKvRow(key, url))
        }

    /** The line's mailbox cursor; null when unset or the read fails. */
    fun getProviderCursor(accountId: String): String? = try {
        dao?.kv(KEY_PROVIDER_CURSOR_PREFIX + accountId)
    } catch (e: Exception) {
        Log.w(TAG, "sip_account_provider_cursor_read_failed")
        null
    }

    /** Null or "" removes the line's cursor; empty = never fetched. False when refused. */
    fun setProviderCursor(accountId: String, cursor: String?): Boolean =
        writePerAccount("provider_cursor") { dao ->
            val key = KEY_PROVIDER_CURSOR_PREFIX + accountId
            if (cursor == null || cursor.isEmpty()) dao.deleteKv(key)
            else dao.putKv(AccountKvRow(key, cursor))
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

    // ---- settings backup (#783) ----------------------------------------

    /** Raw rows of everything a restore can change. */
    class Checkpoint internal constructor(
        internal val accounts: List<SipAccountRow>,
        internal val relays: List<MessageRelayRow>,
        internal val tokens: List<VoipMsTokenRow>,
        internal val dids: List<VoipMsDidRow>,
        internal val values: List<AccountKvRow>,
    )

    /** Everything stored. Throws when it cannot be read: partly read must not pass for all. */
    fun readAll(): LegacyAccounts {
        val db = checkNotNull(database) { "line store unreadable" }
        val dao = db.accountsDao()
        return db.runInTransaction(Callable {
            LegacyAccounts(
                accounts = checkNotNull(readAccounts()),
                relays = dao.relays().associate { it.accountId to MessageRelayRecord(it.url, it.token, it.certSha256) },
                voipMsTokens = dao.voipMsTokens().associate { it.accountId to it.token },
                voipMsDids = dao.voipMsDids().associate { it.accountId to it.did },
                values = dao.allKv().associate { it.key to it.value },
                unreadableRows = 0,
            )
        })
    }

    fun checkpoint(): Checkpoint {
        val db = checkNotNull(database) { "line store unreadable" }
        val dao = db.accountsDao()
        return db.runInTransaction(Callable {
            Checkpoint(dao.accounts(), dao.relays(), dao.voipMsTokens(), dao.voipMsDids(), dao.allKv())
        })
    }

    /** Puts [checkpoint] back in one transaction. */
    fun rollback(checkpoint: Checkpoint): Boolean = writePerAccount("rollback") { dao ->
        clearLinesAndSecrets(dao)
        checkpoint.accounts.forEach(dao::upsertAccount)
        checkpoint.relays.forEach(dao::upsertRelay)
        checkpoint.tokens.forEach(dao::upsertVoipMsToken)
        checkpoint.dids.forEach(dao::upsertVoipMsDid)
        dao.allKv().forEach { dao.deleteKv(it.key) }
        checkpoint.values.forEach(dao::putKv)
    }

    /**
     * Replaces the lines, and each kind of secret that is not null, in one transaction.
     * [values] sets the named single values (null removes one); all others stay.
     */
    fun replace(
        accounts: List<SipAccount>,
        relays: Map<String, MessageRelayRecord>?,
        voipMsTokens: Map<String, String>?,
        voipMsDids: Map<String, String>?,
        values: Map<String, String?>,
    ): Boolean = writePerAccount("restore") { dao ->
        dao.accounts().forEach { dao.deleteAccount(it.id) }
        // Of two lines with one id the first counts, as in the older store.
        accounts.distinctBy { it.id }.forEach { dao.upsertAccount(it.toImportRow()) }
        if (relays != null) {
            dao.relays().forEach { dao.deleteRelay(it.accountId) }
            relays.forEach { (id, r) -> dao.upsertRelay(MessageRelayRow(id, r.url, r.token, r.certSha256)) }
        }
        if (voipMsTokens != null) {
            dao.voipMsTokens().forEach { dao.deleteVoipMsToken(it.accountId) }
            voipMsTokens.forEach { (id, t) -> dao.upsertVoipMsToken(VoipMsTokenRow(id, t)) }
        }
        if (voipMsDids != null) {
            dao.voipMsDids().forEach { dao.deleteVoipMsDid(it.accountId) }
            voipMsDids.forEach { (id, d) -> dao.upsertVoipMsDid(VoipMsDidRow(id, d)) }
        }
        values.forEach { (key, value) -> if (value == null) dao.deleteKv(key) else dao.putKv(AccountKvRow(key, value)) }
    }

    private fun clearLinesAndSecrets(dao: SipAccountsDao) {
        dao.accounts().forEach { dao.deleteAccount(it.id) }
        dao.relays().forEach { dao.deleteRelay(it.accountId) }
        dao.voipMsTokens().forEach { dao.deleteVoipMsToken(it.accountId) }
        dao.voipMsDids().forEach { dao.deleteVoipMsDid(it.accountId) }
    }

    // ---- upgrade -------------------------------------------------------

    /**
     * Copies the old store into this one, in one transaction. Everything is read
     * back before the done marker is written. If [read] or any write fails, nothing
     * is kept and the next launch tries again over an untouched old file. Until the
     * first import has succeeded the store refuses writes.
     *
     * [fingerprint] is a hash of the raw old file. It changes only when an older app
     * version wrote to that file after a rollback; then the items that differ from
     * the last import are taken over, and all others stay as they are here, so a
     * line that was deleted or edited in this version is not reset.
     *
     * After [startFresh], or with [leaveOut], nothing is copied (#1003): the old items are only
     * noted as seen, as far as they can be read.
     */
    fun importOnce(fingerprint: String, leaveOut: Boolean = false, read: () -> LegacyAccounts?) {
        val db = database ?: return
        try {
            val dao = db.accountsDao()
            if (dao.kv(KEY_IMPORTED) == fingerprint) return
            val noteOnly = leaveOut || keyManager?.leftBehind == fingerprint
            val old = try {
                read()
            } catch (e: Exception) {
                if (!noteOnly) throw e
                null
            }
            db.runInTransaction(Callable {
                if (old != null) copy(dao, old, noteOnly)
                dao.putKv(AccountKvRow(KEY_IMPORTED, fingerprint))
                Unit
            })
        } catch (e: Exception) {
            // After a rollback the lines are already here: keep them usable, try again next launch.
            if (runCatching { db.accountsDao().kv(KEY_IMPORTED) }.getOrNull() != null) {
                Log.w(TAG, "sip_accounts_reimport_failed (${e.javaClass.simpleName})")
                return
            }
            Log.w(TAG, "sip_accounts_import_failed (${e.javaClass.simpleName}); writes refused")
            close()
            state = State.UNAVAILABLE
        }
    }

    private fun copy(dao: SipAccountsDao, old: LegacyAccounts, noteOnly: Boolean) {
        val earlier = dao.kv(KEY_IMPORTED_ITEMS).orEmpty().lines().toSet()
        // The first import keeps what is already here; a later one brings newer values.
        // Early test builds wrote no item list: without it nobody knows which side is newer.
        val first = dao.kv(KEY_IMPORTED_ITEMS) == null
        val seen = mutableListOf<String>()

        fun <T : Any> take(kind: String, id: String, value: T, present: T?, write: (T) -> Unit, readBack: () -> T?) {
            val item = importItemHash(kind, id, value.toString())
            seen += item
            if (noteOnly || item in earlier || (first && present != null)) return
            write(value)
            check(readBack() == value) { "an imported $kind does not read back" }
        }

        fun line(id: String) = dao.accounts().firstOrNull { it.id == id }
        fun relay(id: String) = dao.relays().firstOrNull { it.accountId == id }
        fun token(id: String) = dao.voipMsTokens().firstOrNull { it.accountId == id }
        fun did(id: String) = dao.voipMsDids().firstOrNull { it.accountId == id }

        // The old app used the first of two lines with the same id.
        old.accounts.distinctBy { it.id }.forEach { account ->
            val id = account.id
            take("line", id, account.toImportRow(), line(id), dao::upsertAccount) { line(id) }
        }
        old.relays.forEach { (id, r) ->
            take("relay", id, MessageRelayRow(id, r.url, r.token, r.certSha256), relay(id), dao::upsertRelay) { relay(id) }
        }
        old.voipMsTokens.forEach { (id, t) ->
            take("token", id, VoipMsTokenRow(id, t), token(id), dao::upsertVoipMsToken) { token(id) }
        }
        old.voipMsDids.forEach { (id, d) ->
            take("number", id, VoipMsDidRow(id, d), did(id), dao::upsertVoipMsDid) { did(id) }
        }
        old.values.forEach { (key, value) ->
            take("value", key, value, dao.kv(key), { dao.putKv(AccountKvRow(key, it)) }) { dao.kv(key) }
        }
        if (!noteOnly) repeat(old.unreadableRows) { dao.putQuarantined(QuarantinedRow("old-$it", "unreadable_before_update")) }
        dao.putKv(AccountKvRow(KEY_IMPORTED_ITEMS, seen.joinToString("\n")))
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

    /** True when the key is still missing after the phone was restarted. */
    val isKeyLost: Boolean get() = state == State.UNAVAILABLE && keyManager?.lostKey?.isLost == true

    /**
     * Puts set-aside files back when their key works again, so that the next [open] finds the
     * lines. A file that is really damaged is only set aside again. False when nothing was put back.
     */
    @Synchronized
    fun restoreSetAside(): Boolean =
        state == State.QUARANTINED && keyManager?.isKeyUsable() == true &&
            SetAsideFiles.restore(SipAccountsDatabase.databaseFile(context))

    /**
     * Explicit user action for a store whose key or file is lost: the next [open] starts
     * empty with a new key, and [importOnce] leaves the lines of the older version's file
     * [oldFile] (its fingerprint) out. The old files, wrapped key and alias are kept. False when
     * this store is not lost, or when the old files could not be set aside.
     */
    @Synchronized
    fun startFresh(oldFile: String): Boolean {
        if (state != State.QUARANTINED && !isKeyLost) return false
        val keys = keyManager ?: return false
        return try {
            keys.startFresh(oldFile) { stamp ->
                AccountsQuarantine.setAside(context, stamp)
                SetAsideFiles.keep(SipAccountsDatabase.databaseFile(context), stamp)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "sip_accounts_start_fresh_failed (${e.javaClass.simpleName})")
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
        private const val KEY_IMPORTED_ITEMS = "legacy_import_items"

        // kv key prefixes for the per-account mailbox topic URL and fetch cursor (#738).
        private const val KEY_NTFY_TOPIC_URL_PREFIX = "ntfy_topic_url:"
        private const val KEY_PROVIDER_CURSOR_PREFIX = "provider_cursor:"

        /** Opens the store, quarantining (never deleting) on unusable key material. */
        fun open(context: Context): SipAccountsStore {
            val appContext = context.applicationContext
            var keys: AccountsKeyManager? = null
            val result = openAccounts(
                createKeys = { AccountsKeyManager(appContext).also { keys = it } },
                // An empty file is a loss too: SQLite would open it as a new database without an error.
                databaseExists = { SipAccountsDatabase.databaseFile(appContext).length() > 0 },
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
                            "writes refused until startFresh()",
                    )
                    SipAccountsStore(appContext, result.keys, null, State.QUARANTINED)
                }

                is AccountsOpenResult.Unavailable -> {
                    // Possibly temporary: nothing is moved, the next launch tries again.
                    Log.w(TAG, "sip_accounts_unavailable (${result.cause.javaClass.simpleName}); writes refused")
                    SipAccountsStore(appContext, keys, null, State.UNAVAILABLE)
                }
            }
        }
    }
}
