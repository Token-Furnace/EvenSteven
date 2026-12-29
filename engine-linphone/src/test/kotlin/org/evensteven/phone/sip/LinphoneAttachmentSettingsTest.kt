package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class LinphoneAttachmentSettingsTest {
    @Test
    fun attachmentsAreNotFetchedAutomatically() {
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val start = source.indexOf("        core.start()\n")
        listOf(
            "core.maxSizeForAutoDownloadIncomingFiles = -1",
            "core.isAutoDownloadVoiceRecordingsEnabled = false",
            "core.isAutoDownloadIcalendarsEnabled = false",
        ).forEach { assertTrue(it, source.indexOf(it) in 0 until start) }
    }
}
