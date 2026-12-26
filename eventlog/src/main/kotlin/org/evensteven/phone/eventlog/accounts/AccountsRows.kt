package org.evensteven.phone.eventlog.accounts

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Single-row settings that the legacy store kept as separate encrypted prefs
 * keys beside the accounts blob (#851 step 3): the built-in Tailscale auth
 * key, the ntfy auth token and the packed Web Push key triple. They are
 * account-adjacent secrets and move into the same encrypted database as the
 * lines; [key] is the stable logical name, never a credential.
 */
@Entity(tableName = "account_kv")
data class AccountKvRow(
    @PrimaryKey
    @ColumnInfo(name = "kv_key")
    val key: String,
    @ColumnInfo(name = "kv_value")
    val value: String,
)

/** Per-line message relay (issue #42): one token opens one number's messages. */
@Entity(tableName = "message_relays")
data class MessageRelayRow(
    @PrimaryKey
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "url")
    val url: String,
    @ColumnInfo(name = "token")
    val token: String,
    @ColumnInfo(name = "cert_sha256")
    val certSha256: String,
)

/** Per-line voip.ms 3CX sending token. */
@Entity(tableName = "voipms_tokens")
data class VoipMsTokenRow(
    @PrimaryKey
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "token")
    val token: String,
)

/** Per-line voip.ms sending DID (ten digits, no formatting). */
@Entity(tableName = "voipms_dids")
data class VoipMsDidRow(
    @PrimaryKey
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "did")
    val did: String,
)

/**
 * A line row that could not be mapped to a [org.evensteven.phone.model.SipAccount].
 * Issue #591 rule: one bad row never drops the others and is never wiped; it is
 * kept here. Only the id and a value-free reason are stored - the old raw JSON
 * text could contain passwords, so it is deliberately not carried over.
 */
@Entity(tableName = "quarantined_rows")
data class QuarantinedRow(
    @PrimaryKey
    @ColumnInfo(name = "account_id")
    val accountId: String,
    @ColumnInfo(name = "reason")
    val reason: String,
)

/** Relay value passed between the store and the app-side facade. */
data class MessageRelayRecord(
    val url: String,
    val token: String,
    val certSha256: String,
)
