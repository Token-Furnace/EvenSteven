package org.evensteven.phone.service

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import org.evensteven.phone.data.SettingsRepository
import java.io.File

/**
 * Plays a user-selected audio file instead of standard ringback tones during DIALING/CONNECTING.
 * Thread-safe and shared across both cellular and SIP outgoing calls.
 */
object CustomRingbackManager {

    private var mediaPlayer: MediaPlayer? = null

    fun saveRingback(
        context: Context,
        settingsRepository: SettingsRepository,
        uri: Uri
    ): Result<String> = runCatching {
        val fileName = resolveFileName(context, uri)
        val displayName = fileName.substringBeforeLast('.').ifBlank { "Custom Ringback" }
        val ext = fileName.substringAfterLast('.', "mp3").lowercase()
            .filter { it.isLetterOrDigit() }.ifBlank { "mp3" }
        val dir = File(context.filesDir, "custom_ringback").apply { mkdirs() }
        val destFile = File(dir, "ringback.$ext")

        settingsRepository.current.customRingbackPath?.let { oldPath ->
            if (oldPath != destFile.absolutePath) File(oldPath).delete()
        }

        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Failed to open audio file")

        val shortName = displayName.take(36)
        settingsRepository.setCustomRingbackFile(
            path = destFile.absolutePath,
            name = shortName,
            enabled = true
        )
        shortName
    }

    fun clearRingback(settingsRepository: SettingsRepository) {
        stop()
        settingsRepository.current.customRingbackPath?.let { runCatching { File(it).delete() } }
        settingsRepository.setCustomRingbackFile(path = null, name = null, enabled = false)
    }

    @Synchronized
    fun startIfEnabled(context: Context, settingsRepository: SettingsRepository) {
        val cfg = settingsRepository.current
        if (!cfg.customRingbackEnabled) return
        val path = cfg.customRingbackPath ?: return
        if (!File(path).exists()) return
        if (mediaPlayer?.isPlaying == true) return

        stop()
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(path)
                isLooping = true
                prepare()
                start()
            }
        }.onFailure {
            stop()
        }
    }

    @Synchronized
    fun stop() {
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx) ?: "ringback.mp3"
                    }
                }
        }
        return uri.lastPathSegment ?: "ringback.mp3"
    }
}
