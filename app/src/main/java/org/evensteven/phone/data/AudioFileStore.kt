package org.evensteven.phone.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * Shared import of a user-picked audio file into app storage. One place for
 * the picker plumbing used by the custom ringback tone and the per-account
 * ring tones (#844), so both keep the same display-name and copy behaviour.
 */
object AudioFileStore {

    /** Picker display name for [uri], falling back to the last path segment. */
    fun displayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx) ?: DEFAULT_NAME
                    }
                }
        }
        return uri.lastPathSegment ?: DEFAULT_NAME
    }

    /** Copies [uri] into [destFile] (parent created), throws when unreadable. */
    fun copyTo(context: Context, uri: Uri, destFile: File) {
        destFile.parentFile?.mkdirs()
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output -> input.copyTo(output) }
        } ?: error("Failed to open audio file")
    }

    private const val DEFAULT_NAME = "audio.mp3"
}
