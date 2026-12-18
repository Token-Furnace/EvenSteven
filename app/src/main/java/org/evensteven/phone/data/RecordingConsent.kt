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

/** Deletes a partial recording inside [directory] without publishing it (#60). */
fun discardRecordingPartial(directory: File, partialName: String) {
    recordingDeleteTarget(directory, partialName)?.delete()
}

fun recordingDeleteTarget(directory: File, fileName: String): File? {
    if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') ||
        fileName.contains("..")
    ) {
        return null
    }
    val target = File(directory, fileName)
    return if (target.canonicalFile.parentFile == directory.canonicalFile) target else null
}
