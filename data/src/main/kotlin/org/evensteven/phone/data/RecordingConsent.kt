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

/**
 * Publishes [partialName] inside [directory] (issue #60): renames it to
 * its final name iff the partial exists and is non-empty, returning the
 * final name. Otherwise the partial is deleted and null is returned —
 * incomplete files are never published.
 */
fun publishRecording(directory: File, partialName: String): String? {
    val finalName = recordingFinalName(partialName) ?: return null
    val partial = recordingDeleteTarget(directory, partialName) ?: return null
    val target = recordingDeleteTarget(directory, finalName) ?: return null
    return if (partial.exists() && partial.length() > 0L && partial.renameTo(target)) {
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
