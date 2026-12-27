package org.evensteven.phone.eventlog.accounts

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.evensteven.phone.model.sanitizeCallerIdName

/**
 * One persisted SIP line (#851 step 3, store C), the Room/SQLCipher
 * replacement for the legacy Keystore-encrypted SharedPreferences blob.
 *
 * Every column is a field of [SipAccount] except [requiresPolicyReview],
 * which is derived on read exactly like the old JSON row reader:
 * an explicit unknown enum value must never silently opt a line into
 * cleartext signaling/media, so it disables the line for review.
 *
 * Column names are snake_case per the `:eventlog` foundation convention.
 * A row is written by [toRow] (or [toImportRow] on update) and read by [toAccount].
 */
@Entity(tableName = "sip_accounts")
data class SipAccountRow(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "caller_id_name")
    val callerIdName: String,
    @ColumnInfo(name = "username")
    val username: String,
    @ColumnInfo(name = "auth_username")
    val authUsername: String,
    @ColumnInfo(name = "password")
    val password: String,
    @ColumnInfo(name = "domain")
    val domain: String,
    @ColumnInfo(name = "port")
    val port: Int,
    @ColumnInfo(name = "outbound_proxy")
    val outboundProxy: String,
    @ColumnInfo(name = "signaling_proxy_type")
    val signalingProxyType: String,
    @ColumnInfo(name = "signaling_proxy_host")
    val signalingProxyHost: String,
    @ColumnInfo(name = "signaling_proxy_port")
    val signalingProxyPort: Int?,
    @ColumnInfo(name = "signaling_proxy_username")
    val signalingProxyUsername: String,
    @ColumnInfo(name = "signaling_proxy_password")
    val signalingProxyPassword: String,
    @ColumnInfo(name = "signaling_proxy_auth_required")
    val signalingProxyAuthRequired: Boolean,
    @ColumnInfo(name = "signaling_proxy_tls")
    val signalingProxyTls: Boolean,
    @ColumnInfo(name = "transport")
    val transport: String,
    @ColumnInfo(name = "preset")
    val preset: String,
    @ColumnInfo(name = "enabled")
    val enabled: Boolean,
    @ColumnInfo(name = "video_enabled")
    val videoEnabled: Boolean,
    @ColumnInfo(name = "use_embedded_tailscale")
    val useEmbeddedTailscale: Boolean,
    @ColumnInfo(name = "media_encryption")
    val mediaEncryption: String,
    @ColumnInfo(name = "media_encryption_mandatory")
    val mediaEncryptionMandatory: Boolean,
    @ColumnInfo(name = "media_relay_policy")
    val mediaRelayPolicy: String,
    @ColumnInfo(name = "turn_relay_host")
    val turnRelayHost: String,
    @ColumnInfo(name = "turn_relay_port")
    val turnRelayPort: Int?,
    @ColumnInfo(name = "turn_relay_username")
    val turnRelayUsername: String,
    @ColumnInfo(name = "turn_relay_password")
    val turnRelayPassword: String,
    @ColumnInfo(name = "turn_relay_realm")
    val turnRelayRealm: String,
    @ColumnInfo(name = "turn_relay_transport")
    val turnRelayTransport: String,
    @ColumnInfo(name = "register_expiry_sec")
    val registerExpirySec: Int,
    @ColumnInfo(name = "keep_alive_interval_sec")
    val keepAliveIntervalSec: Int,
    @ColumnInfo(name = "voicemail_number", defaultValue = "")
    val voicemailNumber: String = "",
)

/**
 * [SipAccount] -> row. Caller ID name is normalized here (the editor also
 * caps it, but imports/provisioning may not), matching the old
 * `writeAccount` behavior. [SipAccount.requiresPolicyReview] is not stored:
 * it is derived on read.
 */
