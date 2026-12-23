package org.evensteven.phone.eventlog.accounts

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * DAO of the SIP-accounts database (#851 step 3). All calls are blocking on
 * purpose: the legacy `SipAccountRepository` API is synchronous and its
 * callers (engine sync, settings editors, push adapters) rely on immediate
 * true/false results. The store wraps multi-statement writes in one Room
 * transaction, so a failed write leaves the previous rows untouched.
 */
@Dao
interface SipAccountsDao {
    // ---- lines ---------------------------------------------------------

    /** Insertion order (= the old JSON array order) via the implicit rowid. */
    @Query("SELECT * FROM sip_accounts ORDER BY rowid")
    fun accounts(): List<SipAccountRow>

    @Upsert
    fun upsertAccount(row: SipAccountRow)

    @Query("DELETE FROM sip_accounts WHERE id = :id")
    fun deleteAccount(id: String)

    // ---- single values -------------------------------------------------

    @Query("SELECT kv_value FROM account_kv WHERE kv_key = :key")
    fun kv(key: String): String?

    @Query("SELECT * FROM account_kv")
    fun allKv(): List<AccountKvRow>

    @Upsert
    fun putKv(row: AccountKvRow)

    @Query("DELETE FROM account_kv WHERE kv_key = :key")
    fun deleteKv(key: String)

    // ---- per-line secrets ----------------------------------------------

    @Query("SELECT * FROM message_relays")
    fun relays(): List<MessageRelayRow>

    @Upsert
    fun upsertRelay(row: MessageRelayRow)

    @Query("DELETE FROM message_relays WHERE account_id = :accountId")
    fun deleteRelay(accountId: String)

    @Query("SELECT * FROM voipms_tokens")
    fun voipMsTokens(): List<VoipMsTokenRow>

    @Upsert
    fun upsertVoipMsToken(row: VoipMsTokenRow)

    @Query("DELETE FROM voipms_tokens WHERE account_id = :accountId")
    fun deleteVoipMsToken(accountId: String)

    @Query("SELECT * FROM voipms_dids")
    fun voipMsDids(): List<VoipMsDidRow>

    @Upsert
    fun upsertVoipMsDid(row: VoipMsDidRow)

    @Query("DELETE FROM voipms_dids WHERE account_id = :accountId")
    fun deleteVoipMsDid(accountId: String)

    // ---- row quarantine ------------------------------------------------

    @Query("SELECT * FROM quarantined_rows ORDER BY account_id")
    fun quarantined(): List<QuarantinedRow>

    @Upsert
    fun putQuarantined(row: QuarantinedRow)

    @Query("DELETE FROM quarantined_rows")
    fun clearQuarantined()
}
