package org.evensteven.phone.simcap.adb

import org.conscrypt.Conscrypt
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.Provider
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLS 1.3 client for adbd. Uses the Conscrypt build bundled with the app
 * (org.conscrypt:conscrypt-android, Apache-2.0) because the platform copy is a
 * hidden API: `exportKeyingMaterial` (needed by the pairing password) fails with
 * NoSuchMethodException on Android 14+ via reflection (reported by CallVault's
 * build file; also the reason libadb-android depends on Conscrypt).
 * adbd presents a self-signed certificate it generated, so the server
 * certificate is deliberately not verified (AOSP does the same:
 * pairing_connection.cpp "Allow any peer certificate"); the endpoint is the
 * handset's own loopback and authentication is the paired client certificate.
 */
class ConscryptTls(private val identity: AdbKeyStore.Identity) {
    private val provider: Provider by lazy { Conscrypt.newProvider() }

    private val keyManager = object : X509ExtendedKeyManager() {
        override fun getClientAliases(t: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = ALIAS
        override fun getServerAliases(t: String?, i: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(t: String?, i: Array<out Principal>?, s: Socket?): String? = null
        override fun getCertificateChain(a: String?) = arrayOf<X509Certificate>(identity.certificate)
        override fun getPrivateKey(a: String?): PrivateKey = identity.keyPair.private
    }
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
        override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
        override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
    }

    private fun context(): SSLContext = SSLContext.getInstance("TLSv1.3", provider).apply {
        init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustAll), null)
    }

    fun wrap(plain: Socket, host: String, port: Int): SSLSocket {
        val s = context().socketFactory.createSocket(plain, host, port, true) as SSLSocket
        s.useClientMode = true
        s.enabledProtocols = arrayOf("TLSv1.3")
        s.startHandshake()
        return s
    }

    fun channel(ssl: SSLSocket) = object : PairingChannel {
        override val input: InputStream get() = ssl.inputStream
        override val output: OutputStream get() = ssl.outputStream
        override fun exportKeyingMaterial(label: String, length: Int): ByteArray =
            Conscrypt.exportKeyingMaterial(ssl, label, null, length)
    }

    companion object { private const val ALIAS = "adb" }
}

/** [AdbTransport] over a loopback socket that upgrades to TLS on A_STLS. */
class SocketAdbTransport(private val host: String, private val port: Int, private val tls: ConscryptTls,
                         connectTimeoutMs: Int = 5000) : AdbTransport {
    private var socket: Socket = Socket().apply { connect(InetSocketAddress(host, port), connectTimeoutMs); tcpNoDelay = true }
    override var input: InputStream = socket.getInputStream()
    override var output: OutputStream = socket.getOutputStream()

    override fun upgradeToTls() {
        val ssl = tls.wrap(socket, host, port)
        socket = ssl; input = ssl.inputStream; output = ssl.outputStream
    }

    override fun close() { runCatching { socket.close() } }
}
