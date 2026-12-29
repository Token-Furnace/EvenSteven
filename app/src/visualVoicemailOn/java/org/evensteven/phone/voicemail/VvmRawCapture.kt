package org.evensteven.phone.voicemail

import android.content.Context
import android.content.Intent
import java.io.File
import org.evensteven.phone.BuildConfig

/**
 * Lab only: keeps the carrier's texts exactly as received, for scripts/vvm_fake_telus.py. Records
 * nothing unless a debug build finds the folder `no_backup/vvm-capture`, which only somebody with adb
 * access to a debug build can create. The file holds the mailbox password: never share it as it is.
 */
internal object VvmRawCapture {
    fun text(context: Context, route: String, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        @Suppress("DEPRECATION")
        val pdus = (intent.extras?.get("pdus") as? Array<*>).orEmpty().mapNotNull { it as? ByteArray }
        write(context, "$route format=${intent.getStringExtra("format")} data=${intent.dataString} " + pdus.joinToString(" ") { it.hex() })
    }

    fun text(context: Context, route: String, body: String?) {
        if (BuildConfig.DEBUG) write(context, "$route body=${body.orEmpty().toByteArray().hex()}")
    }

    private fun write(context: Context, line: String) {
        val folder = File(context.noBackupFilesDir, "vvm-capture")
        if (folder.isDirectory) File(folder, "texts.log").appendText("${System.currentTimeMillis()} $line\n")
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
