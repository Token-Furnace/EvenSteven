package org.evensteven.phone.data

import org.json.JSONArray
import org.json.JSONObject
import org.evensteven.phone.model.AudioOnlyProviderPolicy
import org.evensteven.phone.model.sanitizeCallerIdName
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.TurnRelayTransport

/**
 * Keep untouched JSON rows intact, including fields newer clients may have
 * written. Touched rows keep unknown keys too: known fields are overlaid
 * onto the existing row object (see [save]).
 *
 * Issue #591: rows that fail [readAccount] (or elements that are not JSON
 * objects at all) are quarantined in [quarantinedRowTexts] instead of
 * aborting the whole decode, so one bad row can never drop the good ones
 * or trick a later save into overwriting the whole store with only the
 * touched row. Quarantined raw texts ride along in memory across
 * [save]/[delete]; the caller persists them separately from the encoded
 * good rows (see [encode], which contains only good rows). Whole-store
 * failures (truncated text, a non-array root) still throw from [decode]
 * so the caller can refuse to write at all.
 */
class SipAccountRecords private constructor(
    private val rows: List<JSONObject>,
    val quarantinedRowTexts: List<String> = emptyList()
) {
    val accounts = rows.map(::readAccount)

    fun save(account: SipAccount): SipAccountRecords {
        if (account.requiresPolicyReview) return this
        val index = accounts.indexOfFirst { it.id == account.id }
        val next = rows.toMutableList()
        if (index < 0) next.add(writeAccount(account)) else next[index] = writeAccount(account, rows[index])
        return SipAccountRecords(next, quarantinedRowTexts)
    }

    fun delete(id: String) = SipAccountRecords(
        rows.filterNot { it.optString("id") == id },
        quarantinedRowTexts
    )

    /** A copy carrying [texts] as its quarantined raw rows; good rows untouched. */
    fun withQuarantinedRowTexts(texts: List<String>): SipAccountRecords =
        SipAccountRecords(rows, texts)

    fun encode(): String = JSONArray(rows).toString()

    companion object {
        fun decode(json: String): SipAccountRecords {
            // JSONArray construction is the whole-store gate: truncated
            // text or a non-array root throws here, unchanged.
            val array = JSONArray(json)
            val good = mutableListOf<JSONObject>()
            val quarantined = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val element = array.get(i)
                val row = element as? JSONObject
                if (row == null) {
                    quarantined.add(element.toString())
                    continue
                }
                try {
                    readAccount(row)
                    good.add(row)
                } catch (_: Exception) {
                    quarantined.add(row.toString())
                }
            }
            return SipAccountRecords(good, quarantined)
        }
    }
}

private fun writeAccount(acc: SipAccount, base: JSONObject? = null): JSONObject {
    // Overlay known fields onto a copy of the existing row so keys written
    // by newer clients survive a save of this row (untouched rows already
    // round-trip their original JSONObject unchanged).
    val out = base?.let { JSONObject(it.toString()) } ?: JSONObject()
    return out.apply {
    put("id", acc.id)
    put("displayName", acc.displayName)
    put("callerIdName", sanitizeCallerIdName(acc.callerIdName))
    put("username", acc.username)
    put("authUsername", acc.authUsername)
    put("password", acc.password)
    put("domain", acc.domain)
    put("port", acc.port)
    put("outboundProxy", acc.outboundProxy)
    put("signalingProxyType", acc.signalingProxyType.name)
    put("signalingProxyHost", acc.signalingProxyHost)
    val signalingProxyPort = acc.signalingProxyPort
    if (signalingProxyPort != null) {
        put("signalingProxyPort", signalingProxyPort)
    } else {
        put("signalingProxyPort", JSONObject.NULL)
    }
    put("signalingProxyUsername", acc.signalingProxyUsername)
    put("signalingProxyPassword", acc.signalingProxyPassword)
    put("signalingProxyAuthRequired", acc.signalingProxyAuthRequired)
    put("signalingProxyTls", acc.signalingProxyTls)
    put("transport", acc.transport.name)
    put("preset", acc.preset.name)
    put("enabled", acc.enabled)
    put("videoEnabled", acc.videoEnabled)
    put("useEmbeddedTailscale", acc.useEmbeddedTailscale)
    put("mediaEncryption", acc.mediaEncryption.name)
    put("mediaEncryptionMandatory", acc.mediaEncryptionMandatory)
    put("mediaRelayPolicy", acc.mediaRelayPolicy.name)
    put("turnRelayHost", acc.turnRelayHost)
    val turnRelayPort = acc.turnRelayPort
    if (turnRelayPort != null) {
        put("turnRelayPort", turnRelayPort)
    } else {
        put("turnRelayPort", JSONObject.NULL)
    }
    put("turnRelayUsername", acc.turnRelayUsername)
    put("turnRelayPassword", acc.turnRelayPassword)
    put("turnRelayRealm", acc.turnRelayRealm)
    put("turnRelayTransport", acc.turnRelayTransport.name)
    put("registerExpirySec", acc.registerExpirySec)
    put("keepAliveIntervalSec", acc.keepAliveIntervalSec)
    put("voicemailNumber", acc.voicemailNumber)
    }
}

