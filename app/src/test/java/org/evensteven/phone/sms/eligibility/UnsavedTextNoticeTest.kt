package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The not-saved notice is the only copy of its text, so a long text must
 * never be cut off inside one notification: chunking is lossless and the
 * glue posts every chunk as its own ongoing notice.
 */
class UnsavedTextNoticeTest {

    @Test
    fun shortTextIsOneChunk() {
        assertEquals(listOf("hello"), UnsavedTextNotice.chunks("hello"))
        assertEquals(listOf(""), UnsavedTextNotice.chunks(""))
    }

    @Test
    fun longTextChunksJoinBackExactly() {
        val body = "a".repeat(4500) + "tail"
        val chunks = UnsavedTextNotice.chunks(body)
        assertEquals(3, chunks.size)
        assertTrue(chunks.all { it.length <= UnsavedTextNotice.MAX_CHUNK_CHARS })
        assertEquals(body, chunks.joinToString(""))
    }

    @Test
    fun surrogatePairIsNeverSplitAcrossNotices() {
        // Emoji straddling the 2000-char boundary must stay whole in one chunk.
        val body = "a".repeat(1999) + "😀" + "b".repeat(100)
        val chunks = UnsavedTextNotice.chunks(body)
        assertEquals(body, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= UnsavedTextNotice.MAX_CHUNK_CHARS })
        assertTrue(chunks.any { it.contains("😀") })
    }

    @Test
    fun noticeTextMarksPartsOnlyWhenSeveral() {
        assertEquals("H\nhi", UnsavedTextNotice.noticeText("H", "hi", index = 0, total = 1))
        assertEquals("H\n(part 2/3)\nmid", UnsavedTextNotice.noticeText("H", "mid", index = 1, total = 3))
    }

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun gluePostsEveryChunkAsOngoingOnlyCopyNotice() {
        val runtime = readSource("AndroidSmsDeliveryRuntime.kt")
        val fn = runtime.substringAfter("internal fun postCarrierStorageFailureAlert(")
            .substringBefore("internal fun postCarrierAlert(")
        assertTrue("glue must chunk the unsaved text", fn.contains("UnsavedTextNotice.chunks"))
        assertTrue("each part is marked", fn.contains("UnsavedTextNotice.noticeText"))
        assertTrue("held notices stay put (ongoing)", fn.contains("setOngoing(true)"))
        assertTrue("held notices never auto-cancel away", fn.contains("setAutoCancel(false)"))
        assertTrue(
            "both held kinds carry the text, not only the no-copy kind",
            fn.contains("R.string.notif_sms_storage_failed") && fn.contains("R.string.notif_sms_not_saved"),
        )
        assertTrue(
            "app-start duty re-notices unacknowledged held rows",
            fn.contains("fun notifyHeldTexts") && fn.contains("unacknowledgedHeld()"),
        )
        val popup = readSource("HeldTextPopup.kt")
        assertTrue(
            "held heads-up uses its own HIGH channel",
            popup.contains("sms_held") && popup.contains("IMPORTANCE_HIGH"),
        )
        assertTrue(
            "held heads-up never auto-cancels away and opens the dialog",
            popup.contains("setAutoCancel(false)") && popup.contains("EXTRA_OPEN_HELD_TEXT"),
        )
        assertTrue(
            "no full-screen intent (Play policy)",
            !popup.contains("setFullScreenIntent"),
        )
        assertTrue(
            "each storage failure gets its own notice tag",
            fn.contains("\"sms_storage_failed:\" + System.nanoTime()"),
        )
        assertTrue(
            "kept-copy notices are role-gated; the carrying notice is not",
            fn.contains("AlertOutcome.Suppressed(\"role_lost\")") &&
                fn.contains("reason != STORE_SAVE_FAILED"),
        )
        assertTrue(
            "a throwing gate is recorded as gate_exception, not role_lost",
            fn.contains("AlertOutcome.Suppressed(\"gate_exception\")"),
        )
        assertTrue(
            "partial chunk posting withdraws what did post",
            fn.contains("manager.cancel(it, 0)"),
        )
    }
}
