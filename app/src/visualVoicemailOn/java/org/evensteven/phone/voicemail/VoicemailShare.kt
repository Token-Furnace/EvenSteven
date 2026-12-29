package org.evensteven.phone.voicemail

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/** Gives another app the one recording the user shares, and nothing else of the mailbox. */
class VoicemailShareProvider : FileProvider()

internal object VoicemailShare {
    fun folder(context: Context) = File(context.cacheDir, "voicemail-share")

    fun text(context: Context, text: String) =
        open(context, Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

    /** As a WAV file: hardly any app plays the carrier's AMR. Call off the main thread. */
    fun recording(context: Context, source: File): Intent? = try {
        val folder = folder(context)
        // Only the recording shared last is kept, and Android may clear it at any time.
        folder.deleteRecursively()
        folder.mkdirs()
        val copy = File(folder, "voicemail.wav")
        VoicemailAudio.toWav(source, copy)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.voicemail", copy)
        val send = Intent(Intent.ACTION_SEND).setType("audio/x-wav").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        Intent.createChooser(send, null)
    } catch (e: IOException) {
        Log.w("EsVoicemail", "recording not shared: ${e.javaClass.simpleName}")
        null
    }

    /** Opens EvenSteven's own dialpad with the number filled in. The person presses Call. */
    fun dialpad(context: Context, number: String) =
        open(context, Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).setPackage(context.packageName))

    fun message(context: Context, number: String) =
        open(context, Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)))

    fun open(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
