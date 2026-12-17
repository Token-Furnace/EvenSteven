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
fun recordingDeleteTarget(directory: File, fileName: String): File? {
    if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') ||
        fileName.contains("..")
    ) {
        return null
    }
    val target = File(directory, fileName)
    return if (target.canonicalFile.parentFile == directory.canonicalFile) target else null
}
