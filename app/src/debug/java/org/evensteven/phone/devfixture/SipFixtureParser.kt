package org.evensteven.phone.devfixture

import org.evensteven.phone.model.sanitizeCallerIdName
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.TurnRelayTransport
import java.net.URI

/**
 * Rejection of a developer fixture. The message names a reason and, where useful, a field
 * path such as `accounts[0].port`; it never echoes a fixture value, so a credential cannot
 * leak into logcat through a rejection either.
 */
internal class SipFixtureFormatException(message: String) : Exception(message)

/**
 * One validated fixture entry. Keys mirror [SipAccount] field names; generated (`id`) and
 * vendor-coupled (`preset`) fields are deliberately not importable.
 */
internal data class SipFixtureAccount(
    val displayName: String,
    val username: String,
    val authUsername: String,
    val password: String,
    val domain: String,
    val port: Int,
    val outboundProxy: String,
    val signalingProxyType: SignalingProxyType,
    val signalingProxyHost: String,
    val signalingProxyPort: Int?,
    val signalingProxyUsername: String,
    val signalingProxyPassword: String,
    val signalingProxyAuthRequired: Boolean,
    val signalingProxyTls: Boolean,
    val useEmbeddedTailscale: Boolean,
    val mediaRelayPolicy: MediaRelayPolicy,
    val turnRelayHost: String,
    val turnRelayPort: Int?,
    val turnRelayUsername: String,
    val turnRelayPassword: String,
    val turnRelayRealm: String,
    val turnRelayTransport: TurnRelayTransport,
    val transport: SipTransport,
    val enabled: Boolean,
    val mediaEncryption: SipMediaEncryption,
    val mediaEncryptionMandatory: Boolean,
    val callerIdName: String = ""
)

/** Converts a validated entry into the model the existing repository already persists. */
internal fun SipFixtureAccount.toSipAccount(): SipAccount = SipAccount(
    displayName = displayName,
    callerIdName = sanitizeCallerIdName(callerIdName),
    username = username,
    authUsername = authUsername,
    password = password,
    domain = domain,
    port = port,
    outboundProxy = outboundProxy,
    signalingProxyType = signalingProxyType,
    signalingProxyHost = signalingProxyHost,
    signalingProxyPort = signalingProxyPort,
    signalingProxyUsername = signalingProxyUsername,
    signalingProxyPassword = signalingProxyPassword,
    signalingProxyAuthRequired = signalingProxyAuthRequired,
    signalingProxyTls = signalingProxyTls,
    useEmbeddedTailscale = useEmbeddedTailscale,
    mediaRelayPolicy = mediaRelayPolicy,
    turnRelayHost = turnRelayHost,
    turnRelayPort = turnRelayPort,
    turnRelayUsername = turnRelayUsername,
    turnRelayPassword = turnRelayPassword,
    turnRelayRealm = turnRelayRealm,
    turnRelayTransport = turnRelayTransport,
    transport = transport,
    enabled = enabled,
    mediaEncryption = mediaEncryption,
    mediaEncryptionMandatory = mediaEncryptionMandatory
)

/**
 * Identity used for "already provisioned" checks. Mirrors [SipAccount.cleanUser] (strip the
 * legacy realm suffix and preserve username case) plus a case-insensitive domain, so a fixture is
 * idempotent against lines the user added through the UI.
 */
internal fun sipIdentityKey(username: String, domain: String): String =
    username.trim().substringBefore('@') + "\u0000" + domain.trim().lowercase()

/**
 * Strict parser and validator for the developer SIP fixture document. Either the whole
 * document is valid or [SipFixtureFormatException] is thrown; there is no partial acceptance.
 */
internal object SipFixtureParser {

    const val FORMAT_VERSION = 1
    const val MAX_ACCOUNTS = 32
    const val MAX_USERNAME_LENGTH = 64
    const val MAX_PASSWORD_LENGTH = 256
    const val MAX_TURN_CREDENTIAL_LENGTH = 512
    const val MAX_DISPLAY_NAME_LENGTH = 64
    const val MAX_HOST_LENGTH = 253
    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    private val IPV4_RE = Regex(
        "^(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])){3}$"
    )
    private val HOST_LABEL_RE = Regex("^[A-Za-z0-9-]+$")
    private val BRACKETED_IPV6_RE = Regex("^[0-9A-Fa-f:.]+$")

