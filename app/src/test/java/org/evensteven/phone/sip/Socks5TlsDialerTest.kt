package org.evensteven.phone.sip

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.SignalingProxyType

/**
 * Loopback proof for [Socks5TlsDialer] (issue #52): a fake SOCKS5 proxy in
 * front of a fake TLS registrar. Synthetic hosts only (`*.example`),
 * synthetic self-signed certs in the `socks5tls` .p12 fixtures (password
 * `socks5testpass`, test-only). Asserts the proxy carried a verified TLS
 * tunnel, and that auth refusal / bad certificate / proxy disconnect all
 * fail closed with no direct connection to the registrar.
 */
class Socks5TlsDialerTest {

    // ------------------------------------------------------------ fixtures

    private fun keyStore(name: String): KeyStore {
        val ks = KeyStore.getInstance("PKCS12")
        Socks5TlsDialerTest::class.java.getResourceAsStream("/org/evensteven/phone/sip/socks5tls/$name")
            ?.use { ks.load(it, STORE_PASS.toCharArray()) }
            ?: error("missing test keystore $name")
        return ks
    }

    private fun clientContext(vararg trustNames: String): SSLContext {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        val merged = KeyStore.getInstance("PKCS12").apply { load(null, STORE_PASS.toCharArray()) }
        trustNames.forEach { name ->
            keyStore(name).aliases().toList().forEach { alias ->
                merged.setCertificateEntry("$name-$alias", keyStore(name).getCertificate(alias))
            }
        }
        tmf.init(merged)
        return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    }

    /** Fake TLS registrar: accepts one handshake, echoes `pong:<bytes>`. */
    private class FakeTlsRegistrar(name: String) : AutoCloseable {
        val accepted = AtomicInteger(0)
        val received = CopyOnWriteArrayList<ByteArray>()
        private val server: SSLServerSocket =
            (serverCtx(name).serverSocketFactory.createServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
                as SSLServerSocket)
        val port: Int = server.localPort
        private val thread = Thread {
            try {
                val sock = server.accept() as SSLSocket
                accepted.incrementAndGet()
                sock.startHandshake()
                val buf = ByteArray(1024)
                val n = sock.inputStream.read(buf)
                if (n > 0) {
                    val data = buf.copyOf(n)
                    received.add(data)
                    sock.outputStream.write("pong:".toByteArray() + data)
                    sock.outputStream.flush()
                }
                Thread.sleep(50)
                sock.close()
            } catch (_: Exception) {
                // Handshake failures in negative tests land here.
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            runCatching { server.close() }
            thread.join(2_000)
        }

        companion object {
            private fun serverCtx(name: String): SSLContext {
                val ks = KeyStore.getInstance("PKCS12")
                Socks5TlsDialerTest::class.java.getResourceAsStream(
                    "/org/evensteven/phone/sip/socks5tls/$name"
                )?.use { ks.load(it, STORE_PASS.toCharArray()) } ?: error("missing $name")
                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                kmf.init(ks, STORE_PASS.toCharArray())
                return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
            }
        }
    }

    /** Fake SOCKS5 proxy relaying to a fixed loopback upstream. */
    private class FakeSocksProxy(
        private val upstreamPort: Int,
        private val mode: Mode,
    ) : AutoCloseable {
        enum class Mode { ACCEPT_USERPASS, DENY_AUTH, CLOSE_AFTER_GREETING, REFUSE_CONNECT }

        val connectTargets = CopyOnWriteArrayList<Pair<String, Int>>()
        val relayedBytes = AtomicInteger(0)
        private val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val port: Int = server.localPort
        private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }

