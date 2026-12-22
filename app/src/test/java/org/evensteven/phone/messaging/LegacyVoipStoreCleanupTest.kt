package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The cleanup runs at every start: it must only ever act on a legacy install. */
class LegacyVoipStoreCleanupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun picture(media: File): File =
        File(media, "abc/0.bin").apply { parentFile!!.mkdirs(); writeText("x") }

    @Test
    fun newPicturesSurviveARestartWithoutALegacyStore() {
        val media = File(tmp.root, "provider_media")
        val picture = picture(media)
        LegacyVoipStoreCleanup.wipe(File(tmp.root, "old.db"), media)
        assertTrue(picture.exists())
    }

    @Test
    fun legacyStoreAndItsPicturesGoOnce() {
        val db = File(tmp.root, "old.db").apply { writeText("x") }
        val media = File(tmp.root, "provider_media")
        val old = picture(media)
        LegacyVoipStoreCleanup.wipe(db, media)
        assertFalse(db.exists())
        assertFalse(old.exists())
        val new = picture(media)
        LegacyVoipStoreCleanup.wipe(db, media)
        assertTrue(new.exists())
    }
}
