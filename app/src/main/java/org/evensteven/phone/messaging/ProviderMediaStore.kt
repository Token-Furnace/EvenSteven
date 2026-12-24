package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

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

    /**
     * Issue #987 backup: every picture folder as {index: base64 of index.json, files: {name: base64}}.
     * A picture in the index without a file stays not-ready: its folder comes back without the file.
     */
    fun exportPictures(): JSONObject {
        val out = JSONObject()
        root.listFiles().orEmpty().forEach { dir ->
            val head = File(dir, INDEX)
            if (!head.isFile) return@forEach
            val files = JSONObject()
            dir.listFiles().orEmpty().filter { it.name.endsWith(DATA) && it.isFile }
                .forEach { files.put(it.name, b64(it.readBytes())) }
            out.put(dir.name, JSONObject()
                .put("index", b64(head.readBytes()))
                .put("files", files))
        }
        return out
    }

    /** Issue #987 restore: writes the folders of [part] back under their hashed message folders. */
    fun restorePictures(part: JSONObject) {
        // Every name is checked before the first write, so a crafted part writes nothing.
        part.keys().forEach { name ->
            require(FOLDER_NAME.matches(name)) { "unexpected picture folder name" }
            val entry = part.getJSONObject(name)
            unb64(entry.getString("index"))
            entry.getJSONObject("files").keys().forEach { fname ->
                require(FILE_NAME.matches(fname)) { "unexpected picture file name" }
                unb64(entry.getJSONObject("files").getString(fname))
            }
        }
        part.keys().forEach { name ->
            val entry = part.getJSONObject(name)
            val dir = File(root, name).apply { mkdirs() }
            write(File(dir, INDEX), unb64(entry.getString("index")))
            val files = entry.getJSONObject("files")
            files.keys().forEach { fname ->
                write(File(dir, fname), unb64(files.getString(fname)))
            }
        }
    }

    /** True when [part] is a pictures part this app could have written; checked before any write. */
    fun picturesPartWellFormed(part: JSONObject): Boolean = runCatching {
        val names = part.keys().asSequence().toList()
        if (names.any { !FOLDER_NAME.matches(it) }) return@runCatching false
        var ok = true
        names.forEach { name ->
            val entry = part.getJSONObject(name)
            unb64(entry.getString("index"))
            val files = entry.getJSONObject("files")
            val fnames = files.keys().asSequence().toList()
            if (fnames.any { !FILE_NAME.matches(it) }) ok = false
            fnames.forEach { unb64(files.getString(it)) }
        }
        ok
    }.getOrDefault(false)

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

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun unb64(text: String): ByteArray = Base64.getDecoder().decode(text)

    private companion object {
        const val INDEX = "index.json"
        const val DATA = ".bin"
        /** Folder names export produces: SHA-256(messageId) first 16 bytes as hex. */
        val FOLDER_NAME = Regex("^[0-9a-f]{32}$")
        /** File names export produces: the item index plus [DATA]. */
        val FILE_NAME = Regex("^[0-9]+\\.bin$")
    }
}
