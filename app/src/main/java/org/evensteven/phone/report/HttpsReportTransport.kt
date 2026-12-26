package org.evensteven.phone.report

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** Issue #828: one HTTPS request per call, with time limits and without redirects. */
class HttpsReportTransport(
    private val address: String,
    private val sockets: SSLSocketFactory,
    private val timeoutMs: Int = 20_000,
) : ReportTransport {

    override fun post(path: String, headers: Map<String, String>, body: ByteArray): ReportAnswer {
        val connection = URL(address + path).openConnection() as HttpsURLConnection
        try {
            connection.sslSocketFactory = sockets
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            // A fixed length also stops the platform from silently sending the body a second time.
            connection.setFixedLengthStreamingMode(body.size)
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            try {
                connection.connect()
            } catch (e: IOException) {
                throw NotConnectedException(e)
            }
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            return ReportAnswer(status, stream?.use { readStart(it) }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    /** Our answers are far below this limit; a longer one is not ours and will not parse. */
    private fun readStart(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1_024)
        while (out.size() < MAX_ANSWER_BYTES) {
            val count = stream.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return String(out.toByteArray())
    }

    private companion object {
        const val MAX_ANSWER_BYTES = 8_192
    }
}
