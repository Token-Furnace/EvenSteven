package org.evensteven.phone.sip

/**
 * Pure SOCKS5 client handshake state machine (RFC 1928 and RFC 1929).
 *
 * This class owns no transport, socket, Android or TLS state. The caller owns the
 * connection and feeds every received byte into [onBytes], sending whatever
 * [Step.nextBytesToSend] contains. The machine emits the RFC 1928 greeting
 * (NO_AUTH and USERPASS), optionally performs RFC 1929 username/password
 * authentication, sends the CONNECT request for [target], and finally parses the
 * CONNECT reply.
 *
 * ### Message framing
 * Each server message is parsed with its exact on-the-wire length:
 * - method selection: 2 bytes (`VER`, `METHOD`);
 * - authentication status: 2 bytes (`VER`, `STATUS`);
 * - CONNECT reply: 4 header bytes plus the address indicated by `ATYP`
 *   (IPv4 4, domain 1 + length, IPv6 16) plus 2 port bytes.
 *
 * Input may be split at any byte boundary; incomplete messages stay buffered until
 * enough bytes arrive. A single call may complete more than one message when the
 * caller supplies several messages at once, in which case all resulting outgoing
 * messages are concatenated in [Step.nextBytesToSend].
 *
 * ### Terminal rules
 * - After [State.ESTABLISHED], any trailing bytes are ignored. The handshake is
 *   already complete and the caller owns the tunnel from that point on.
 * - After [State.FAILED], all further input is ignored and the original
 *   [FailureCategory] is retained.
 * - [onClose] while the handshake is still in progress yields
 *   [FailureCategory.Truncated]; an existing failure is preserved.
 *
 * ### State and failure exhaustiveness
 * [State] has exactly three non-terminal states ([GREETING_SENT][State.GREETING_SENT],
 * [AUTH_SENT][State.AUTH_SENT], [CONNECT_SENT][State.CONNECT_SENT]) and two
 * terminal states ([ESTABLISHED][State.ESTABLISHED], [FAILED][State.FAILED]).
 * [FailureCategory] covers method selection refusal, authentication refusal,
 * CONNECT refusal (with the RFC 1928 REP code), malformed messages, and
 * truncation at close.
 *
 * No byte sequence can make [onBytes] or [onClose] throw. Failure values are
 * category-only and this class's [toString] never includes credentials or the
 * target address.
 */
