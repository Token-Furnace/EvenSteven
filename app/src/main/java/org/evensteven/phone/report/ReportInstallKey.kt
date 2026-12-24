package org.evensteven.phone.report

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Issue #828: an EC P-256 key in Android Keystore, used for reports only. It is
 * made at the first Send, never before. The intake can block one install by it;
 * it does not prove who the user is or that the app is genuine.
 */
object ReportInstallKey : ReportSigner {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "evensteven-report-signing-v1"

    override fun publicKey(): ByteArray {
        val store = store()
        if (!store.containsAlias(ALIAS)) create()
        return store.getCertificate(ALIAS).publicKey.encoded
    }

    override fun sign(message: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(store().getKey(ALIAS, null) as PrivateKey)
        update(message)
        sign()
    }

    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

    private fun create() {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).run {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            generateKeyPair()
        }
    }
}
