package org.evensteven.phone.sip

import java.nio.charset.StandardCharsets

/**
 * Pure SOCKS5 wire byte codec (RFC 1928 / RFC 1929) for the issue #52
 * signaling proxy. Bytes only: no sockets, no TLS, no Android, no java.net,
 * no network I/O.
 *
 * Every parse/encode failure is returned as a category plus a numeric code;
 * failures never carry credentials or targets and never throw. Validation
 * order is fixed and documented on each function.
 *
 * Target host parsing is delegated to [SignalingRoute] (its stored-route
 * parser rules are reused, not duplicated). Credentials and CONNECT targets
 * are deliberately absent from every `toString` rendering.
 */
object Socks5Codec {

    const val SOCKS_VERSION: Int = 0x05
    const val AUTH_SUBNEGOTIATION_VERSION: Int = 0x01
    const val CMD_CONNECT: Int = 0x01
    const val RSV_ZERO: Int = 0x00
    const val METHOD_NO_AUTH: Int = 0x00
    const val METHOD_USERNAME_PASSWORD: Int = 0x02
    const val METHOD_NO_ACCEPTABLE: Int = 0xFF
    const val ATYP_IPV4: Int = 0x01
    const val ATYP_DOMAIN: Int = 0x03
    const val ATYP_IPV6: Int = 0x04
    const val MAX_FIELD_LENGTH: Int = 255

    enum class AuthMethod(val wire: Int) {
        NO_AUTH(METHOD_NO_AUTH),
        USERNAME_PASSWORD(METHOD_USERNAME_PASSWORD),
    }

    enum class AddressType(val wire: Int) {
        IPV4(ATYP_IPV4),
        DOMAIN(ATYP_DOMAIN),
        IPV6(ATYP_IPV6),
    }

    enum class FailureCategory {
        /** Envelope/version/reserved/length/content rejected. */
        MALFORMED,

        /** Well-framed reply whose REP code is non-zero. */
        REFUSED,

        /** Method selection offered nothing this client supports. */
        UNSUPPORTED_METHOD,

        /** Reply address type is not one of IPv4/domain/IPv6. */
        UNSUPPORTED_ADDRESS_TYPE,
    }

    /**
     * Result of an encoding operation. [Encoded] hides its bytes from
     * `toString`; [Failure] carries only a category and a numeric code.
     */
    sealed interface EncodeResult {
        class Encoded internal constructor(val bytes: ByteArray) : EncodeResult {
            override fun toString(): String = "Encoded(byteCount=${bytes.size})"
        }

        data class Failure(
            val category: FailureCategory,
            val code: Int,
        ) : EncodeResult
    }

    /** Result of parsing the server's two-byte method-selection reply. */
    sealed interface MethodResult {
        data class Selected(val method: AuthMethod) : MethodResult

        data class Failure(
            val category: FailureCategory,
            val code: Int,
        ) : MethodResult
    }

    /** Bound address decoded from a successful CONNECT reply. */
    sealed interface BoundAddress {
        data class Ipv4(val host: String) : BoundAddress
        data class Domain(val host: String) : BoundAddress
        data class Ipv6(val host: String) : BoundAddress
    }

    data class BoundEndpoint(
        val address: BoundAddress,
        val port: Int,
    )

    /** Result of parsing the variable-length CONNECT reply. */
    sealed interface ReplyResult {
        data class Success(val bound: BoundEndpoint) : ReplyResult

        data class Failure(
            val category: FailureCategory,
            val code: Int,
        ) : ReplyResult
    }

    /**
     * Client greeting offering NO_AUTH (0x00) and USERNAME/PASSWORD (0x02),
     * in that order: `05 02 00 02`. Constant and deterministic.
     */
    fun encodeGreeting(): ByteArray =
        byteArrayOf(
            SOCKS_VERSION.toByte(),
            0x02,
            METHOD_NO_AUTH.toByte(),
            METHOD_USERNAME_PASSWORD.toByte(),
        )

