package org.evensteven.phone.sip

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import org.evensteven.phone.model.SignalingProxyType

/**
 * Retired reference implementation of a blocking SOCKS5 (+ optional TLS)
 * dialer for required signaling proxy accounts (issue #52). See the status
 * note below before considering any use.
 *
 * This is the socket layer the pure [Socks5Handshake] state machine and
 * [SignalingProxySpec] descriptor lacked: it opens a plain socket to the
 * proxy, drives RFC 1928/1929 to CONNECT the intended registrar, then —
 * for TLS transports — wraps the tunnel in TLS with SNI and HTTPS endpoint
 * identification bound to the caller's `tlsServerName` (the route host from
 * `SignalingRoute.Spec.tlsServerName`, never the proxy host). Any proxy
 * refusal, authentication failure, malformed/truncated reply, TLS failure
 * or hostname mismatch closes the socket and returns [Result.Failed]:
 * this dialer has no direct-connection fallback and never opens a socket
 * to the target except through the proxy.
 *
 * Blocking I/O: callers must not invoke [dial] on the Android main thread.
 * Pure JVM (`java.net`/`javax.net.ssl` only), so it is unit-testable with
 * loopback fake proxy/TLS servers. No credentials, proxy host or target
 * host appear in any result rendering.
 *
 * Handshake reads are byte-at-a-time on purpose: [Socks5Handshake] drops
 * bytes buffered past the CONNECT reply frame, so a bulk read could
 * swallow the first tunnel bytes. Handshakes are a few hundred bytes once
 * per tunnel; correctness wins over the negligible saving.
 *
 * Status (audit remainder 6, issue #52): RETIRED as a production component;
 * do not wire into either engine. The SOCKS5+TURN network plugin below
 * both engines (Go bridge in `tailscale-bridge`) now owns SOCKS dialing and
 * remote TLS verification in production, and the engines consume only its
 * loopback leg (see `SocksTurnRelayPolicy`). No production code calls this
 * dialer or its companion certificate classifier. The class is retained
 * deliberately because `Socks5TlsDialerTest` and
 * `Socks5TlsDialerClassificationTest` are the JVM regression proof for the
 * TLS-binding semantics the plugin implements in production (verified
 * tunnel establishment; auth-denied fail-closed with no registrar
 * connection; wrong-certificate and tlsServerName-mismatch fail-closed
 * with no application bytes ever sent; no direct fallback). Delete this
 * class only together with migrating that
 * coverage. (Supersedes the earlier scope note that both engines refused
 * proxy-required accounts pending engine consumption of a pre-dialed
 * socket: engines now admit plugin-loopback accounts without ever seeing
 * a dialed socket.)
 */
