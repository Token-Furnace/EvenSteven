package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #1525: no readable copy of a text stays behind, and nothing else is touched. */
class SdkMessageCopyTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun removesOnlyTheSdkMessageCopy() {
        SdkMessageCopy.FILE_NAMES.forEach { File(folder.root, it).writeText("text") }
        val others = listOf("voip_messages.db", "zrtp_secrets.db", "linphone.db.txt")
        others.forEach { File(folder.root, it).writeText("keep") }
        assertTrue(SdkMessageCopy.deleteLeftovers(folder.root))
        assertEquals(others.sorted(), folder.root.list().orEmpty().sorted())
    }

    @Test
    fun nothingToRemoveIsFine() = assertTrue(SdkMessageCopy.deleteLeftovers(folder.root))

    @Test
    fun cleanupRunsAtAppStartForEveryUser() {
        // Not tied to an engine: Baresip users and users without a line have the old file too.
        val source = File("src/main/java/org/evensteven/phone/EvenStevenApp.kt").readText()
        val onCreate = source.substringAfter("override fun onCreate() {")
        val cleanup = onCreate.indexOf("SdkMessageCopy.deleteLeftovers(filesDir)")
        assertTrue(cleanup in 0 until onCreate.indexOf("settingsRepository = SettingsRepository("))
    }
}
