package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1151: all three Add-picture entry points open the Photo Picker with
 * the image+video media type union ([PickVisualMedia.ImageAndVideo], which the
 * androidx contract itself maps to the photo-picker union where available and
 * to the ACTION_OPEN_DOCUMENT fallback with the image and video MIME types
 * on older APIs), and none still asks ImageOnly. The picker-helper abstraction
 * (ActivityResultContracts.PickVisualMedia) stays one contract, not three forks.
 */
class PickerWiringPinsTest {

    private fun source(relative: String): String = listOf(File("src/$relative"), File("app/src/$relative"))
        .first { it.exists() }.readText()

    private val tab = source("main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
    private val entries = source("smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt")

    @Test
    fun conversationSheetPickerRequestsImageAndVideo() {
        assertEquals(
            "the conversation Add-picture picker must request image+video",
            2, "PickVisualMedia.ImageAndVideo".toRegex().findAll(tab).count(),
        )
    }

    @Test
    fun composeEntryPickerRequestsImageAndVideo() {
        assertTrue(
            "the outside-compose Add-picture picker must request image+video",
            entries.contains("PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)"),
        )
    }

    @Test
    fun noEntryPointStillAsksImageOnly() {
        assertFalse("MessagesTab must not ask ImageOnly anywhere", tab.contains("PickVisualMedia.ImageOnly"))
        assertFalse("SmsRoleEntries must not ask ImageOnly anywhere", entries.contains("PickVisualMedia.ImageOnly"))
    }

    @Test
    fun allThreeEntryPointsShareThePickerHelperContract() {
        assertEquals(
            "one picker helper request per entry point, no forked pickers",
            3,
            "PickVisualMediaRequest\\(".toRegex().findAll(tab + entries).count(),
        )
    }
}