    /**
     * Parse the server method choice.
     *
     * Validation order:
     * 1. exact length 2 (else MALFORMED, code = input size),
     * 2. VER == 0x05 (else MALFORMED, code = VER byte),
     * 3. METHOD 0x00 or 0x02 -> [MethodResult.Selected], anything else
     *    (including 0xFF, no acceptable methods) -> UNSUPPORTED_METHOD with
     *    code = METHOD byte.
     */
    fun parseMethodSelection(bytes: ByteArray): MethodResult {
        if (bytes.size != 2) {
            return MethodResult.Failure(FailureCategory.MALFORMED, bytes.size)
        }
        val version = bytes[0].toInt() and 0xFF
        if (version != SOCKS_VERSION) {
            return MethodResult.Failure(FailureCategory.MALFORMED, version)
        }
        val method = bytes[1].toInt() and 0xFF
        return when (method) {
            METHOD_NO_AUTH -> MethodResult.Selected(AuthMethod.NO_AUTH)
            METHOD_USERNAME_PASSWORD -> MethodResult.Selected(AuthMethod.USERNAME_PASSWORD)
            else -> MethodResult.Failure(FailureCategory.UNSUPPORTED_METHOD, method)
        }
    }

    /**
     * Encode RFC 1929 username/password sub-negotiation:
     * `VER=01, ULEN, UNAME..., PLEN, PASSWD...`.
     *
     * Validation order: username length then password length, each must be
     * 1..255 (else MALFORMED, code = offending length). Raw byte arrays keep
     * the wire bytes caller-controlled; the String overload uses UTF-8.
     */
    fun encodeUserPass(username: ByteArray, password: ByteArray): EncodeResult {
        if (username.size !in 1..MAX_FIELD_LENGTH) {
            return EncodeResult.Failure(FailureCategory.MALFORMED, username.size)
        }
        if (password.size !in 1..MAX_FIELD_LENGTH) {
            return EncodeResult.Failure(FailureCategory.MALFORMED, password.size)
        }
        val out = ByteArray(3 + username.size + password.size)
        var offset = 0
        out[offset++] = AUTH_SUBNEGOTIATION_VERSION.toByte()
        out[offset++] = username.size.toByte()
        username.copyInto(out, offset)
        offset += username.size
        out[offset++] = password.size.toByte()
        password.copyInto(out, offset)
        return EncodeResult.Encoded(out)
    }

    fun encodeUserPass(username: String, password: String): EncodeResult =
        encodeUserPass(
            username.toByteArray(StandardCharsets.UTF_8),
            password.toByteArray(StandardCharsets.UTF_8),
        )

    /**
     * Encode a CONNECT request: `VER=05, CMD=01, RSV=00, ATYP, DST.ADDR,
     * DST.PORT(big-endian)`.
     *
     * Target parsing delegates to [SignalingRoute.resolve] so host/scheme/
     * bracket/embedded-port rules match the signaling route parser exactly.
     * Validation order:
     * 1. route parse and port validation via [SignalingRoute] (invalid port,
     *    host or conflicting embedded/field port -> MALFORMED, code = 0),
     * 2. host classification: IPv6 literal (ATYP 4), IPv4 literal (ATYP 1),
     *    `localhost` or valid FQDN (ATYP 3). IPv6 syntax is validated while
     *    packing 16 bytes; unclassifiable hosts -> MALFORMED, code = 0,
     * 3. domain wire length must be 1..255 and ASCII (else MALFORMED, code =
     *    domain byte length).
     */
    fun encodeConnect(host: String, port: Int): EncodeResult {
        // SignalingRoute's parser requires bracketed IPv6 literals; accept a
        // bare IPv6 target by handing it to that same parser in bracketed
        // form so its host/character rules still decide validity.
        val trimmedHost = host.trim()
        val routeHost = if (
            !trimmedHost.startsWith("[") &&
            !trimmedHost.startsWith("sip:", ignoreCase = true) &&
            !trimmedHost.startsWith("sips:", ignoreCase = true) &&
            trimmedHost.count { it == ':' } > 1
        ) {
            "[$trimmedHost]"
        } else {
            host
        }
        val route = SignalingRoute.resolve(
            SignalingRouteInput(domain = routeHost, port = port),
        )
        if (route !is SignalingRoute.Spec) {
            return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
        }
        val hostBare = route.identityHost
        val resolvedPort = route.routePort
            ?: return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
        if (resolvedPort !in 1..65535) {
            return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
        }

        val hostClass = SignalingRoute.hostClass(hostBare)
        val tex = if (hostBare.contains(':')) {
            val packed = packIpv6(hostBare)
                ?: return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
            TargetEncoding(ATYP_IPV6, packed)
        } else if (hostBare.equals("localhost", ignoreCase = true)) {
            encodeDomain(hostBare) ?: return EncodeResult.Failure(
                FailureCategory.MALFORMED,
                hostBare.toByteArray(StandardCharsets.US_ASCII).size,
            )
        } else if (hostClass == "ipv4" || hostClass == "loopback") {
            val packed = packIpv4(hostBare)
                ?: return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
            TargetEncoding(ATYP_IPV4, packed)
        } else if (hostClass == "fqdn") {
            encodeDomain(hostBare) ?: return EncodeResult.Failure(
                FailureCategory.MALFORMED,
                hostBare.length,
            )
        } else {
            return EncodeResult.Failure(FailureCategory.MALFORMED, 0)
        }

        val out = ByteArray(4 + tex.addressBytes.size + 2)
        out[0] = SOCKS_VERSION.toByte()
        out[1] = CMD_CONNECT.toByte()
        out[2] = RSV_ZERO.toByte()
        out[3] = tex.addressType.toByte()
        tex.addressBytes.copyInto(out, 4)
        val portOffset = 4 + tex.addressBytes.size
        out[portOffset] = ((resolvedPort ushr 8) and 0xFF).toByte()
        out[portOffset + 1] = (resolvedPort and 0xFF).toByte()
        return EncodeResult.Encoded(out)
    }

