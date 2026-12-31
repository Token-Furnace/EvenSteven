package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierMediaPartsTest {
    private fun source(name: String) = listOf(File("src/main/java/org/evensteven/phone/ui/messages/$name"), File("app/src/main/java/org/evensteven/phone/ui/messages/$name"))
        .first { it.exists() }.readText()

    @Test fun picturesAndVideosAreShownAndOtherPartsAreNot() {
        listOf("image/jpeg", "image/gif", "video/mp4", "video/3gpp").forEach { assertTrue(it, isShownMedia(it)) }
        listOf(null, "", "text/plain", "application/smil", "text/x-vcard", "audio/amr").forEach { assertFalse("$it", isShownMedia(it)) }
    }

    @Test fun manyPicturesInOneMessageAreDecodedSmaller() {
        assertEquals(listOf(1280, 1280, 640, 640), listOf(1, 4, 5, 60).map(::shownPixels))
    }

    /** A bubble draws every media part of its message in stored order; the id stays that of one message. */
    @Test fun theBubbleDrawsEveryPartInOrder() {
        assertTrue(source("MessagePictures.kt").contains("\"mid=\$row\", null, \"seq, _id\""))
        val bubble = source("MessagesConversation.kt")
        assertTrue(bubble.contains("CarrierMedia(item.id)"))
        assertTrue(bubble.contains("parts.forEach { part ->"))
    }
}
