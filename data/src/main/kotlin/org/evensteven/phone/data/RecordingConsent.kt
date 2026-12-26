package org.evensteven.phone.data

import java.io.File

/**
 * Pure consent gate for local call recording.
 *
 * Recording is allowed only when the user has both opted in persistently
 * ([persistedConsent]) and explicitly agreed for the current call
 * ([explicitTapConsent]). A persisted opt-in alone never starts recording.
 *
 * [explicitTapConsent] is deliberately not persisted: callers keep it in
 * memory for the current call only, so it cannot leak into a later call.
 */
fun recordingConsentGiven(persistedConsent: Boolean, explicitTapConsent: Boolean): Boolean =
    persistedConsent && explicitTapConsent

/** Name of the private recordings directory under the app files dir (issue #60). */
const val RECORDINGS_DIR_NAME = "recordings"

/**
 * Storage-chosen recording file name (issue #60): `rec-<callId>-<ts>.wav` with
 * the call id sanitized to `[A-Za-z0-9_-]` (everything else becomes `_`) and
 * bounded to 40 chars, so a raw SIP call id can never inject path separators
 * or unbounded names into private storage. Falls back to `call` when nothing
 * usable remains.
 */
fun recordingFileName(callId: String, timestampMs: Long): String {
    val sanitized = callId
        .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
        .joinToString("")
        .trim('_', '-')
        .take(40)
    val stem = sanitized.ifBlank { "call" }
    return "rec-$stem-$timestampMs.wav"
}

/**
 * Resolves [fileName] inside [directory] for deletion (issue #60), or null
 * when the name is blank, contains a separator or `..`, or its canonical
 * parent is not [directory] itself. Deletion stays strictly inside the
 * private recordings directory; no caller-supplied path escapes it.
 */
/**
 * Issue #60 atomic publish: recording writes to a `.partial.wav` sibling
 * and is renamed to its final `.wav` name only after a confirmed stop
 * with a non-empty file. An interrupted/exhausted write therefore never
 * masquerades as a complete recording under a plausible final name.
 */
fun recordingPartialName(finalName: String): String =
    if (finalName.endsWith(".wav")) finalName.removeSuffix(".wav") + ".partial.wav" else "$finalName.partial"

/** Inverse of [recordingPartialName]; null when [name] is not a partial name. */
fun recordingFinalName(name: String): String? =
    if (name.endsWith(".partial.wav")) name.removeSuffix(".partial.wav") + ".wav" else null

/** Minimum plausible PCM WAV: 12-byte RIFF header + 24-byte fmt + 8-byte data header. */
const val MIN_WAV_HEADER_BYTES: Long = 44L

/**
 * Honest publish gate for a finished recording (issue #60 / fix-60).
 *
 * A non-empty file is NOT enough: storage exhaustion mid-recording can leave a
 * truncated `.wav` whose RIFF/data sizes overrun the actual bytes on disk.
 * Publishing that would hand the user a broken file that looks complete.
 *
 * This validator reads only chunk headers (no audio payload) and requires:
 * - RIFF/WAVE container with a parseable fmt chunk (byteRate > 0) and a data chunk,
 * - declared data bytes actually present in the file, and
 * - the RIFF size consistent with the real file length.
 *
 * Fails closed: anything unparseable or inconsistent is not publishable.
 */
fun isPublishableRecordingWav(file: File): Boolean {
    if (!file.isFile) return false
    val size = file.length()
    if (size < MIN_WAV_HEADER_BYTES) return false
    return try {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            if (ascii4(header, 0) != "RIFF" || ascii4(header, 8) != "WAVE") return false
            val riffSize = leInt(header, 4).toLong() and 0xFFFFFFFFL
            // RIFF size is "file bytes after this field" = fileSize - 8.
            if (riffSize != size - 8) return false

            var offset = 12L
            var byteRate = 0
            var dataOffset = -1L
            var dataSize = -1L
            val chunkHeader = ByteArray(8)
            while (offset + 8 <= size) {
                raf.seek(offset)
                raf.readFully(chunkHeader)
                val id = ascii4(chunkHeader, 0)
                val chunkSize = leInt(chunkHeader, 4).toLong() and 0xFFFFFFFFL
                val body = offset + 8
                if (body < offset || chunkSize > size - body) return false // overflow/truncated
                when (id) {
                    "fmt " -> {
                        if (chunkSize < 16) return false
                        val fmt = ByteArray(16)
                        raf.seek(body)
                        raf.readFully(fmt)
                        // PCM format (1) is what we write; accept any declared format that
                        // carries a sane byteRate, but require byteRate > 0.
                        byteRate = leInt(fmt, 8)
                        if (byteRate <= 0) return false
                    }
                    "data" -> {
                        dataOffset = body
                        dataSize = chunkSize
                        break // data payload follows; no need to scan further
                    }
                }
                // Chunks are word-aligned; advance past body + padding.
                val padded = chunkSize + (chunkSize and 1L)
                val next = body + padded
                if (next <= offset) return false
                offset = next
            }
            dataOffset >= 0 && dataSize > 0 && byteRate > 0 && dataOffset + dataSize <= size
        }
    } catch (_: Throwable) {
        false
    }
}

