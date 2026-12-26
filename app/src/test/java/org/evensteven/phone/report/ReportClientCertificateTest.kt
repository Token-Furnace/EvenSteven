package org.evensteven.phone.report

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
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
    private lateinit var server: SSLServerSocket
    private var acceptor: Thread? = null
    private val threads = Executors.newCachedThreadPool()
    private val seen = CopyOnWriteArrayList<Request>()

    @Volatile
    private var answer: () -> String = { "" }

    private class Request(val line: String, val headers: List<String>, val body: String)

    @Before
    fun startServer() {
        serverStore = newKey("server", "EC")
        clientStore = newKey("client", "EC")
        val tls = SSLContext.getInstance("TLS").apply {
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(serverStore, password) }
            init(keys.keyManagers, trusting(clientStore), null)
        }
        server = tls.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        server.needClientAuth = true
        acceptor = Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                threads.execute { runCatching { socket.use(::serve) } }
            }
        }.apply { isDaemon = true; start() }
    }

    /** One request per connection, which is all these tests need. */
    private fun serve(socket: Socket) {
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
        val lines = head.trim().lines()
        val length = lines.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(":").trim().toInt()
        val body = String(ByteArray(length) { input.read().toByte() })
        seen += Request(lines.first(), lines.drop(1), body)
        socket.getOutputStream().run { write(answer().toByteArray()); flush() }
    }

    @After
    fun stopServer() {
        server.close()
        acceptor?.join(2_000)
        threads.shutdownNow()
    }

    @Test
    fun showsTheCertificateAndPassesOnHeadersAndBody() {
        answer = { reply(201, "stored") }
        val result = transport().post("/v1/reports", mapOf("X-ES-Challenge" to "c"), "body".toByteArray())
        assertEquals(201, result.status)
        assertEquals("stored", result.body)
        val request = seen.single()
        assertEquals("POST /v1/reports HTTP/1.1", request.line)
        assertTrue("X-ES-Challenge: c" in request.headers)
        assertEquals("body", request.body)
    }

    @Test
    fun returnsErrorsAndRedirectsWithoutFollowingThem() {
        answer = { reply(307, "", "Location: /elsewhere") }
        assertEquals(307, transport().post("/v1/challenge", emptyMap(), ByteArray(0)).status)
        assertEquals(1, seen.size)
        answer = { reply(429, "limit") }
        assertEquals("limit", transport().post("/v1/challenge", emptyMap(), ByteArray(0)).body)
    }

    @Test
    fun aLostAnswerIsNotSentAgainAndAClosedPortCountsAsNotConnected() {
        val body = "body".toByteArray()
        answer = { "" } // closes the connection without an answer
        val lost = assertThrows(IOException::class.java) { transport().post("/v1/reports", emptyMap(), body) }
        assertTrue(lost !is NotConnectedException)
        assertEquals(1, seen.size)
        answer = { Thread.sleep(5_000); "" }
        val late = assertThrows(IOException::class.java) { transport(1_000).post("/v1/reports", emptyMap(), body) }
        assertTrue(late !is NotConnectedException)
        assertEquals(2, seen.size)
        val port = server.localPort
        server.close()
        acceptor?.join(10_000) // until then one more request could still be answered
        assertThrows(NotConnectedException::class.java) { transport(1_000, port).post("/v1/reports", emptyMap(), body) }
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

    private fun transport(timeoutMs: Int = 10_000, port: Int = server.localPort) = HttpsReportTransport(
        "https://127.0.0.1:$port",
        ReportClientCertificate.parse(pem(clientStore)).socketFactory(trusting(serverStore)),
        timeoutMs,
    )

    private fun reply(status: Int, body: String, vararg headers: String) =
        (listOf("HTTP/1.1 $status x", "Content-Length: ${body.length}", "Connection: close") + headers).joinToString("\r\n") + "\r\n\r\n$body"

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
