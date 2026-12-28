package org.evensteven.phone.service.npucaption

import java.io.File
import java.util.Base64

/**
 * File-backed acceptance records (#834). Pure JVM: tests point it at a temp
 * folder; the app points it at `Context.getNoBackupFilesDir()` so backups and
 * cloud copies never carry the record ("Leave it out of backups", licence-B
 * section 5 - a new phone needs a new download and asks again).
 */
class NpuAcceptanceStore(private val dir: File) {

    init {
        dir.mkdirs()
    }

    fun load(key: String): NpuAcceptanceRecord? {
        val file = File(dir, "$key.txt")
        if (!file.isFile) return null
        val lines = file.readLines()
        if (lines.size != 10) return null
        val f = lines.map { decode(it) }
        return NpuAcceptanceRecord(
            licenceId = f[0], licenceVersion = f[1], packId = f[2],
            licenceFingerprint = f[3], summaryVersion = f[4], summaryLanguage = f[5],
            modelFiles = f[6].split("\u0001").filter { it.isNotEmpty() }
                .associate { it.substringBefore('=') to it.substringAfter('=', "") },
            acceptedAt = f[7], appVersion = f[8], removedAt = f[9].takeIf { it != "none" }?.ifEmpty { null },
        )
    }

    fun save(key: String, record: NpuAcceptanceRecord) {
        dir.mkdirs()
        val file = File(dir, "$key.txt")
        val lines = listOf(
            encode(record.licenceId), encode(record.licenceVersion), encode(record.packId),
            encode(record.licenceFingerprint), encode(record.summaryVersion),
            encode(record.summaryLanguage),
            encode(record.modelFiles.map { "${it.key}=${it.value}" }.joinToString("\u0001")),
            encode(record.acceptedAt), encode(record.appVersion),
            encode(record.removedAt ?: "none"),
        )
        file.writeText(lines.joinToString("\n"))
    }

    fun delete(key: String) {
        File(dir, "$key.txt").delete()
    }

    private fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
    private fun decode(text: String): String = String(Base64.getDecoder().decode(text), Charsets.UTF_8)
}
