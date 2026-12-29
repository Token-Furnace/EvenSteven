package org.evensteven.phone.voicemail

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The texts made from the recordings in [dir], one per recording. A text is filed under the SHA-256 of
 * the recording itself, because every carrier server numbers the same message differently: a restart, a
 * new sync, an app update or a move to another server finds the text again instead of making it twice.
 */
internal class TranscriptCache(private val dir: File) {
    private val lock = Any()

    fun audio(name: String): File? = File(dir, name).takeIf { it.isFile }

    fun read(audioFile: String): String? = synchronized(lock) {
        audio(audioFile)?.let(::textFile)?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    }

    /** False when the recording is gone, or the text could not be saved. */
    fun write(audioFile: String, json: String): Boolean {
        synchronized(lock) {
            val text = audio(audioFile)?.let(::textFile) ?: return false
            val partial = File(dir, text.name + ".part")
            return runCatching {
                partial.writeText(json)
                partial.renameTo(text)
            }.getOrDefault(false)
        }
    }

    /** Deletes a recording, and its text unless the same recording is still there under another name. */
    fun delete(audioFile: String) {
        synchronized(lock) {
            val audio = audio(audioFile) ?: return
            val text = textFile(audio)
            audio.delete()
            if (text.exists() && dir.listFiles().orEmpty().none { !isOurs(it) && textFile(it).name == text.name }) text.delete()
        }
    }

    /** A working file next to the recordings, so that turning voicemail off removes it too. */
    fun scratch(): File = File(dir, "making.wav.part")

    private fun isOurs(file: File) = file.name.endsWith(".text") || file.name.endsWith(".part")

    private fun textFile(audio: File) = File(dir, id(audio) + ".text")

    private fun id(audio: File): String = try {
        MessageDigest.getInstance("SHA-256").digest(audio.readBytes()).joinToString("") { "%02x".format(it) }
    } catch (_: IOException) {
        "unreadable"
    }
}
