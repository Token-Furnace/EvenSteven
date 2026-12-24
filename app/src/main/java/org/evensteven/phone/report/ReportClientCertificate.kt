package org.evensteven.phone.report

import java.io.FileNotFoundException
import java.io.InputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Issue #828: the TLS client certificate the report intake asks for.
 *
 * It is a filter, not proof. It ships inside the APK, so anyone can extract it;
 * it only keeps scanners away from the intake. Nothing may rely on it to
 * recognize a genuine app. It is added at build time (docs/RELEASING.md, section
 * 9) and is not in the source tree. Builds without it have no Send button.
 */
class ReportClientCertificate private constructor(
    private val certificate: X509Certificate,
    private val key: PrivateKey,
) {
    /** The server is checked as usual: [trust] null means the system's own list. */
    fun socketFactory(trust: Array<TrustManager>? = null): SSLSocketFactory =
        SSLContext.getInstance("TLS").apply { init(arrayOf(OnlyThisCertificate()), trust, null) }.socketFactory

    private inner class OnlyThisCertificate : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?) = key
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    }

    companion object {
        private const val ALIAS = "report-intake"

        /** Written by the Gradle task generateReportClientCertificate. */
        private const val ASSET = "report-client.pem"

        /** null when this build was made without a certificate. */
        fun load(openAsset: (String) -> InputStream): ReportClientCertificate? = try {
            parse(openAsset(ASSET).use { String(it.readBytes()) })
        } catch (_: FileNotFoundException) {
            null
        }

        /** [pem] holds one certificate and its PKCS#8 private key without a password. */
        fun parse(pem: String): ReportClientCertificate {
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(block(pem, "CERTIFICATE").inputStream()) as X509Certificate
            val key = KeyFactory.getInstance(certificate.publicKey.algorithm)
                .generatePrivate(PKCS8EncodedKeySpec(block(pem, "PRIVATE KEY")))
            return ReportClientCertificate(certificate, key)
        }

        /** RFC 7468 section 2: Base64 text between "-----BEGIN label-----" and "-----END label-----". */
        private fun block(pem: String, label: String): ByteArray {
            val begin = "-----BEGIN $label-----"
            val end = "-----END $label-----"
            require(begin in pem && end in pem.substringAfter(begin)) { "no $label block" }
            return Base64.getMimeDecoder().decode(pem.substringAfter(begin).substringBefore(end))
        }
    }
}
