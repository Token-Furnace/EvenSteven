package org.evensteven.phone.messaging

import android.content.Context
import android.util.Log
import java.io.File

/**
 * One-time removal of the legacy plaintext message store (#851 Store B).
 *
 * Steve's no-backwards-compatibility decision: the old database is never read
 * or imported, and keeping a plaintext copy of bodies, names and numbers on
 * disk would defeat the encryption this PR adds. It runs only after the
 * encrypted store opened successfully, so a failed/quarantined new store never
 * destroys the old files. Media files under `provider_media` are keyed by the
 * message ids that are being removed, so they are orphans afterwards and go too.
 *
 * Provider cursor preferences are deliberately NOT touched (no content; they
 * stop the provider from re-importing old history into the empty store).
 */
internal object LegacyVoipStoreCleanup {

    private const val TAG = "EvenStevenMessages"
    private const val LEGACY_DB_NAME = "evensteven_voip_messages.db"
    private const val LEGACY_MEDIA_DIR = "provider_media"

    /** Returns true when something was removed. */
    fun wipeIfPresent(context: Context): Boolean {
        val removed = wipe(context.getDatabasePath(LEGACY_DB_NAME), File(context.filesDir, LEGACY_MEDIA_DIR))
        if (removed > 0) {
            Log.i(TAG, "legacy plaintext message store removed category=no_backcompat files=$removed")
        }
        return removed > 0
    }

    fun wipe(db: File, media: File): Int {
        // No legacy database: provider_media holds the new store's pictures.
        if (!db.exists()) return 0
        var removed = 0
        if (media.isDirectory) {
            media.listFiles().orEmpty().forEach { child ->
                if (child.deleteRecursively()) removed++
            }
            if (media.listFiles().isNullOrEmpty()) media.delete()
        }
        for (file in listOf(
            File(db.path + "-wal"),
            File(db.path + "-shm"),
            File(db.path + "-journal"),
            db, // last, so an interrupted cleanup runs again
        )) {
            if (file.exists() && file.delete()) removed++
        }
        return removed
    }
}
