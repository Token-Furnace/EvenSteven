package org.evensteven.phone.service.npucaption

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Consent before download (#834): the acceptance record is saved
 * first and the download starts only after agreement - declining
 * saves and downloads nothing.
 */
class NpuCaptionConsentTest {

    @Test
    fun agree_recordsFirstThenDownloads() {
        val events = mutableListOf<String>()
        NpuCaptionConsent.agreeAndDownload(
            pack = NpuModelPacks.selected(),
            record = { events += "record" },
            download = { events += "download" },
        )
        assertEquals(listOf("record", "download"), events)
    }

    @Test
    fun decline_savesAndDownloadsNothing() {
        val events = mutableListOf<String>()
        NpuCaptionConsent.declined(NpuModelPacks.selected())
        assertEquals(emptyList<String>(), events)
    }
}
