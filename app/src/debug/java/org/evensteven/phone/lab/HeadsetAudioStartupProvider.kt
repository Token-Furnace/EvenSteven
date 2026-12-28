package org.evensteven.phone.lab

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.evensteven.phone.EvenStevenApp

/**
 * Debug-only startup hook. The provider's onCreate runs before
 * EvenStevenApp.onCreate; posting starts the observer after the current main
 * turn, when the coordinator is wired. The component is debug-only, non-exported
 * and has no URI methods.
 */
class HeadsetAudioStartupProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        Handler(Looper.getMainLooper()).post {
            val app = ctx.applicationContext
            if (app is EvenStevenApp) HeadsetAudioObserver.start(app)
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}