class Socks5Handshake(
    private val target: Socks5Target,
    private val credentials: Socks5Credentials? = null,
) {
    /** Handshake phase. Every phase is listed here; there are no implicit states. */
    enum class State {
        /** Greeting sent; waiting for the 2-byte method-selection message. */
        GREETING_SENT,

        /** Username/password request sent; waiting for the 2-byte auth status. */
        AUTH_SENT,

        /** CONNECT request sent; waiting for the variable-length CONNECT reply. */
        CONNECT_SENT,

        /** CONNECT succeeded; the caller may now carry application traffic. */
        ESTABLISHED,

        /** Terminal failure; see [Step.failureCategory]. */
        FAILED,
    }

    /**
     * Category-only failure description. It intentionally contains no credentials
     * and no target address.
     */
    sealed class FailureCategory {
        /** The proxy replied `0xFF` to the greeting (no offered method accepted). */
        object MethodSelectionRefused : FailureCategory()

        /** The proxy rejected username/password authentication, or no credentials were supplied. */
        object AuthenticationRefused : FailureCategory()

        /**
         * The proxy rejected CONNECT with the given RFC 1928 REP code (0x01..0xFF).
         * REP 0x00 is success and is never represented by this value.
         */
        data class ConnectRefused(val replyCode: Int) : FailureCategory() {
            override fun toString(): String =
                "ConnectRefused(reply=0x" + replyCode.toString(16).padStart(2, '0') + ")"
        }

        /** A reply had an unexpected version, reserved byte, address type or length. */
        object Malformed : FailureCategory()

        /** Input ended (via [onClose]) before the handshake reached ESTABLISHED. */
        object Truncated : FailureCategory()
    }

    /** Result of feeding bytes (or closing). [nextBytesToSend] is null when nothing should be sent. */
    class Step internal constructor(
        val nextBytesToSend: ByteArray?,
        val state: State,
        val failureCategory: FailureCategory?,
    ) {
        override fun toString(): String =
            "Step(state=$state, nextBytes=${nextBytesToSend?.size ?: 0}, failure=$failureCategory)"
    }

    private val inbox = ByteQueue()
    private var state = State.GREETING_SENT
    private var failureCategory: FailureCategory? = null

    /**
     * Starts (or restarts) the handshake and returns the greeting to send.
     * The greeting offers NO_AUTH and USERPASS, per RFC 1928.
     */
    fun start(): ByteArray {
        inbox.clear()
        state = State.GREETING_SENT
        failureCategory = null
        return GREETING.copyOf()
    }

    /**
     * Feeds received bytes into the machine. Safe for empty, partial, oversized or
     * arbitrary chunks: it never throws, and it ignores input after a terminal state.
     */
    fun onBytes(chunk: ByteArray): Step {
        if (state == State.ESTABLISHED || state == State.FAILED) {
            return Step(null, state, failureCategory)
        }
        inbox.append(chunk)
        return advance()
    }

    /**
     * Signals that the transport closed. While the handshake is in progress this
     * fails closed with [FailureCategory.Truncated]; after ESTABLISHED (or an
     * existing failure) it leaves the state untouched.
     */
    fun onClose(): Step {
        inbox.clear()
        if (state != State.ESTABLISHED && state != State.FAILED) {
            state = State.FAILED
            failureCategory = FailureCategory.Truncated
        }
        return Step(null, state, failureCategory)
    }

    override fun toString(): String = "Socks5Handshake(state=$state)"

    private fun advance(): Step {
        val out = ArrayList<Byte>(32)
        while (true) {
            when (state) {
                State.GREETING_SENT -> {
                    val message = inbox.takeExact(METHOD_SELECTION_LENGTH) ?: break
                    if (message[0] != VERSION_5) return failed(FailureCategory.Malformed)
                    when (message[1].toInt() and 0xFF) {
                        METHOD_NO_AUTH -> {
                            out.append(connectRequest())
                            state = State.CONNECT_SENT
                        }

                        METHOD_USER_PASS -> {
                            val credentials = credentials
                                ?: return failed(FailureCategory.AuthenticationRefused)
                            out.append(credentials.authRequest())
                            state = State.AUTH_SENT
                        }

                        METHOD_REFUSED -> return failed(FailureCategory.MethodSelectionRefused)
                        else -> return failed(FailureCategory.Malformed)
                    }
                }

                State.AUTH_SENT -> {
                    val message = inbox.takeExact(AUTH_STATUS_LENGTH) ?: break
                    if (message[0] != AUTH_VERSION) return failed(FailureCategory.Malformed)
                    if ((message[1].toInt() and 0xFF) != AUTH_SUCCESS) {
                        return failed(FailureCategory.AuthenticationRefused)
                    }
                    out.append(connectRequest())
                    state = State.CONNECT_SENT
                }

                State.CONNECT_SENT -> {
                    if (inbox.size < CONNECT_REPLY_HEADER_LENGTH) break
                    val header = inbox.peek(CONNECT_REPLY_HEADER_LENGTH)
                    if (header[0] != VERSION_5) return failed(FailureCategory.Malformed)
                    if (header[2] != ZERO) return failed(FailureCategory.Malformed)
                    val replyCode = header[1].toInt() and 0xFF
                    val addressLength = when (header[3]) {
                        ATYP_IPV4 -> IPV4_ADDRESS_LENGTH
                        ATYP_IPV6 -> IPV6_ADDRESS_LENGTH
                        ATYP_DOMAIN -> {
                            if (inbox.size < CONNECT_REPLY_HEADER_LENGTH + 1) break
                            val length =
                                inbox.peek(CONNECT_REPLY_HEADER_LENGTH + 1)[CONNECT_REPLY_HEADER_LENGTH]
                                    .toInt() and 0xFF
                            if (length == 0) return failed(FailureCategory.Malformed)
                            // Address field includes its own length byte.
                            1 + length
                        }

                        else -> return failed(FailureCategory.Malformed)
                    }
                    val total = CONNECT_REPLY_HEADER_LENGTH + addressLength + PORT_LENGTH
                    if (inbox.size < total) break
                    inbox.takeExact(total)
                    if (replyCode == CONNECT_SUCCEEDED) {
                        state = State.ESTABLISHED
                        // Rule pinned by Socks5HandshakeTest: trailing bytes are ignored.
                        inbox.clear()
                    } else {
                        return failed(FailureCategory.ConnectRefused(replyCode))
                    }
                }

                State.ESTABLISHED, State.FAILED -> break
            }
        }
        val next = if (out.isEmpty()) null else out.toByteArray()
        return Step(next, state, failureCategory)
    }

    private fun failed(category: FailureCategory): Step {
        state = State.FAILED
        failureCategory = category
        inbox.clear()
        return Step(null, state, category)
    }

    private fun connectRequest(): ByteArray {
        val address = when (val destination = target) {
            is Socks5Target.Ipv4 -> byteArrayOf(ATYP_IPV4) + destination.address
            is Socks5Target.Ipv6 -> byteArrayOf(ATYP_IPV6) + destination.address
            is Socks5Target.Domain -> {
                val host = destination.hostOctets()
                byteArrayOf(ATYP_DOMAIN, host.size.toByte()) + host
            }
        }
        val port = target.port
        return byteArrayOf(VERSION_5, COMMAND_CONNECT, ZERO) +
            address +
            byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    private companion object {
        const val VERSION_5: Byte = 0x05
        const val AUTH_VERSION: Byte = 0x01
        const val ZERO: Byte = 0x00
        const val COMMAND_CONNECT: Byte = 0x01
        const val ATYP_IPV4: Byte = 0x01
        const val ATYP_DOMAIN: Byte = 0x03
        const val ATYP_IPV6: Byte = 0x04

        const val METHOD_NO_AUTH = 0x00
        const val METHOD_USER_PASS = 0x02
        const val METHOD_REFUSED = 0xFF
        const val AUTH_SUCCESS = 0x00
        const val CONNECT_SUCCEEDED = 0x00

        const val METHOD_SELECTION_LENGTH = 2
        const val AUTH_STATUS_LENGTH = 2
        const val CONNECT_REPLY_HEADER_LENGTH = 4
        const val IPV4_ADDRESS_LENGTH = 4
        const val IPV6_ADDRESS_LENGTH = 16
        const val PORT_LENGTH = 2

        val GREETING = byteArrayOf(
            VERSION_5,
            2,
            METHOD_NO_AUTH.toByte(),
            METHOD_USER_PASS.toByte(),
        )
    }
}

/**
 * Destination encoded in the SOCKS5 CONNECT request. Addresses and hosts are
 * deliberately excluded from [toString].
 */
sealed class Socks5Target {
    abstract val port: Int

    class Ipv4(address: ByteArray, override val port: Int) : Socks5Target() {
        val address: ByteArray = address.copyOf()

        init {
            require(this.address.size == 4) { "IPv4 address must be 4 bytes" }
            requirePort(port)
        }

        override fun toString(): String = "Socks5Target.Ipv4(port=$port)"
    }

    class Ipv6(address: ByteArray, override val port: Int) : Socks5Target() {
        val address: ByteArray = address.copyOf()

        init {
            require(this.address.size == 16) { "IPv6 address must be 16 bytes" }
            requirePort(port)
        }

        override fun toString(): String = "Socks5Target.Ipv6(port=$port)"
    }

    class Domain(host: String, override val port: Int) : Socks5Target() {
        val host: String = host
        private val octets = host.toByteArray(Charsets.UTF_8)

        init {
            require(octets.size in 1..255) { "domain must be 1..255 UTF-8 bytes" }
            requirePort(port)
        }

        internal fun hostOctets(): ByteArray = octets.copyOf()

        override fun toString(): String = "Socks5Target.Domain(port=$port)"
    }
}

/**
 * RFC 1929 username/password credential pair. [toString] is always redacted, and
 * the encoded request is only exposed to the handshake machine.
 */
class Socks5Credentials(username: String, password: String) {
    private val usernameOctets = username.toByteArray(Charsets.UTF_8)
    private val passwordOctets = password.toByteArray(Charsets.UTF_8)

    init {
        require(usernameOctets.size in 1..255) { "username must be 1..255 UTF-8 bytes" }
        require(passwordOctets.size in 1..255) { "password must be 1..255 UTF-8 bytes" }
    }

    internal fun authRequest(): ByteArray {
        val request = ByteArray(3 + usernameOctets.size + passwordOctets.size)
        request[0] = 0x01.toByte()
        request[1] = usernameOctets.size.toByte()
        usernameOctets.copyInto(request, 2)
        var offset = 2 + usernameOctets.size
        request[offset] = passwordOctets.size.toByte()
        offset += 1
        passwordOctets.copyInto(request, offset)
        return request
    }

    override fun toString(): String = "Socks5Credentials(redacted)"
}

private fun requirePort(port: Int) {
    require(port in 1..65535) { "port must be in 1..65535" }
}

private fun MutableList<Byte>.append(bytes: ByteArray) {
    for (byte in bytes) add(byte)
}

/**
 * Minimal growable FIFO of bytes. Every read is length-checked by the caller, so
 * arbitrary input cannot index outside the buffer.
 */
private class ByteQueue {
    private var data = ByteArray(0)
    private var head = 0

    val size: Int get() = data.size - head

    fun append(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        if (head > 0) {
            data = data.copyOfRange(head, data.size)
            head = 0
        }
        val previous = data
        data = ByteArray(previous.size + chunk.size)
        previous.copyInto(data)
        chunk.copyInto(data, previous.size)
    }

    fun peek(count: Int): ByteArray = data.copyOfRange(head, head + count)

    fun takeExact(count: Int): ByteArray? {
        if (size < count) return null
        val result = data.copyOfRange(head, head + count)
        head += count
        if (head == data.size) {
            data = ByteArray(0)
            head = 0
        }
        return result
    }

    fun clear() {
        data = ByteArray(0)
        head = 0
    }
}