private fun readAccount(obj: JSONObject): SipAccount {
    // A missing field predates the setting. An explicit unsupported value must not
    // silently opt an account into cleartext signaling or media.
    val transport = if (obj.has("transport")) {
        SipTransport.entries.singleOrNull { it.name == obj.opt("transport") }
    } else SipTransport.UDP
    val media = if (obj.has("mediaEncryption")) {
        SipMediaEncryption.entries.singleOrNull { it.name == obj.opt("mediaEncryption") }
    } else SipMediaEncryption.NONE
    val mandatory = if (obj.has("mediaEncryptionMandatory")) {
        obj.opt("mediaEncryptionMandatory") as? Boolean
    } else false
    // A missing media-relay policy predates issue #53 (legacy rows read as
    // OFF). An explicit unknown value takes the same review path as above:
    // never silently downgrade a required relay to direct media.
    val mediaRelayPolicy = if (obj.has("mediaRelayPolicy")) {
        MediaRelayPolicy.entries.singleOrNull { it.name == obj.opt("mediaRelayPolicy") }
    } else MediaRelayPolicy.OFF
    // A missing signaling-proxy type predates issue #52 (legacy rows read as
    // NONE). An explicit unknown value takes the same review path as above:
    // never silently downgrade a required proxy to a direct connection.
    val signalingProxyType = if (obj.has("signalingProxyType")) {
        SignalingProxyType.entries.singleOrNull { it.name == obj.opt("signalingProxyType") }
    } else SignalingProxyType.NONE
    val signalingProxyTls = if (obj.has("signalingProxyTls")) {
        obj.opt("signalingProxyTls") as? Boolean
    } else false
    val signalingProxyPort = if (!obj.has("signalingProxyPort") || obj.isNull("signalingProxyPort")) {
        null
    } else {
        (obj.opt("signalingProxyPort") as? Number)?.toInt()
    }
    // TURN endpoint fields (issue #53) predate legacy rows: missing reads
    // as "no endpoint configured", exactly like the in-memory defaults.
    val turnRelayPort = if (!obj.has("turnRelayPort") || obj.isNull("turnRelayPort")) {
        null
    } else {
        (obj.opt("turnRelayPort") as? Number)?.toInt()
    }
    val turnRelayTransport = if (obj.has("turnRelayTransport")) {
        TurnRelayTransport.entries.singleOrNull { it.name == obj.opt("turnRelayTransport") }
    } else TurnRelayTransport.TLS
    val domain = obj.getString("domain")
    // #750 Part B: explicit "videoEnabled" wins (a non-Boolean value takes
    // the same policy-review path as other explicit unknowns: never
    // silently opt in). A MISSING key is a legacy row: default on read via
    // the single audio-only classifier -- voip.ms -> false, every other or
    // blank/unknown domain -> true (keep today's "Video enabled" behavior).
    // No one-time migration pass or marker: untouched rows stay unrewritten,
    // and the first explicit write saves the key so it can never flip back.
    val videoEnabled = if (obj.has("videoEnabled")) {
        obj.opt("videoEnabled") as? Boolean
    } else {
        !AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)
    }
    val review = transport == null || media == null || mandatory == null || signalingProxyType == null ||
        signalingProxyTls == null || mediaRelayPolicy == null || turnRelayTransport == null ||
        videoEnabled == null || (mandatory && media == SipMediaEncryption.NONE)
    return SipAccount(
        id = obj.getString("id"),
        displayName = obj.optString("displayName", ""),
        callerIdName = sanitizeCallerIdName(obj.optString("callerIdName", "")),
        username = obj.getString("username"),
        authUsername = obj.optString("authUsername", ""),
        password = obj.getString("password"),
        domain = domain,
        port = obj.optInt("port", 5060),
        outboundProxy = obj.optString("outboundProxy", ""),
        signalingProxyType = signalingProxyType ?: SignalingProxyType.NONE,
        signalingProxyHost = obj.optString("signalingProxyHost", ""),
        signalingProxyPort = signalingProxyPort,
        signalingProxyUsername = obj.optString("signalingProxyUsername", ""),
        signalingProxyPassword = obj.optString("signalingProxyPassword", ""),
        signalingProxyAuthRequired = obj.optBoolean("signalingProxyAuthRequired", false),
        signalingProxyTls = signalingProxyTls ?: false,
        transport = transport ?: SipTransport.UDP,
        preset = runCatching {
            ProviderPreset.valueOf(obj.optString("preset", "CUSTOM"))
        }.getOrDefault(ProviderPreset.CUSTOM),
        enabled = !review && obj.optBoolean("enabled", true),
        videoEnabled = videoEnabled ?: false,
        requiresPolicyReview = review,
        useEmbeddedTailscale = obj.optBoolean("useEmbeddedTailscale", false),
        mediaEncryption = media ?: SipMediaEncryption.NONE,
        mediaEncryptionMandatory = mandatory ?: true,
        mediaRelayPolicy = mediaRelayPolicy ?: MediaRelayPolicy.OFF,
        turnRelayHost = obj.optString("turnRelayHost", ""),
        turnRelayPort = turnRelayPort,
        turnRelayUsername = obj.optString("turnRelayUsername", ""),
        turnRelayPassword = obj.optString("turnRelayPassword", ""),
        turnRelayRealm = obj.optString("turnRelayRealm", ""),
        turnRelayTransport = turnRelayTransport ?: TurnRelayTransport.TLS,
        registerExpirySec = obj.optInt("registerExpirySec", 180),
        keepAliveIntervalSec = obj.optInt("keepAliveIntervalSec", 25),
        // Issue #1462: absent key predates the field: empty, nothing else changes.
        voicemailNumber = obj.optString("voicemailNumber", "")
    )
}
