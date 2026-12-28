package org.evensteven.phone.sip

import java.io.File

/**
 * #1525: the message database the SDK used to write into the app's files
 * folder. It kept every internet-line text unencrypted, also after the user
 * deleted the conversation. The app never read it: its own encrypted
 * voip_messages.db holds the texts, so removing this file loses nothing.
 */
internal object SdkMessageCopy {
    private const val NAME = "linphone.db"
    val FILE_NAMES = listOf(NAME, "$NAME-wal", "$NAME-shm", "$NAME-journal")

    /** Call before core.start(). True when no copy is left in [filesDir]. */
    fun deleteLeftovers(filesDir: File): Boolean =
        FILE_NAMES.map { File(filesDir, it) }.map { !it.exists() || it.delete() }.all { it }
}