    /**
     * Parses and validates a fixture document.
     * @throws SipFixtureFormatException on malformed or unsupported input.
     */
    fun parse(text: String): List<SipFixtureAccount> {
        val root = DevFixtureJson.parse(text)
        if (root !is DevFixtureJson.Value.Obj) {
            throw SipFixtureFormatException("fixture root must be a JSON object")
        }
        var version: Long? = null
        var accountsNode: DevFixtureJson.Value.Arr? = null
        for ((key, value) in root.members) {
            when (key) {
                "version" -> version = requireInt(value, "version")
                "accounts" -> accountsNode = requireArr(value, "accounts")
                else -> throw SipFixtureFormatException("unsupported top-level key")
            }
        }
        if (version == null) {
            throw SipFixtureFormatException("fixture is missing the required 'version' key")
        }
        if (version != FORMAT_VERSION.toLong()) {
            throw SipFixtureFormatException("unsupported fixture version (expected $FORMAT_VERSION)")
        }
        val accountsArray = accountsNode
            ?: throw SipFixtureFormatException("fixture is missing the required 'accounts' key")
        if (accountsArray.items.isEmpty()) {
            throw SipFixtureFormatException("'accounts' must not be empty")
        }
        if (accountsArray.items.size > MAX_ACCOUNTS) {
            throw SipFixtureFormatException("'accounts' must contain at most $MAX_ACCOUNTS entries")
        }
        val accounts = accountsArray.items.mapIndexed { index, item ->
            parseAccount(item, "accounts[$index]")
        }
        val seenIdentities = HashMap<String, Int>()
        accounts.forEachIndexed { index, account ->
            val identity = sipIdentityKey(account.username, account.domain)
            val firstIndex = seenIdentities.put(identity, index)
            if (firstIndex != null) {
                throw SipFixtureFormatException("accounts[$index] duplicates accounts[$firstIndex]")
            }
        }
        return accounts
    }

