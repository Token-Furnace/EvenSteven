package org.evensteven.phone.report

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** PEM parsing and one real TLS connection on this machine. The JDK's keytool makes every key when the test runs. */
class ReportClientCertificateTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val password = "throwaway".toCharArray()
    private lateinit var serverStore: KeyStore
    private lateinit var clientStore: KeyStore
    private lateinit var server: HttpsServer
    private val threads = Executors.newCachedThreadPool()
    private var answer: (HttpExchange) -> Unit = {}

    @Before
    fun startServer() {
        serverStore = newKey("server", "EC")
        clientStore = newKey("client", "EC")
        val tls = SSLContext.getInstance("TLS").apply {
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(serverStore, password) }
            init(keys.keyManagers, trusting(clientStore), null)
        }
        server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = object : HttpsConfigurator(tls) {
            override fun configure(params: HttpsParameters) {
                params.setSSLParameters(tls.defaultSSLParameters.apply { needClientAuth = true })
            }
        }
        server.executor = threads
        server.createContext("/") { answer(it) }
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
        threads.shutdownNow()
    }

    @Test
    fun showsTheCertificateAndPassesOnHeadersAndBody() {
        val seen = mutableListOf<String>()
        answer = {
            seen += listOf(it.requestMethod, it.requestURI.path, it.requestHeaders.getFirst("X-ES-Challenge"), String(it.requestBody.readBytes()))
            reply(it, 201, "stored")
        }
        val result = transport().post("/v1/reports", mapOf("X-ES-Challenge" to "c"), "body".toByteArray())
        assertEquals(201, result.status)
        assertEquals("stored", result.body)
        assertEquals(listOf("POST", "/v1/reports", "c", "body"), seen)
    }

    @Test
    fun returnsErrorsAndRedirectsWithoutFollowingThem() {
        var calls = 0
        answer = { calls++; it.responseHeaders.add("Location", "/elsewhere"); reply(it, 307, "") }
        assertEquals(307, transport().post("/v1/challenge", emptyMap(), ByteArray(0)).status)
        assertEquals(1, calls)
        answer = { reply(it, 429, "limit") }
        assertEquals("limit", transport().post("/v1/challenge", emptyMap(), ByteArray(0)).body)
    }

    @Test
    fun aSilentServerTimesOutAfterSendingAndAClosedPortBefore() {
        answer = { Thread.sleep(5_000) }
        val lost = assertThrows(IOException::class.java) { transport(300).post("/v1/reports", emptyMap(), ByteArray(1)) }
        assertTrue(lost !is NotConnectedException)
        val port = server.address.port
        server.stop(0)
        assertThrows(NotConnectedException::class.java) { transport(300, port).post("/v1/reports", emptyMap(), ByteArray(1)) }
    }

    @Test
    fun aBuildWithoutTheCertificateHasNoIntakeAndSoNoSendButton() {
        assertNull(ReportIntake.from { throw FileNotFoundException(it) })
        assertNotNull(ReportIntake.from { pem(clientStore).byteInputStream() })
    }

    @Test
    fun readsRsaToo() {
        ReportClientCertificate.parse(pem(newKey("rsa", "RSA")))
    }

    @Test
    fun refusesIncompletePem() {
        val pem = pem(clientStore)
        val certificateOnly = pem.substringBefore("-----BEGIN PRIVATE KEY-----")
        for (bad in listOf("", certificateOnly, pem.removePrefix(certificateOnly), pem.replace("PRIVATE KEY", "ENCRYPTED PRIVATE KEY"))) {
            assertThrows(IllegalArgumentException::class.java) { ReportClientCertificate.parse(bad) }
        }
    }

    private fun transport(timeoutMs: Int = 10_000, port: Int = server.address.port) = HttpsReportTransport(
        "https://127.0.0.1:$port",
        ReportClientCertificate.parse(pem(clientStore)).socketFactory(trusting(serverStore)),
        timeoutMs,
    )

    private fun reply(exchange: HttpExchange, status: Int, body: String) {
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.length.toLong())
        if (body.isNotEmpty()) exchange.responseBody.write(body.toByteArray())
        exchange.close()
    }

    private fun trusting(store: KeyStore) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("peer", store.getCertificate("key")) })
    }.trustManagers

    private fun pem(store: KeyStore): String {
        fun block(label: String, der: ByteArray) =
            "-----BEGIN $label-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)}\n-----END $label-----\n"
        return block("CERTIFICATE", store.getCertificate("key").encoded) + block("PRIVATE KEY", store.getKey("key", password).encoded)
    }

    private fun newKey(name: String, algorithm: String): KeyStore {
        val file = File(temp.root, "$name.p12")
        val keytool = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "key", "-keyalg", algorithm,
            "-dname", "CN=$name", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12",
            "-keystore", file.path, "-storepass", String(password),
        ).redirectErrorStream(true).start()
        val output = keytool.inputStream.bufferedReader().readText()
        assertEquals(output, 0, keytool.waitFor())
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password) } }
    }
}