    /**
     * Parse a CONNECT reply.
     *
     * Validation order (fixed, before any REP interpretation so a truncated
     * refusal is still MALFORMED):
     * 1. at least 4 header bytes (else MALFORMED, code = input size),
     * 2. VER == 0x05 (else MALFORMED, code = VER byte),
     * 3. RSV == 0x00 (else MALFORMED, code = RSV byte),
     * 4. ATYP in {1, 3, 4} (else UNSUPPORTED_ADDRESS_TYPE, code = ATYP),
     * 5. exact frame length for that ATYP: truncated or trailing extra bytes
     *    -> MALFORMED, code = input size; domain length 0 -> MALFORMED,
     *    code = 0,
     * 6. REP == 0 -> [ReplyResult.Success] with bound endpoint; REP != 0 ->
     *    REFUSED with code = REP byte.
     */
    fun parseReply(bytes: ByteArray): ReplyResult {
        if (bytes.size < 4) {
            return ReplyResult.Failure(FailureCategory.MALFORMED, bytes.size)
        }
        val version = bytes[0].toInt() and 0xFF
        if (version != SOCKS_VERSION) {
            return ReplyResult.Failure(FailureCategory.MALFORMED, version)
        }
        val rep = bytes[1].toInt() and 0xFF
        val reserved = bytes[2].toInt() and 0xFF
        if (reserved != RSV_ZERO) {
            return ReplyResult.Failure(FailureCategory.MALFORMED, reserved)
        }
        val atyp = bytes[3].toInt() and 0xFF
        val address: BoundAddress
        val totalLength: Int
        when (atyp) {
            ATYP_IPV4 -> {
                totalLength = 4 + 4 + 2
                if (bytes.size != totalLength) {
                    return ReplyResult.Failure(FailureCategory.MALFORMED, bytes.size)
                }
                val octets = (0 until 4).map { bytes[4 + it].toInt() and 0xFF }
                address = BoundAddress.Ipv4(octets.joinToString("."))
            }
            ATYP_DOMAIN -> {
                if (bytes.size < 5) {
                    return ReplyResult.Failure(FailureCategory.MALFORMED, bytes.size)
                }
                val domainLength = bytes[4].toInt() and 0xFF
                if (domainLength == 0) {
                    return ReplyResult.Failure(FailureCategory.MALFORMED, 0)
                }
                totalLength = 5 + domainLength + 2
                if (bytes.size != totalLength) {
                    return ReplyResult.Failure(FailureCategory.MALFORMED, bytes.size)
                }
                val domain = String(bytes, 5, domainLength, StandardCharsets.US_ASCII)
                address = BoundAddress.Domain(domain)
            }
            ATYP_IPV6 -> {
                totalLength = 4 + 16 + 2
                if (bytes.size != totalLength) {
                    return ReplyResult.Failure(FailureCategory.MALFORMED, bytes.size)
                }
                val groups = IntArray(8) { index ->
                    ((bytes[4 + index * 2].toInt() and 0xFF) shl 8) or
                        (bytes[4 + index * 2 + 1].toInt() and 0xFF)
                }
                address = BoundAddress.Ipv6(formatIpv6(groups))
            }
            else -> {
                return ReplyResult.Failure(FailureCategory.UNSUPPORTED_ADDRESS_TYPE, atyp)
            }
        }
        val portOffset = totalLength - 2
        val boundPort =
            ((bytes[portOffset].toInt() and 0xFF) shl 8) or
                (bytes[portOffset + 1].toInt() and 0xFF)
        if (rep != 0) {
            return ReplyResult.Failure(FailureCategory.REFUSED, rep)
        }
        return ReplyResult.Success(BoundEndpoint(address, boundPort))
    }

