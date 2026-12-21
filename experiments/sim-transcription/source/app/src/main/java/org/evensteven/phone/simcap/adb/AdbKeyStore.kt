package org.evensteven.phone.simcap.adb

import android.content.Context
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Persists the adb identity in the app's no-backup private dir (excluded from
 * cloud backup / device transfer; readable only by this uid). Not hardware
 * backed: a key that adbd must verify in TLS has to be usable by Conscrypt.
 * Deleting it (or "Forget pairing") makes adbd distrust this app.
 */
class AdbKeyStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "simcap").apply { mkdirs() }
    private val keyFile = File(dir, "adb_key.pk8")
    private val pubFile = File(dir, "adb_key.pub")
    private val certFile = File(dir, "adb_cert.der")

    class Identity(val keyPair: KeyPair, val certificate: X509Certificate)

    @Synchronized fun loadOrCreate(): Identity {
        if (keyFile.exists() && pubFile.exists() && certFile.exists()) {
            val kf = KeyFactory.getInstance("RSA")
            val kp = KeyPair(kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes())),
                kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes())))
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream()) as X509Certificate
            return Identity(kp, cert)
        }
        val kp = AdbKeys.generate()
        val cert = AdbKeys.selfSignedCertificate(kp)
        keyFile.writeBytes(kp.private.encoded); keyFile.setReadable(false, false); keyFile.setReadable(true, true)
        pubFile.writeBytes(kp.public.encoded)
        certFile.writeBytes(cert.encoded)
        return Identity(kp, cert)
    }

    @Synchronized fun forget() { keyFile.delete(); pubFile.delete(); certFile.delete() }
}