class Socks5TlsDialer(
    private val sslContext: SSLContext = SSLContext.getInstance("TLS").apply { init(null, null, null) },
    private val plainConnect: (host: String, port: Int, timeoutMs: Int) -> Socket = { host, port, timeoutMs ->
        Socket().apply { connect(InetSocketAddress(host, port), timeoutMs) }
    },
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val handshakeTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
) {

    enum class FailureCategory {
        /** Proxy spec was not SOCKS5, auth was required without credentials, or target was invalid. */
        InvalidRequest,

        /** TCP connect to the proxy itself failed. */
        ProxyConnectFailed,

        /** Proxy selected no acceptable method (0xFF) or an unknown method, or EOF is mapped below. */
        MethodRefused,

        /** Username/password authentication was refused or no credentials were supplied. */
        AuthenticationRefused,

        /** Proxy answered CONNECT with a non-zero REP code (see [Result.Failed.replyCode]). */
        ConnectRefused,

        /** Proxy reply was malformed (bad version/RSV/ATYP/length). */
        MalformedProxyReply,

        /** Proxy closed the connection before the handshake completed, or a phase timed out. */
        ProxyTruncated,

        /** Other I/O failure talking to the proxy during the handshake. */
        ProxyIoFailed,

        /** TLS handshake failed for a non-certificate reason. */
        TlsHandshakeFailed,

        /** Certificate chain or hostname verification against tlsServerName failed. */
        CertificateFailed,

        /** Peer certificate is expired (system clock may be wrong). */
        CertificateExpired,

        /** Peer certificate is not yet valid (system clock may be wrong). */
        CertificateNotYetValid,

        /** Umbrella alias for a certificate whose validity window does not contain now. */
        CertificateDateInvalid,
    }

    /** Pure wall-clock validity classification for a certificate window. */
    enum class CertificateValidity { VALID, EXPIRED, NOT_YET_VALID }

    sealed interface Result {
        /** Tunnel established; caller owns (and must close) [socket]. */
        class Established(val socket: Socket) : Result {
            override fun toString(): String = "Established"
        }

        /** Fail-closed outcome; category (and REP code where relevant) only, never hosts or credentials. */
        data class Failed(val category: FailureCategory, val replyCode: Int = 0) : Result
    }

    /**
     * Dial [targetHostBare]:[targetPort] through [proxy]. When [useTls],
     * verify the peer against [tlsServerName] (SNI + endpoint
     * identification); [tlsServerName] must come from the signaling-route
     * descriptor, never from the proxy spec.
     */
    fun dial(
        proxy: SignalingProxySpec,
        targetHostBare: String,
        targetPort: Int,
        tlsServerName: String,
        credentials: Socks5Credentials?,
        useTls: Boolean,
    ): Result {
        if (proxy.type != SignalingProxyType.SOCKS5) {
            return Result.Failed(FailureCategory.InvalidRequest)
        }
        if (proxy.authRequired && credentials == null) {
            return Result.Failed(FailureCategory.AuthenticationRefused)
        }
        if (targetPort !in 1..65535 || targetHostBare.isBlank()) {
            return Result.Failed(FailureCategory.InvalidRequest)
        }
        // Delegate target validity to the codec/SIP-route parser rules.
        if (Socks5Codec.encodeConnect(targetHostBare, targetPort) is Socks5Codec.EncodeResult.Failure) {
            return Result.Failed(FailureCategory.InvalidRequest)
        }
        val target = targetFor(targetHostBare, targetPort)
            ?: return Result.Failed(FailureCategory.InvalidRequest)

        val plain = try {
            plainConnect(proxy.hostBare, proxy.port, connectTimeoutMs)
        } catch (_: IOException) {
            return Result.Failed(FailureCategory.ProxyConnectFailed)
        } catch (_: IllegalArgumentException) {
            return Result.Failed(FailureCategory.InvalidRequest)
        }
        var handedOff = false
        try {
            plain.soTimeout = handshakeTimeoutMs
            when (val hs = runHandshake(plain, target, credentials)) {
                is HandshakeOutcome.Failed -> return hs.result
                HandshakeOutcome.Established -> Unit
            }
            val socket: Socket = if (useTls) {
                when (val tls = wrapTls(plain, targetPort, tlsServerName)) {
                    is TlsOutcome.Established -> tls.socket
                    is TlsOutcome.Failed -> return tls.result
                }
            } else {
                plain
            }
            handedOff = true
            return Result.Established(socket)
        } catch (_: IOException) {
            // Setup/handshake-write failures (soTimeout, stream acquisition,
            // initial greeting write) are fail-closed Results like every
            // other proxy failure — never an exception escaping dial().
            // The finally below still closes the plain socket.
            return Result.Failed(FailureCategory.ProxyIoFailed)
        } finally {
            if (!handedOff) {
                runCatching { plain.close() }
            }
        }
    }

    private sealed interface HandshakeOutcome {
        data object Established : HandshakeOutcome
        class Failed(val result: Result.Failed) : HandshakeOutcome
    }

    private fun runHandshake(
        socket: Socket,
        target: Socks5Target,
        credentials: Socks5Credentials?,
    ): HandshakeOutcome {
        val machine = Socks5Handshake(target, credentials)
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        machine.start().let { output.write(it); output.flush() }
        val one = ByteArray(1)
        while (true) {
            val read = try {
                input.read(one)
            } catch (_: SocketTimeoutException) {
                return HandshakeOutcome.Failed(Result.Failed(FailureCategory.ProxyTruncated))
            } catch (_: IOException) {
                return HandshakeOutcome.Failed(Result.Failed(FailureCategory.ProxyIoFailed))
            }
            if (read < 0) {
                val step = machine.onClose()
                return HandshakeOutcome.Failed(mapFailure(step.failureCategory))
            }
            if (read == 0) continue
            val step = machine.onBytes(one)
            step.nextBytesToSend?.let { bytes ->
                try {
                    output.write(bytes)
                    output.flush()
                } catch (_: IOException) {
                    return HandshakeOutcome.Failed(Result.Failed(FailureCategory.ProxyIoFailed))
                }
            }
            when (step.state) {
                Socks5Handshake.State.ESTABLISHED -> return HandshakeOutcome.Established
                Socks5Handshake.State.FAILED -> return HandshakeOutcome.Failed(mapFailure(step.failureCategory))
                else -> Unit
            }
        }
    }

    private fun mapFailure(category: Socks5Handshake.FailureCategory?): Result.Failed = when (category) {
        is Socks5Handshake.FailureCategory.ConnectRefused ->
            Result.Failed(FailureCategory.ConnectRefused, category.replyCode)
        Socks5Handshake.FailureCategory.MethodSelectionRefused ->
            Result.Failed(FailureCategory.MethodRefused)
        Socks5Handshake.FailureCategory.AuthenticationRefused ->
            Result.Failed(FailureCategory.AuthenticationRefused)
        Socks5Handshake.FailureCategory.Malformed ->
            Result.Failed(FailureCategory.MalformedProxyReply)
        Socks5Handshake.FailureCategory.Truncated, null ->
            Result.Failed(FailureCategory.ProxyTruncated)
    }

    private sealed interface TlsOutcome {
        class Established(val socket: Socket) : TlsOutcome
        class Failed(val result: Result.Failed) : TlsOutcome
    }

    /**
     * TLS-wrap [plain] with verification bound to [tlsServerName]: SNI when
     * it is a DNS name, HTTPS endpoint identification always (covers DNS
     * and IP SANs). Closes the wrapped socket on any failure; certificate
     * subjects surface as [FailureCategory.CertificateFailed].
     *
     * The peer-host argument to the layered-socket factory is
     * [tlsServerName] itself (naming only — [plain] is already connected
     * through the proxy): JSSE/Conscrypt bind endpoint identification to
     * the peer host (with an SNI-first fallback on some stacks), so passing
     * the CONNECT target here would silently verify against the wrong name
     * whenever a caller legitimately differs the two. Verification must be
     * against the intended TLS server name by construction.
     */
    private fun wrapTls(plain: Socket, peerPort: Int, tlsServerName: String): TlsOutcome {
        val wrapped = try {
            (sslContext.socketFactory.createSocket(plain, tlsServerName, peerPort, true) as SSLSocket)
        } catch (_: IOException) {
            return TlsOutcome.Failed(Result.Failed(FailureCategory.TlsHandshakeFailed))
        }
        try {
            val params = wrapped.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            if (SignalingRoute.hostClass(tlsServerName) == "fqdn" ||
                tlsServerName.equals("localhost", ignoreCase = true)
            ) {
                // SNI requires a DNS name; IP-literal server names get
                // endpoint identification against the IP SAN instead.
                params.serverNames = listOf(SNIHostName(tlsServerName))
            }
            wrapped.sslParameters = params
            wrapped.startHandshake()
            return TlsOutcome.Established(wrapped)
        } catch (e: SSLException) {
            val category = if (hasCertificateCause(e)) {
                classifyCertificateDateCause(e)
            } else {
                FailureCategory.TlsHandshakeFailed
            }
            runCatching { wrapped.close() }
            return TlsOutcome.Failed(Result.Failed(category))
        } catch (_: IOException) {
            runCatching { wrapped.close() }
            return TlsOutcome.Failed(Result.Failed(FailureCategory.TlsHandshakeFailed))
        } catch (_: IllegalArgumentException) {
            runCatching { wrapped.close() }
            return TlsOutcome.Failed(Result.Failed(FailureCategory.TlsHandshakeFailed))
        }
    }

    private fun hasCertificateCause(e: Throwable): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is CertificateException) return true
            cause = cause.cause
        }
        return false
    }

    /**
     * Maps a TLS failure whose chain contains a [CertificateException] to a
     * date-specific category when the exception/message indicates the peer
     * certificate is expired or not yet valid (the "phone's date is wrong"
     * case); otherwise keeps the generic [FailureCategory.CertificateFailed].
     * Never weakens verification: every input still fails closed.
     */
    private fun classifyCertificateDateCause(e: Throwable): FailureCategory {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is java.security.cert.CertificateExpiredException ->
                    return FailureCategory.CertificateExpired
                is java.security.cert.CertificateNotYetValidException ->
                    return FailureCategory.CertificateNotYetValid
            }
            val msg = cause.message?.lowercase().orEmpty()
            if (msg.contains("not yet valid") || msg.contains("not valid until") ||
                msg.contains("before ") || msg.contains("notbefore")
            ) {
                return FailureCategory.CertificateNotYetValid
            }
            if (msg.contains("expired") || msg.contains("after ") ||
                msg.contains("notafter")
            ) {
                return FailureCategory.CertificateExpired
            }
            cause = cause.cause
        }
        // A certificate exception with no date signal stays generic.
        return FailureCategory.CertificateFailed
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Int = 10_000

        /**
         * Public seam for tests: classify a TLS failure throwable into a
         * [FailureCategory]. Returns [FailureCategory.CertificateFailed] for a
         * non-date certificate problem, [FailureCategory.TlsHandshakeFailed]
         * when no certificate cause is present, and [FailureCategory.CertificateExpired] /
         * [FailureCategory.CertificateNotYetValid] for clock-skew failures.
         */
        fun classifyCertificateFailure(throwable: Throwable?): FailureCategory {
            if (throwable == null) return FailureCategory.TlsHandshakeFailed
            var cause: Throwable? = throwable
            var hasCert = false
            while (cause != null) {
                if (cause is CertificateException) hasCert = true
                cause = cause.cause
            }
            if (!hasCert) {
                // Still allow message-based detection for bare SSLException text.
                val msg = throwable.message?.lowercase().orEmpty()
                if (msg.contains("expired")) return FailureCategory.CertificateExpired
                if (msg.contains("not yet valid")) return FailureCategory.CertificateNotYetValid
                return FailureCategory.TlsHandshakeFailed
            }
            return classifyCertificateDateCausePrivate(throwable)
        }

        private fun classifyCertificateDateCausePrivate(e: Throwable): FailureCategory {
            var cause: Throwable? = e
            while (cause != null) {
                when (cause) {
                    is java.security.cert.CertificateExpiredException ->
                        return FailureCategory.CertificateExpired
                    is java.security.cert.CertificateNotYetValidException ->
                        return FailureCategory.CertificateNotYetValid
                }
                val msg = cause.message?.lowercase().orEmpty()
                if (msg.contains("not yet valid") || msg.contains("not valid until")) {
                    return FailureCategory.CertificateNotYetValid
                }
                if (msg.contains("expired")) {
                    return FailureCategory.CertificateExpired
                }
                cause = cause.cause
            }
            return FailureCategory.CertificateFailed
        }

        /** Alias kept for callers/tests that prefer a shorter name. */
        fun classify(throwable: Throwable?): FailureCategory = classifyCertificateFailure(throwable)

        /** Alias. */
        fun certificateFailureCategory(throwable: Throwable?): FailureCategory =
            classifyCertificateFailure(throwable)

        /** True when [throwable] indicates an expired/not-yet-valid certificate. */
        fun isCertificateDateFailure(throwable: Throwable?): Boolean =
            classifyCertificateFailure(throwable) == FailureCategory.CertificateExpired ||
                classifyCertificateFailure(throwable) == FailureCategory.CertificateNotYetValid

        fun classifyCertificateValidity(
            notBeforeMillis: Long,
            notAfterMillis: Long,
            nowMillis: Long,
        ): CertificateValidity = when {
            nowMillis < notBeforeMillis -> CertificateValidity.NOT_YET_VALID
            nowMillis > notAfterMillis -> CertificateValidity.EXPIRED
            else -> CertificateValidity.VALID
        }
    }

    /**
     * Build the handshake target without DNS: IPv4 octets and IPv6 groups
     * are parsed from literals only (validity already delegated to
     * [Socks5Codec.encodeConnect] above), anything else is a domain target
     * the proxy resolves.
     */
    private fun targetFor(hostBare: String, port: Int): Socks5Target? {
        val host = hostBare.trim().removeSurrounding("[", "]")
        return when {
            ':' in host -> {
                val packed = packIpv6Literal(host) ?: return null
                Socks5Target.Ipv6(packed, port)
            }
            SignalingRoute.hostClass(host) == "ipv4" || host.startsWith("127.") -> {
                val parts = host.split(".")
                if (parts.size != 4) return null
                val bytes = ByteArray(4) { index ->
                    parts[index].toIntOrNull()?.takeIf { it in 0..255 }?.toByte() ?: return null
                }
                Socks5Target.Ipv4(bytes, port)
            }
            else -> Socks5Target.Domain(host, port)
        }
    }

    private fun packIpv6Literal(host: String): ByteArray? {
        // Literal-only parse via InetAddress is safe here (hostClass already
        // restricted the alphabet, and a literal never triggers DNS), but
        // avoid any resolver call for clarity: reuse the codec's rules by
        // requiring its CONNECT encoding to have succeeded (done in dial).
        val address = runCatching { java.net.InetAddress.getByName(host).address }.getOrNull() ?: return null
        return address.takeIf { it.size == 16 }
    }

}