        init {
            Thread {
                try {
                    while (!server.isClosed) {
                        val client = server.accept()
                        pool.execute { handle(client) }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
        }

        private fun handle(client: Socket) {
            client.use { c ->
                val input = c.inputStream
                val output = c.outputStream
                // Greeting: VER, NMETHODS, methods...
                val ver = input.read(); if (ver != 5) return
                val nMethods = input.read(); if (nMethods < 0) return
                repeat(nMethods) { input.read() }
                if (mode == Mode.CLOSE_AFTER_GREETING) return
                if (mode == Mode.DENY_AUTH) {
                    output.write(byteArrayOf(5, 2)); output.flush()
                    val aver = input.read(); if (aver != 1) return
                    val ulen = input.read(); repeat(ulen) { input.read() }
                    val plen = input.read(); repeat(plen) { input.read() }
                    output.write(byteArrayOf(1, 1)); output.flush() // auth failure
                    return
                }
                output.write(byteArrayOf(5, 2)); output.flush()
                // RFC1929 auth: accept only EXPECTED_USER/EXPECTED_PASS.
                val aver = input.read(); if (aver != 1) return
                val ulen = input.read()
                val user = ByteArray(ulen).also { readFully(input, it) }
                val plen = input.read()
                val pass = ByteArray(plen).also { readFully(input, it) }
                val ok = user.toString(Charsets.UTF_8) == EXPECTED_USER &&
                    pass.toString(Charsets.UTF_8) == EXPECTED_PASS
                output.write(byteArrayOf(1, if (ok) 0 else 1)); output.flush()
                if (!ok) return
                // CONNECT request.
                val head = ByteArray(4).also { readFully(input, it) }
                if (head[0].toInt() != 5 || head[1].toInt() != 1) return
                val host: String
                val atyp = head[3].toInt() and 0xFF
                when (atyp) {
                    3 -> {
                        val len = input.read()
                        host = ByteArray(len).also { readFully(input, it) }.toString(Charsets.UTF_8)
                    }
                    1 -> {
                        val b = ByteArray(4).also { readFully(input, it) }
                        host = b.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    }
                    else -> return
                }
                val portBytes = ByteArray(2).also { readFully(input, it) }
                val dstPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                connectTargets.add(host to dstPort)
                if (mode == Mode.REFUSE_CONNECT) {
                    output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)); output.flush()
                    return
                }
                val upstream = Socket().apply {
                    connect(InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), upstreamPort), 5_000)
                }
                upstream.use { up ->
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)); output.flush()
                    val t1 = Thread { pump(c.getInputStream(), up.getOutputStream()) }
                    val t2 = Thread { pump(up.getInputStream(), c.getOutputStream()) }
                    t1.start(); t2.start()
                    t1.join(10_000); t2.join(10_000)
                    runCatching { c.close() }; runCatching { up.close() }
                }
            }
        }

        private fun pump(input: InputStream, output: OutputStream) {
            try {
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    relayedBytes.addAndGet(n)
                    output.write(buf, 0, n); output.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { output.flush() }
            }
        }

        private fun readFully(input: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) return
                off += n
            }
        }

        override fun close() {
            runCatching { server.close() }
            pool.shutdownNow()
        }

        companion object {
            const val EXPECTED_USER = "socks-user"
            const val EXPECTED_PASS = "socks-pass-synthetic"
        }
    }

    private fun dialer(trusting: String): Socks5TlsDialer =
        Socks5TlsDialer(sslContext = clientContext(trusting), handshakeTimeoutMs = 5_000, connectTimeoutMs = 5_000)

    private fun spec(proxyPort: Int) = SignalingProxySpec(
        type = SignalingProxyType.SOCKS5,
        hostBare = "127.0.0.1",
        port = proxyPort,
        username = FakeSocksProxy.EXPECTED_USER,
        authRequired = true,
    )

    private fun credentials() = Socks5Credentials(FakeSocksProxy.EXPECTED_USER, FakeSocksProxy.EXPECTED_PASS)

    // ------------------------------------------------------------ tests

    @Test(timeout = 20_000)
    fun verifiedTlsRegistrationBytesFlowThroughProxy() {
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.ACCEPT_USERPASS).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    proxy = spec(proxy.port),
                    targetHostBare = "registrar.example",
                    targetPort = registrar.port,
                    tlsServerName = "registrar.example",
                    credentials = credentials(),
                    useTls = true,
                )
                val established = result as Socks5TlsDialer.Result.Established
                established.socket.getOutputStream().write(REGISTER_BYTES)
                established.socket.getOutputStream().flush()
                val reply = ByteArray(5 + REGISTER_BYTES.size)
                var read = 0
                val input = established.socket.inputStream
                while (read < reply.size) {
                    val n = input.read(reply, read, reply.size - read)
                    if (n < 0) break
                    read += n
                }
                established.socket.close()
                assertEquals("pong:" + REGISTER_BYTES.toString(Charsets.UTF_8), reply.copyOf(read).toString(Charsets.UTF_8))
                // Proxy CONNECTed the intended registrar (not the proxy host as TLS name),
                // and relayed bytes both ways; registrar saw the app bytes via the proxy.
                assertEquals(listOf("registrar.example" to registrar.port), proxy.connectTargets.toList())
                assertTrue("relayed=${proxy.relayedBytes.get()}", proxy.relayedBytes.get() > REGISTER_BYTES.size)
                assertEquals(REGISTER_BYTES.toString(Charsets.UTF_8), registrar.received.single().toString(Charsets.UTF_8))
                assertEquals(1, registrar.accepted.get())
                // No credential/host leakage in renderings.
                assertFalse(established.toString().contains(FakeSocksProxy.EXPECTED_PASS))
                assertFalse(established.toString().contains("registrar.example"))
            }
        }
    }

    @Test(timeout = 20_000)
    fun deniedAuthFailsClosedWithNoRegistrarConnection() {
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.DENY_AUTH).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    spec(proxy.port), "registrar.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.AuthenticationRefused, failed.category)
                assertEquals(0, registrar.accepted.get())
                assertTrue(proxy.connectTargets.isEmpty())
                assertFalse(failed.toString().contains(FakeSocksProxy.EXPECTED_PASS))
                assertFalse(failed.toString().contains("registrar.example"))
            }
        }
    }

    @Test(timeout = 20_000)
    fun proxyDisconnectDuringHandshakeFailsClosed() {
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.CLOSE_AFTER_GREETING).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    spec(proxy.port), "registrar.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.ProxyTruncated, failed.category)
                assertEquals(0, registrar.accepted.get())
            }
        }
    }

    @Test(timeout = 20_000)
    fun connectRefusalCarriesReplyCodeAndFailsClosed() {
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.REFUSE_CONNECT).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    spec(proxy.port), "registrar.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.ConnectRefused, failed.category)
                assertEquals(5, failed.replyCode)
                assertEquals(0, registrar.accepted.get())
            }
        }
    }

    @Test(timeout = 20_000)
    fun wrongCertificateFailsClosedAndSendsNoAppBytes() {
        // Registrar presents a valid cert for other.example; the client
        // trusts both certs but verifies against registrar.example.
        FakeTlsRegistrar("tls-other.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.ACCEPT_USERPASS).use { proxy ->
                val dialer = Socks5TlsDialer(
                    sslContext = clientContext("tls-registrar.p12", "tls-other.p12"),
                    handshakeTimeoutMs = 5_000, connectTimeoutMs = 5_000,
                )
                val result = dialer.dial(
                    spec(proxy.port), "registrar.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.CertificateFailed, failed.category)
                // Handshake reached the registrar via the proxy, but no app
                // bytes were ever sent over the unverified tunnel.
                assertEquals(listOf("registrar.example" to registrar.port), proxy.connectTargets.toList())
                assertTrue(registrar.received.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun tlsServerNameMismatchFailsEvenWhenTargetNameCertValid() {
        // Checker finding (139-deepseek): verification must bind to
        // tlsServerName, not the CONNECT target. Target other.example has
        // a valid trusted cert, but tlsServerName=registrar.example must
        // still fail closed.
        FakeTlsRegistrar("tls-other.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.ACCEPT_USERPASS).use { proxy ->
                val dialer = Socks5TlsDialer(
                    sslContext = clientContext("tls-registrar.p12", "tls-other.p12"),
                    handshakeTimeoutMs = 5_000, connectTimeoutMs = 5_000,
                )
                val result = dialer.dial(
                    spec(proxy.port), "other.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.CertificateFailed, failed.category)
                assertTrue(registrar.received.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun tlsServerNameGovernsVerificationWhenTargetDiffers() {
        // Inverse: CONNECT target name differs, but the peer presents a
        // cert valid for tlsServerName — verification against
        // tlsServerName establishes the tunnel.
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.ACCEPT_USERPASS).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    spec(proxy.port), "wrong.example", registrar.port,
                    "registrar.example", credentials(), useTls = true,
                )
                val established = result as Socks5TlsDialer.Result.Established
                established.socket.getOutputStream().write(REGISTER_BYTES)
                established.socket.getOutputStream().flush()
                val reply = ByteArray(5 + REGISTER_BYTES.size)
                var read = 0
                val input = established.socket.inputStream
                while (read < reply.size) {
                    val n = input.read(reply, read, reply.size - read)
                    if (n < 0) break
                    read += n
                }
                established.socket.close()
                assertEquals("pong:" + REGISTER_BYTES.toString(Charsets.UTF_8), reply.copyOf(read).toString(Charsets.UTF_8))
                assertEquals(listOf("wrong.example" to registrar.port), proxy.connectTargets.toList())
            }
        }
    }

    @Test(timeout = 20_000)
    fun setupIoFailureReturnsFailedInsteadOfThrowing() {
        // Checker finding (139-deepseek): an IOException acquiring the
        // handshake streams (proxy reset before greeting) must surface as
        // Result.Failed(ProxyIoFailed), never escape dial(), and the
        // socket must be closed.
        class ExplodingSocket : Socket() {
            var closedFlag = false
            override fun getOutputStream(): java.io.OutputStream =
                throw java.io.IOException("synthetic reset")
            override fun close() {
                closedFlag = true
                super.close()
            }
        }
        val socket = ExplodingSocket()
        val dialer = Socks5TlsDialer(
            sslContext = clientContext("tls-registrar.p12"),
            plainConnect = { _, _, _ -> socket },
            handshakeTimeoutMs = 5_000, connectTimeoutMs = 5_000,
        )
        val result = dialer.dial(
            spec(1080), "registrar.example", 5061,
            "registrar.example", credentials(), useTls = true,
        )
        val failed = result as Socks5TlsDialer.Result.Failed
        assertEquals(Socks5TlsDialer.FailureCategory.ProxyIoFailed, failed.category)
        assertTrue(socket.closedFlag)
        assertFalse(failed.toString().contains("synthetic"))
    }

    @Test(timeout = 20_000)
    fun authRequiredWithoutCredentialsNeverDials() {
        FakeTlsRegistrar("tls-registrar.p12").use { registrar ->
            FakeSocksProxy(registrar.port, FakeSocksProxy.Mode.ACCEPT_USERPASS).use { proxy ->
                val result = dialer("tls-registrar.p12").dial(
                    spec(proxy.port), "registrar.example", registrar.port,
                    "registrar.example", credentials = null, useTls = true,
                )
                val failed = result as Socks5TlsDialer.Result.Failed
                assertEquals(Socks5TlsDialer.FailureCategory.AuthenticationRefused, failed.category)
                assertEquals(0, registrar.accepted.get())
                assertTrue(proxy.connectTargets.isEmpty())
            }
        }
    }

    private companion object {
        const val STORE_PASS = "socks5testpass"
        val REGISTER_BYTES = "REGISTER synthetic-dialog".toByteArray(Charsets.UTF_8)
    }
}