private fun ascii4(bytes: ByteArray, offset: Int): String =
    String(bytes, offset, 4, Charsets.US_ASCII)

private fun leInt(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

/**
 * Publishes [partialName] inside [directory] (issue #60): renames it to
 * its final name iff the partial exists, is non-empty, and is a structurally
 * valid WAV (header/data sizes consistent with the bytes on disk). Otherwise
 * the partial is deleted and null is returned — incomplete or truncated files
 * are never published.
 */
fun publishRecording(directory: File, partialName: String): String? {
    val finalName = recordingFinalName(partialName) ?: return null
    val partial = recordingDeleteTarget(directory, partialName) ?: return null
    val target = recordingDeleteTarget(directory, finalName) ?: return null
    return if (partial.exists() && partial.length() > 0L &&
        isPublishableRecordingWav(partial) && partial.renameTo(target)
    ) {
        finalName
    } else {
        partial.delete()
        null
    }
}

/** One finished recording in private storage (#60): publish name + byte size only, never content. */
data class RecordingFileEntry(val name: String, val sizeBytes: Long, val modifiedMs: Long)

/**
 * Lists finished recordings in [directory] (#60): published `.wav` files
 * only (no `.partial.wav`, no subdirectories), newest first by mtime.
 * Names stay inside [directory] via [recordingDeleteTarget]; unreadable
 * entries are skipped. Pure file listing - no content is read.
 */
fun listRecordings(directory: File): List<RecordingFileEntry> {
    val entries = directory.listFiles() ?: return emptyList()
    return entries
        .filter { it.isFile && recordingFinalName(it.name) == null && it.name.endsWith(".wav") }
        .mapNotNull { entry ->
            val target = recordingDeleteTarget(directory, entry.name) ?: return@mapNotNull null
            runCatching { RecordingFileEntry(target.name, target.length(), target.lastModified()) }.getOrNull()
        }
        .sortedByDescending { it.modifiedMs }
}

/** Deletes a partial recording inside [directory] without publishing it (#60). */
fun discardRecordingPartial(directory: File, partialName: String) {
    recordingDeleteTarget(directory, partialName)?.delete()
}

/**
 * Orphan cleanup (issue #60): deletes every `*.partial.wav` left in
 * [directory] by an interrupted earlier recording and returns how many were
 * removed. Callers run this only when no recording is active, so every
 * existing partial is an orphan by definition. Final `.wav` files and
 * unrelated entries are never touched; subdirectories are not descended and
 * names that do not stay inside [directory] are skipped.
 */
fun deleteOrphanedRecordingPartials(directory: File): Int {
    val entries = directory.listFiles() ?: return 0
    var deleted = 0
    for (entry in entries) {
        if (recordingFinalName(entry.name) == null) continue
        val target = recordingDeleteTarget(directory, entry.name) ?: continue
        if (target.isFile && target.delete()) deleted++
    }
    return deleted
}

/**
 * Whether a hold for [callKey] must stop the active recording (issue #60).
 * Recording is ACTIVE-only and belongs to exactly one call, so both a
 * confirmed local hold and a peer-initiated remote hold stop it, while a
 * signal for another leg or any signal after the stop is a no-op.
 */
fun holdStopsRecording(recordingActive: Boolean, recordingCallId: String?, callKey: String): Boolean =
    recordingActive && recordingCallId == callKey

fun recordingDeleteTarget(directory: File, fileName: String): File? {
    if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') ||
        fileName.contains("..")
    ) {
        return null
    }
    val target = File(directory, fileName)
    return if (target.canonicalFile.parentFile == directory.canonicalFile) target else null
}
