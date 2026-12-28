package org.evensteven.phone.sip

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
    fun sdkDatabaseIsInMemoryBeforeTheCoreStarts() {
        // A liblinphone Core cannot be built in a host test, so pin the wiring.
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val start = source.indexOf("        core.start()\n")
        val memory = source.indexOf("core.config.setString(\"storage\", \"uri\", \":memory:\")")
        val cleanup = source.indexOf("SdkMessageCopy.deleteLeftovers(")
        assertTrue(memory in 0 until start)
        assertTrue(cleanup in 0 until start)
    }
}
