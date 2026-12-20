package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Pictures of provider messages, in app-private files: one folder per message
 * with `index.json` (what belongs to it) and one file per picture that has
 * arrived. A picture in the index without a file is "not downloaded yet".
 */
class ProviderMediaStore(private val root: File) {

    /** A snapshot: [isReady] is part of it, so an arrived picture makes a different item. */
    data class Item(val ref: String, val contentType: String, val file: File, val isReady: Boolean)

    fun add(messageId: String, accountId: String, media: List<ProviderMediaRef>, nowMs: Long = System.currentTimeMillis()) {
        if (media.isEmpty()) return
        val dir = dir(messageId).apply { mkdirs() }
        val items = JSONArray(media.map { JSONObject().put("ref", it.ref).put("type", it.contentType) })
        write(File(dir, INDEX), JSONObject().put("account", accountId).put("since", nowMs).put("items", items).toString().toByteArray())
    }

    /** Pictures this app sends are complete from the start. */
    fun addOutgoing(messageId: String, accountId: String, media: List<ProviderMedia>) {
        add(messageId, accountId, media.mapIndexed { n, it -> ProviderMediaRef("out/$n", it.contentType) })
        media.forEachIndexed { n, it -> write(File(dir(messageId), "$n$DATA"), it.bytes) }
    }

    fun items(messageId: String): List<Item> = read(dir(messageId))?.second.orEmpty()

    fun outgoing(messageId: String): List<ProviderMedia> =
        items(messageId).filter { it.isReady }.map { ProviderMedia(it.contentType, it.file.readBytes()) }

    /** Not downloaded yet and not older than [maxAgeMs], for one line. */
    fun missing(accountId: String, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): List<ProviderMediaRef> =
        root.listFiles().orEmpty().mapNotNull(::read)
            .filter { (head, _) -> head.optString("account") == accountId && nowMs - head.optLong("since") <= maxAgeMs }
            .flatMap { it.second }.filterNot { it.isReady }.map { ProviderMediaRef(it.ref, it.contentType) }

    fun save(accountId: String, ref: String, bytes: ByteArray) {
        root.listFiles().orEmpty().mapNotNull(::read).filter { it.first.optString("account") == accountId }
            .flatMap { it.second }.filter { it.ref == ref }.forEach { write(it.file, bytes) }
    }

    fun delete(messageId: String) {
        dir(messageId).deleteRecursively()
    }

    private fun read(dir: File): Pair<JSONObject, List<Item>>? = runCatching {
        val head = JSONObject(File(dir, INDEX).readText())
        val items = head.getJSONArray("items")
        head to (0 until items.length()).map { n ->
            val item = items.getJSONObject(n)
            val file = File(dir, "$n$DATA")
            Item(item.getString("ref"), item.getString("type"), file, file.isFile)
        }
    }.getOrNull()

    /** Whole file or no file, also when the process dies half way. */
    private fun write(target: File, bytes: ByteArray) {
        val part = File(target.path + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(target)) part.delete()
    }

    private fun dir(messageId: String): File =
        File(root, MessageDigest.getInstance("SHA-256").digest(messageId.toByteArray()).take(16).joinToString("") { "%02x".format(it) })

    private companion object {
        const val INDEX = "index.json"
        const val DATA = ".bin"
    }
}
