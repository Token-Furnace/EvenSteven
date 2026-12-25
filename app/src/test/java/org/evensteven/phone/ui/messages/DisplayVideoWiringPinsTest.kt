package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1151 receive-display wiring pins (no Compose host harness here,
 * precedent: source pins in the smsRoleProof tests): a carrier MMS video part
 * renders as an attachment row that opens through a VIEW intent, the caption
 * text keeps rendering, and picture-only/text-only rows are untouched.
 */
class DisplayVideoWiringPinsTest {

    private fun source(relative: String): String = listOf(File("src/$relative"), File("app/src/$relative"))
        .first { it.exists() }.readText()

    private val conversation = source("main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
    private val pictures = source("main/java/org/evensteven/phone/ui/messages/MessagePictures.kt")

    @Test
    fun videoPartBubbleRendersTheAttachmentRow() {
        assertTrue(conversation.contains("VideoAttachmentRow(part"))
        assertTrue(conversation.contains("message_video_attachment"))
    }

    @Test
    fun videoThumbnailKeepsTheExistingImagePathAndOpensTheVideo() {
        assertTrue(conversation.contains("message_video_thumbnail"))
        assertTrue(conversation.contains("openVideoPart(ctx, part"))
    }

    @Test
    fun attachmentRowOpensThroughAViewIntentWithReadGrant() {
        assertTrue(pictures.contains("VideoAttachmentRow"))
        assertTrue(pictures.contains("Intent.ACTION_VIEW"))
        assertTrue(pictures.contains("setDataAndType"))
        assertTrue(pictures.contains("FLAG_GRANT_READ_URI_PERMISSION"))
    }

    @Test
    fun captionTextStillRendersInsideTheBubble() {
        assertTrue(conversation.contains("item.body.isNotEmpty()"))
    }
}
