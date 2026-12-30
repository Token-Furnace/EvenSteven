package org.evensteven.phone.messaging

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A SIP text that arrived; [remoteAddress] is canonical, [messageId] is never blank. */
data class IncomingSipText(
    val accountId: String,
    val messageId: String,
    val remoteAddress: String,
    val remoteDisplayName: String,
    val body: String,
    val receivedAtMs: Long,
    val moveToBlocked: Boolean = false,
)

/**
 * SIP texts that the message store cannot take yet, one encrypted file each.
 *
 * The server was already told that this phone has such a text (RFC 3428 section 4:
 * "If the UAC receives a 200 OK response to a MESSAGE request, it may assume the
 * message has been delivered to the final destination"), so it does not come again:
 * [put] has it on the disk before the receive callback returns, and only
 * [remove] after the row is stored lets it go. The key is its own, so a closed
 * or lost message store does not stop it.
 */
class SipTextSpool(private val dir: File) {

    /** False when the text is not safely on the disk. */
    @Synchronized // one ".part" file per row
    fun put(rowId: String, text: IncomingSipText): Boolean = try {
        check(dir.isDirectory || dir.mkdirs()) { "no folder" }
        val plain = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                listOf(text.accountId, text.messageId, text.remoteAddress, text.remoteDisplayName, text.body).forEach {
                    val utf8 = it.toByteArray()
                    out.writeInt(utf8.size)
                    out.write(utf8)
                }
                out.writeLong(text.receivedAtMs)
                out.writeBoolean(text.moveToBlocked)
            }
        }.toByteArray()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(plain)
        val target = file(rowId)
        val part = File(dir, target.name + ".part")
        FileOutputStream(part).use {
            it.write(cipher.iv.size)
            it.write(cipher.iv)
            it.write(sealed)
            it.fd.sync()
        }
        check(part.renameTo(target)) { "rename failed" }
        // The new name must be on the disk too.
        val folder = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(folder)
        } finally {
            Os.close(folder)
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "incoming text not held type=${e.javaClass.simpleName}")
        false
    }

    /** Only a file that can be read counts: a text that comes again replaces a broken one. */
    fun has(rowId: String): Boolean = file(rowId).let { it.exists() && read(it) != null }

    fun remove(rowId: String) {
        file(rowId).delete()
    }

    val isEmpty: Boolean get() = files().isEmpty()

    /** Oldest first. A file that cannot be read stays for a later try. */
    fun all(): List<IncomingSipText> = files().mapNotNull(::read).sortedBy { it.receivedAtMs }

    private fun read(file: File): IncomingSipText? = try {
        val bytes = file.readBytes()
        val ivEnd = 1 + bytes[0]
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 1, ivEnd - 1))
        DataInputStream(cipher.doFinal(bytes, ivEnd, bytes.size - ivEnd).inputStream()).use { input ->
            fun next() = String(ByteArray(input.readInt()).also(input::readFully))
            IncomingSipText(next(), next(), next(), next(), next(), input.readLong(), input.available() > 0 && input.readBoolean())
        }
    } catch (e: Exception) {
        Log.w(TAG, "held text not read type=${e.javaClass.simpleName}")
        null
    }

    private fun files(): List<File> = dir.listFiles { file -> file.name.endsWith(SUFFIX) }?.toList().orEmpty()

    private fun file(rowId: String) = File(
        dir,
        MessageDigest.getInstance("SHA-256").digest(rowId.toByteArray()).joinToString("") { "%02x".format(it) } + SUFFIX,
    )

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "VoipMessages"
        const val PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "evensteven_sip_spool_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val SUFFIX = ".sip"
    }
}