fun SipAccount.toRow(): SipAccountRow = SipAccountRow(
    id = id,
    displayName = displayName,
    callerIdName = sanitizeCallerIdName(callerIdName),
    username = username,
    authUsername = authUsername,
    password = password,
    domain = domain,
    port = port,
    outboundProxy = outboundProxy,
    signalingProxyType = signalingProxyType.name,
    signalingProxyHost = signalingProxyHost,
    signalingProxyPort = signalingProxyPort,
    signalingProxyUsername = signalingProxyUsername,
    signalingProxyPassword = signalingProxyPassword,
    signalingProxyAuthRequired = signalingProxyAuthRequired,
    signalingProxyTls = signalingProxyTls,
    transport = transport.name,
    preset = preset.name,
    enabled = enabled,
    videoEnabled = videoEnabled,
    useEmbeddedTailscale = useEmbeddedTailscale,
    mediaEncryption = mediaEncryption.name,
    mediaEncryptionMandatory = mediaEncryptionMandatory,
    mediaRelayPolicy = mediaRelayPolicy.name,
    turnRelayHost = turnRelayHost,
    turnRelayPort = turnRelayPort,
    turnRelayUsername = turnRelayUsername,
    turnRelayPassword = turnRelayPassword,
    turnRelayRealm = turnRelayRealm,
    turnRelayTransport = turnRelayTransport.name,
    registerExpirySec = registerExpirySec,
    keepAliveIntervalSec = keepAliveIntervalSec,
    voicemailNumber = voicemailNumber,
)

/**
 * Row -> [SipAccount], preserving the old reader's fail-closed policy:
 * a stored enum text that no longer names a known value maps to the safe
 * default and sets [SipAccount.requiresPolicyReview], which disables the
 * line. Missing keys cannot occur (the schema has every column).
 */
fun SipAccountRow.toAccount(): SipAccount {
    val transportValue = SipTransport.entries.singleOrNull { it.name == transport }
    val mediaValue = SipMediaEncryption.entries.singleOrNull { it.name == mediaEncryption }
    val mediaRelayValue = MediaRelayPolicy.entries.singleOrNull { it.name == mediaRelayPolicy }
    val signalingProxyValue = SignalingProxyType.entries.singleOrNull { it.name == signalingProxyType }
    val turnRelayTransportValue = TurnRelayTransport.entries.singleOrNull { it.name == turnRelayTransport }
    val presetValue = runCatching { org.evensteven.phone.model.ProviderPreset.valueOf(preset) }
        .getOrDefault(org.evensteven.phone.model.ProviderPreset.CUSTOM)
    val review = transportValue == null || mediaValue == null || signalingProxyValue == null ||
        mediaRelayValue == null || turnRelayTransportValue == null ||
        (mediaEncryptionMandatory && mediaValue == SipMediaEncryption.NONE)
    return SipAccount(
        id = id,
        displayName = displayName,
        callerIdName = sanitizeCallerIdName(callerIdName),
        username = username,
        authUsername = authUsername,
        password = password,
        domain = domain,
        port = port,
        outboundProxy = outboundProxy,
        signalingProxyType = signalingProxyValue ?: SignalingProxyType.NONE,
        signalingProxyHost = signalingProxyHost,
        signalingProxyPort = signalingProxyPort,
        signalingProxyUsername = signalingProxyUsername,
        signalingProxyPassword = signalingProxyPassword,
        signalingProxyAuthRequired = signalingProxyAuthRequired,
        signalingProxyTls = signalingProxyTls,
        transport = transportValue ?: SipTransport.UDP,
        preset = presetValue,
        enabled = !review && enabled,
        videoEnabled = videoEnabled,
        requiresPolicyReview = review,
        useEmbeddedTailscale = useEmbeddedTailscale,
        mediaEncryption = mediaValue ?: SipMediaEncryption.NONE,
        mediaEncryptionMandatory = mediaEncryptionMandatory,
        mediaRelayPolicy = mediaRelayValue ?: MediaRelayPolicy.OFF,
        turnRelayHost = turnRelayHost,
        turnRelayPort = turnRelayPort,
        turnRelayUsername = turnRelayUsername,
        turnRelayPassword = turnRelayPassword,
        turnRelayRealm = turnRelayRealm,
        turnRelayTransport = turnRelayTransportValue ?: TurnRelayTransport.TLS,
        registerExpirySec = registerExpirySec,
        keepAliveIntervalSec = keepAliveIntervalSec,
        voicemailNumber = voicemailNumber,
    )
}
