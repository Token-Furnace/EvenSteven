package org.evensteven.phone.messaging

import java.io.File

/**
 * #1525: the database the Linphone SDK used to write into the app's files
 * folder. It kept every internet-line text, and a list of calls, unencrypted,
 * also after the user deleted the conversation. The app never read it: its own
 * encrypted databases hold both, so removing this file loses nothing.
 */
internal object SdkMessageCopy {
    private const val NAME = "linphone.db"
    val FILE_NAMES = listOf(NAME, "$NAME-wal", "$NAME-shm", "$NAME-journal")

    /** Call at app start, before any engine: also with Baresip or without a line. True when no copy is left in [filesDir]. */
    fun deleteLeftovers(filesDir: File): Boolean =
        FILE_NAMES.map { File(filesDir, it) }.map { !it.exists() || it.delete() }.all { it }
}
