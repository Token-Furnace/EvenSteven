package org.evensteven.phone.eventlog

import android.content.Context
import java.io.File

/**
 * Sets the event-log database aside when its key was lost (Steve's #851 rule:
 * a clear state, never a silent wipe) - the event log's instance of the
 * shared [EncryptedStoreQuarantine], using the real database file location.
 */
internal object EventLogQuarantine {
    fun setAside(context: Context, nowWallMs: Long): List<File> =
        EncryptedStoreQuarantine.setAside(EventLogDatabase.databaseFile(context), nowWallMs)

    fun hasSetAside(context: Context): Boolean =
        hasSetAside(EventLogDatabase.databaseFile(context))

    internal fun hasSetAside(database: File): Boolean =
        EncryptedStoreQuarantine.hasSetAside(database)

    internal fun setAside(database: File, nowWallMs: Long): List<File> =
        EncryptedStoreQuarantine.setAside(database, nowWallMs)

    internal fun deleteSetAside(database: File) =
        EncryptedStoreQuarantine.deleteSetAside(database)

    internal fun setAsideFiles(database: File): List<File> =
        EncryptedStoreQuarantine.setAsideFiles(database)

    /** Explicit reset only: removes every set-aside copy of this database. */
    fun deleteSetAside(context: Context) {
        EncryptedStoreQuarantine.deleteSetAside(EventLogDatabase.databaseFile(context))
    }
}