    private class TargetEncoding(
        val addressType: Int,
        val addressBytes: ByteArray,
    )

    private fun encodeDomain(host: String): TargetEncoding? {
        if (host.isEmpty()) return null
        if (host.any { it.code !in 0x21..0x7E }) return null
        val bytes = host.toByteArray(StandardCharsets.US_ASCII)
        if (bytes.size !in 1..MAX_FIELD_LENGTH) return null
        val out = ByteArray(1 + bytes.size)
        out[0] = bytes.size.toByte()
        bytes.copyInto(out, 1)
        return TargetEncoding(ATYP_DOMAIN, out)
    }

    private fun packIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (!part.all { it in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[i] = value.toByte()
        }
        return out
    }

    private fun packIpv6(host: String): ByteArray? {
        if (host.isEmpty()) return null
        val doubleColon = host.indexOf("::")
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 1) >= 0) return null
        val leftText: String
        val rightText: String?
        if (doubleColon >= 0) {
            leftText = host.substring(0, doubleColon)
            rightText = host.substring(doubleColon + 2)
        } else {
            leftText = host
            rightText = null
        }
        val left = parseIpv6Groups(leftText, allowIpv4Tail = rightText == null) ?: return null
        val right = if (rightText != null) {
            parseIpv6Groups(rightText, allowIpv4Tail = true) ?: return null
        } else {
            emptyList()
        }
        val groups = IntArray(8)
        if (doubleColon >= 0) {
            val total = left.size + right.size
            if (total > 7) return null
            for (i in left.indices) groups[i] = left[i]
            val start = 8 - right.size
            for (i in right.indices) groups[start + i] = right[i]
        } else {
            if (left.size != 8) return null
            for (i in 0 until 8) groups[i] = left[i]
        }
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return out
    }

    private fun parseIpv6Groups(text: String, allowIpv4Tail: Boolean): List<Int>? {
        if (text.isEmpty()) return emptyList()
        val tokens = text.split(':')
        val groups = ArrayList<Int>(tokens.size + 1)
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.isEmpty()) return null
            if ('.' in token) {
                if (!allowIpv4Tail || index != tokens.lastIndex) return null
                val octets = packIpv4(token) ?: return null
                groups.add(((octets[0].toInt() and 0xFF) shl 8) or (octets[1].toInt() and 0xFF))
                groups.add(((octets[2].toInt() and 0xFF) shl 8) or (octets[3].toInt() and 0xFF))
            } else {
                if (token.length > 4) return null
                if (!token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val value = token.toIntOrNull(16) ?: return null
                groups.add(value)
            }
        }
        return groups
    }

    private fun formatIpv6(groups: IntArray): String {
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < groups.size) {
            if (groups[i] != 0) {
                i++
                continue
            }
            var end = i
            while (end < groups.size && groups[end] == 0) end++
            val length = end - i
            if (length > bestLength) {
                bestStart = i
                bestLength = length
            }
            i = end
        }
        if (bestLength < 2) {
            bestStart = -1
            bestLength = 0
        }
        val out = StringBuilder()
        var index = 0
        while (index < groups.size) {
            if (index == bestStart) {
                out.append("::")
                index += bestLength
                continue
            }
            if (out.isNotEmpty() && !out.endsWith(":")) out.append(':')
            out.append(Integer.toHexString(groups[index]))
            index++
        }
        return out.toString()
    }
}
