package org.evensteven.phone.sip

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Root CAs used to verify SIP-over-TLS servers, for every SIP engine.
 *
 * Linphone/belle-sip (mbedTLS) and baresip (OpenSSL) cannot read the Android
 * system store themselves, so the app writes one PEM file that both engines load:
 *
 *  1. the Android system CA store ("AndroidCAStore", `system:` aliases). On
 *     Android 14+ Conscrypt updates it through Mainline, so new public roots arrive
 *     without an app release;
 *  2. the bundled Mozilla root list (assets/ca/mozilla-cacert.pem, pinned by
 *     sha256 in assets/ca/BUNDLE-INFO.json and refreshed by scripts/update-ca-bundle.py),
 *     which covers phones whose system store is older than the provider's CA;
 *  3. a small supplement (assets/ca/supplement.pem) for roots that public CAs
 *     already issue from but Mozilla has not shipped yet (Let's Encrypt Root YR/YE);
 *  4. debug builds only: the lab PBX CA at filesDir/sip-lab-ca.pem.
 *
 * User-installed CAs (`user:` aliases) are deliberately excluded, matching Android's
 * default Network Security Config for apps targeting API 24+: a CA a user (or an
 * MDM/malware prompt) installed must not be able to intercept SIP credentials.
 *
 * The lab CA used to REPLACE the root list in debug builds (core.setRootCa on the
 * lab file alone), which made every public TLS provider fail verification
 * (voip.ms, 2026-12-18). It is now added to the list, never substituted for it.
 */
object SipTrustStore {
    private const val TAG = "EvenStevenSip"
    const val DIR = "sip-trust"
    const val FILE = "roots.pem"
    const val LAB_CA_FILE = "sip-lab-ca.pem"
    val BUNDLED_ASSETS = listOf("ca/mozilla-cacert.pem", "ca/supplement.pem")
    private var builtThisProcess: Boolean? = null

    /** Path both engines load; native code derives it as `<filesDir>/sip-trust/roots.pem`. */
    fun file(context: Context): File = File(File(context.applicationContext.filesDir, DIR), FILE)

    /**
     * Builds (or rebuilds) the trust file and returns its absolute path. Never throws:
     * on failure it still writes whatever sources loaded, so verification stays on.
     */
    @Synchronized
    fun ensure(context: Context, includeLabCa: Boolean): String {
        val app = context.applicationContext
        val cached = file(app)
        // Built once per process (provisioning cold-starts the app after staging a lab CA).
        if (builtThisProcess == includeLabCa && cached.isFile) return cached.absolutePath
        val certs = ArrayList<X509Certificate>()
        var system = 0
        runCatching {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            for (alias in ks.aliases()) {
                if (!alias.startsWith("system:")) continue
                (ks.getCertificate(alias) as? X509Certificate)?.let { certs += it; system++ }
            }
        }.onFailure { Log.w(TAG, "SipTrustStore: system CA store unavailable: ${it.message}") }
        for (asset in BUNDLED_ASSETS) {
            runCatching { app.assets.open(asset).use { certs += parsePem(it.readBytes()) } }
                .onFailure { Log.e(TAG, "SipTrustStore: missing bundled $asset: ${it.message}") }
        }
        if (includeLabCa) {
            val lab = File(app.filesDir, LAB_CA_FILE)
            if (lab.isFile) runCatching { certs += parsePem(lab.readBytes()) }
        }
        val pem = toPem(certs)
        val out = file(app)
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "$FILE.tmp")
        tmp.writeText(pem)
        if (!tmp.renameTo(out)) { out.delete(); tmp.renameTo(out) }
        builtThisProcess = includeLabCa
        Log.i(TAG, "SipTrustStore: ${countPem(pem)} roots (system=$system lab=$includeLabCa) -> ${out.absolutePath}")
        return out.absolutePath
    }

    /** Parses every PEM certificate block in [bytes]; text between blocks is ignored. */
    fun parsePem(bytes: ByteArray): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        return PEM_BLOCK.findAll(String(bytes, Charsets.ISO_8859_1)).map { m ->
            val der = Base64.getMimeDecoder().decode(m.groupValues[1])
            cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        }.toList()
    }

    private val PEM_BLOCK = Regex("-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\s]+?)-----END CERTIFICATE-----")

    /** De-duplicates by DER SHA-256 (first occurrence wins) and renders PEM. */
    fun toPem(certs: List<X509Certificate>): String {
        val seen = HashSet<String>()
        val sb = StringBuilder()
        val enc = Base64.getMimeEncoder(64, "\n".toByteArray())
        for (c in certs) {
            val der = c.encoded
            val fp = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
            if (!seen.add(fp)) continue
            sb.append("-----BEGIN CERTIFICATE-----\n")
            sb.append(enc.encodeToString(der)).append('\n')
            sb.append("-----END CERTIFICATE-----\n")
        }
        return sb.toString()
    }

    fun countPem(pem: String): Int = Regex("-----BEGIN CERTIFICATE-----").findAll(pem).count()
}