    private fun parseAccount(node: DevFixtureJson.Value, path: String): SipFixtureAccount {
        if (node !is DevFixtureJson.Value.Obj) {
            throw SipFixtureFormatException("$path must be a JSON object")
        }
        var displayName: String? = null
        var username: String? = null
        var authUsername: String? = null
        var password: String? = null
        var domain: String? = null
        var port: Long? = null
        var outboundProxy: String? = null
        var signalingProxyType: String? = null
        var signalingProxyHost: String? = null
        var signalingProxyPort: Int? = null
        var signalingProxyUsername: String? = null
        var signalingProxyPassword: String? = null
        var signalingProxyAuthRequired: Boolean? = null
        var signalingProxyTls: Boolean? = null
        var useEmbeddedTailscale: Boolean? = null
        var mediaRelayPolicy: String? = null
        var turnRelayHost: String? = null
        var turnRelayPort: Int? = null
        var turnRelayUsername: String? = null
        var turnRelayPassword: String? = null
        var turnRelayRealm: String? = null
        var turnRelayTransport: String? = null
        var transport: String? = null
        var enabled: Boolean? = null
        var mediaEncryption: String? = null
        var mediaEncryptionMandatory: Boolean? = null
        var callerIdName: String? = null
        for ((key, value) in node.members) {
            when (key) {
                "displayName" -> displayName = requireString(value, "$path.displayName")
                "username" -> username = requireString(value, "$path.username")
                "authUsername" -> authUsername = requireString(value, "$path.authUsername")
                "password" -> password = requireString(value, "$path.password")
                "domain" -> domain = requireString(value, "$path.domain")
                "port" -> port = requireInt(value, "$path.port")
                "outboundProxy" -> outboundProxy = requireString(value, "$path.outboundProxy")
                "signalingProxyType" ->
                    signalingProxyType = requireString(value, "$path.signalingProxyType")
                "signalingProxyHost" ->
                    signalingProxyHost = requireString(value, "$path.signalingProxyHost")
                "signalingProxyPort" ->
                    signalingProxyPort = requireIntOrNull(value, "$path.signalingProxyPort")
                "signalingProxyUsername" ->
                    signalingProxyUsername = requireString(value, "$path.signalingProxyUsername")
                "signalingProxyPassword" ->
                    signalingProxyPassword = requireString(value, "$path.signalingProxyPassword")
                "signalingProxyAuthRequired" ->
                    signalingProxyAuthRequired = requireBool(value, "$path.signalingProxyAuthRequired")
                "signalingProxyTls" ->
                    signalingProxyTls = requireBool(value, "$path.signalingProxyTls")
                "useEmbeddedTailscale" ->
                    useEmbeddedTailscale = requireBool(value, "$path.useEmbeddedTailscale")
                "mediaRelayPolicy" ->
                    mediaRelayPolicy = requireString(value, "$path.mediaRelayPolicy")
                "turnRelayHost" ->
                    turnRelayHost = requireString(value, "$path.turnRelayHost")
                "turnRelayPort" ->
                    turnRelayPort = requireIntOrNull(value, "$path.turnRelayPort")
                "turnRelayUsername" ->
                    turnRelayUsername = requireString(value, "$path.turnRelayUsername")
                "turnRelayPassword" ->
                    turnRelayPassword = requireString(value, "$path.turnRelayPassword")
                "turnRelayRealm" ->
                    turnRelayRealm = requireString(value, "$path.turnRelayRealm")
                "turnRelayTransport" ->
                    turnRelayTransport = requireString(value, "$path.turnRelayTransport")
                "transport" -> transport = requireString(value, "$path.transport")
                "enabled" -> enabled = requireBool(value, "$path.enabled")
                "mediaEncryption" -> mediaEncryption = requireString(value, "$path.mediaEncryption")
                "mediaEncryptionMandatory" ->
                    mediaEncryptionMandatory = requireBool(value, "$path.mediaEncryptionMandatory")
                "callerIdName" -> callerIdName = requireString(value, "$path.callerIdName")
                else -> throw SipFixtureFormatException("$path has an unsupported key")
            }
        }
        val transportValue = transport?.let { raw ->
            SipTransport.entries.firstOrNull { it.name == raw }
                ?: throw SipFixtureFormatException("$path.transport must be one of UDP, TCP, TLS")
        } ?: SipTransport.UDP
        val portValue = port?.let { validatePort(it, "$path.port") } ?: transportValue.defaultPort
        return SipFixtureAccount(
            displayName = validateDisplayName(displayName, path),
            username = validateUsername(username ?: missing(path, "username"), "$path.username"),
            authUsername = validateAuthUsername(authUsername, path),
            password = validatePassword(password ?: missing(path, "password"), "$path.password"),
            domain = validateHost(domain ?: missing(path, "domain"), "$path.domain"),
            port = portValue,
            outboundProxy = validateOutboundProxy(outboundProxy, "$path.outboundProxy"),
            signalingProxyType = signalingProxyType?.let { raw ->
                SignalingProxyType.entries.firstOrNull { it.name == raw }
                    ?: throw SipFixtureFormatException("$path.signalingProxyType must be one of NONE, SOCKS5")
            } ?: SignalingProxyType.NONE,
            signalingProxyHost = validateOutboundProxy(signalingProxyHost, "$path.signalingProxyHost"),
            signalingProxyPort = signalingProxyPort,
            signalingProxyUsername = validateSignalingProxyUsername(
                signalingProxyUsername, "$path.signalingProxyUsername"
            ),
            signalingProxyPassword = validateSignalingProxyPassword(
                signalingProxyPassword, "$path.signalingProxyPassword"
            ),
            signalingProxyAuthRequired = signalingProxyAuthRequired ?: false,
            useEmbeddedTailscale = useEmbeddedTailscale ?: false,
            mediaRelayPolicy = mediaRelayPolicy?.let { raw ->
                MediaRelayPolicy.entries.firstOrNull { it.name == raw }
                    ?: throw SipFixtureFormatException("$path.mediaRelayPolicy must be one of OFF, RELAY_PREFERRED, RELAY_ONLY")
            } ?: MediaRelayPolicy.OFF,
            turnRelayHost = validateOutboundProxy(turnRelayHost, "$path.turnRelayHost"),
            turnRelayPort = turnRelayPort,
            turnRelayUsername = validateOptionalIdentifier(turnRelayUsername, "$path.turnRelayUsername"),
            turnRelayPassword = validateOptionalSecret(turnRelayPassword, "$path.turnRelayPassword"),
            turnRelayRealm = validateOptionalIdentifier(turnRelayRealm, "$path.turnRelayRealm"),
            signalingProxyTls = signalingProxyTls ?: false,
                    ?: throw SipFixtureFormatException(
                        "$path.mediaRelayPolicy must be one of OFF, RELAY_PREFERRED, RELAY_ONLY"
                    )
            turnRelayUsername = validateTurnRelayUsername(
                turnRelayUsername, "$path.turnRelayUsername"
            ),
            turnRelayPassword = validateTurnRelayPassword(
                turnRelayPassword, "$path.turnRelayPassword"
            turnRelayRealm = validateTurnRelayRealm(
                turnRelayRealm, "$path.turnRelayRealm"
            turnRelayTransport = turnRelayTransport?.let { raw ->
                TurnRelayTransport.entries.firstOrNull { it.name == raw }
                    ?: throw SipFixtureFormatException("$path.turnRelayTransport must be one of TLS, TCP, UDP")
            } ?: TurnRelayTransport.TLS,
            transport = transportValue,
            enabled = enabled ?: true,
            mediaEncryption = mediaEncryption?.let { raw ->
                SipMediaEncryption.entries.firstOrNull { it.name == raw }
                    ?: throw SipFixtureFormatException("$path.mediaEncryption must be one of NONE, SRTP, DTLS, ZRTP")
            } ?: SipMediaEncryption.NONE,
            mediaEncryptionMandatory = mediaEncryptionMandatory ?: false,
            callerIdName = sanitizeCallerIdName(callerIdName ?: "")
        )
    }

    private fun missing(path: String, key: String): Nothing =
        throw SipFixtureFormatException("$path is missing the required '$key' key")

    private fun requireString(value: DevFixtureJson.Value, path: String): String =
        (value as? DevFixtureJson.Value.Str ?: throw SipFixtureFormatException("$path must be a string")).value

    private fun requireInt(value: DevFixtureJson.Value, path: String): Long =
        (value as? DevFixtureJson.Value.IntNum ?: throw SipFixtureFormatException("$path must be an integer")).value

    /** Integer port or explicit JSON null (the model's null port); range-checked like `port`. */
    private fun requireIntOrNull(value: DevFixtureJson.Value, path: String): Int? {
        if (value is DevFixtureJson.Value.Null) return null
        return validatePort(requireInt(value, path), path)
    }

    private fun requireBool(value: DevFixtureJson.Value, path: String): Boolean =
        (value as? DevFixtureJson.Value.Bool ?: throw SipFixtureFormatException("$path must be a boolean")).value

    private fun requireArr(value: DevFixtureJson.Value, path: String): DevFixtureJson.Value.Arr =
        value as? DevFixtureJson.Value.Arr ?: throw SipFixtureFormatException("$path must be an array")

    internal fun validateUsername(raw: String, path: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw SipFixtureFormatException("$path must not be blank")
        if (trimmed.length > MAX_USERNAME_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_USERNAME_LENGTH characters")
        }
        if (trimmed.contains("@")) {
            throw SipFixtureFormatException("$path must not contain '@'; the realm belongs in the domain field")
        }
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain whitespace or control characters")
        }
        return trimmed
    }

    private fun validateAuthUsername(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length > MAX_USERNAME_LENGTH) {
            throw SipFixtureFormatException("$path.authUsername must be at most $MAX_USERNAME_LENGTH characters")
        }
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path.authUsername must not contain whitespace or control characters")
        }
        return trimmed
    }

    internal fun validatePassword(raw: String, path: String): String {
        if (raw.isEmpty()) throw SipFixtureFormatException("$path must not be empty")
        if (raw.length > MAX_PASSWORD_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_PASSWORD_LENGTH characters")
        }
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain control characters")
        }
        return raw
    }

    /** Proxy username: trimmed like `authUsername`, blank allowed (auth may be off). */
    internal fun validateSignalingProxyUsername(raw: String?, path: String): String =
        validateOptionalIdentifier(raw, path)

    private fun validateOptionalIdentifier(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.length > MAX_USERNAME_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_USERNAME_LENGTH characters")
        }
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain whitespace or control characters")
        }
        return trimmed
    }

    /** Proxy password: may be empty (no-auth proxy), otherwise like `password`, kept verbatim. */
    internal fun validateSignalingProxyPassword(raw: String?, path: String): String =
        validateOptionalSecret(raw, path)

    private fun validateOptionalSecret(raw: String?, path: String): String {
        raw ?: return ""
        if (raw.length > MAX_PASSWORD_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_PASSWORD_LENGTH characters")
        }
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain control characters")
        }
        return raw
    }

    /** TURN username: may carry long minted tokens (e.g. Cloudflare/Metered), trimmed, no control/whitespace. */
    internal fun validateTurnRelayUsername(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.length > MAX_TURN_CREDENTIAL_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_TURN_CREDENTIAL_LENGTH characters")
        }
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain whitespace or control characters")
        }
        return trimmed
    }

    /** TURN password: kept verbatim (never trimmed), may be empty or a long minted credential. */
    internal fun validateTurnRelayPassword(raw: String?, path: String): String {
        raw ?: return ""
        if (raw.length > MAX_TURN_CREDENTIAL_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_TURN_CREDENTIAL_LENGTH characters")
        }
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain control characters")
        }
        return raw
    }

    /** TURN realm: optional, trimmed, no whitespace/control characters. */
    internal fun validateTurnRelayRealm(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.length > MAX_HOST_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_HOST_LENGTH characters")
        }
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw SipFixtureFormatException("$path must not contain whitespace or control characters")
        }
        return trimmed
    }

    private fun validateDisplayName(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.length > MAX_DISPLAY_NAME_LENGTH) {
            throw SipFixtureFormatException("$path.displayName must be at most $MAX_DISPLAY_NAME_LENGTH characters")
        }
        if (trimmed.any { it.code < 0x20 }) {
            throw SipFixtureFormatException("$path.displayName must not contain control characters")
        }
        return trimmed
    }

    internal fun validateHost(raw: String, path: String): String {
        val host = raw.trim()
        if (host.isEmpty()) throw SipFixtureFormatException("$path must not be blank")
        if (host.length > MAX_HOST_LENGTH) {
            throw SipFixtureFormatException("$path must be at most $MAX_HOST_LENGTH characters")
        }
        if (host.startsWith("[")) {
            val inner = host.removePrefix("[").removeSuffix("]")
            if (!host.endsWith("]") || !BRACKETED_IPV6_RE.matches(inner) || !inner.contains(":") ||
                !isIpv6UriHost(host)
            ) {
                throw SipFixtureFormatException("$path must be a hostname, an IPv4 address or a [bracketed] IPv6 address")
            }
            return host
        }
        if (host.contains(":")) {
            throw SipFixtureFormatException("$path must not embed a port; use the dedicated port field")
        }
        if (IPV4_RE.matches(host)) return host
        for (label in host.split(".")) {
            if (label.isEmpty() || label.length > 63 || !HOST_LABEL_RE.matches(label) ||
                label.startsWith("-") || label.endsWith("-")
            ) {
                throw SipFixtureFormatException("$path must be a hostname, an IPv4 address or a [bracketed] IPv6 address")
            }
        }
        return host
    }

    // URI parses bracketed numeric addresses without performing a network lookup.
    private fun isIpv6UriHost(host: String): Boolean = try {
        URI.create("sip://$host").host == host
    } catch (_: IllegalArgumentException) {
        false
    }

    internal fun validatePort(value: Long, path: String): Int {
        if (value < MIN_PORT || value > MAX_PORT) {
            throw SipFixtureFormatException("$path must be between $MIN_PORT and $MAX_PORT")
        }
        return value.toInt()
    }

    internal fun validateOutboundProxy(raw: String?, path: String): String {
        raw ?: return ""
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close < 1) throw SipFixtureFormatException("$path must be a host or host:port value")
            validateHost(trimmed.substring(0, close + 1), path)
            val rest = trimmed.substring(close + 1)
            if (rest.isNotEmpty()) {
                if (rest[0] != ':') throw SipFixtureFormatException("$path must be a host or host:port value")
                validatePortDigits(rest.substring(1), path)
            }
            return trimmed
        }
        val colon = trimmed.indexOf(':')
        if (colon == 0) throw SipFixtureFormatException("$path must be a host or host:port value")
        if (colon > 0) {
            if (trimmed.indexOf(':', colon + 1) >= 0) {
                throw SipFixtureFormatException("$path must be a host or host:port value (bracket IPv6 literals)")
            }
            validateHost(trimmed.substring(0, colon), path)
            validatePortDigits(trimmed.substring(colon + 1), path)
        } else {
            validateHost(trimmed, path)
        }
        return trimmed
    }

    private fun validatePortDigits(digits: String, path: String) {
        val port = digits.toIntOrNull()
            ?: throw SipFixtureFormatException("$path port must be an integer between $MIN_PORT and $MAX_PORT")
        if (port < MIN_PORT || port > MAX_PORT) {
            throw SipFixtureFormatException("$path port must be between $MIN_PORT and $MAX_PORT")
        }
    }
}
