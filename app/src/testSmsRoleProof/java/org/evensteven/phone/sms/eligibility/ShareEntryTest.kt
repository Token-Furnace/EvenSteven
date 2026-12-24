package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1152: what another app's ACTION_SEND share asks of EvenSteven, read without a device. */
class ShareEntryTest {

    private fun share(
        action: String = SHARE_ACTION_SEND,
        type: String? = null,
        stream: String? = null,
        caption: String? = null
    ) = shareEntryOf(action, type, stream, caption)

    @Test
    fun aJpegStreamIsAPictureWithItsCaptionWords() {
        assertEquals(ShareEntry.Picture("content://photos/1", "look at this"), share(type = "image/jpeg", stream = "content://photos/1", caption = "look at this"))
    }

    @Test
    fun aGifStreamIsAPictureWithoutCaptionWords() {
        assertEquals(ShareEntry.Picture("content://gif/2", null), share(type = "image/gif", stream = "content://gif/2"))
    }

    @Test
    fun theTypeIsCaseInsensitive() {
        assertEquals(ShareEntry.Picture("content://p/3", null), share(type = "IMAGE/JPEG", stream = "content://p/3"))
    }

    @Test
    fun anUnsupportedMimeWithAStreamIsRefused() {
        assertEquals(ShareEntry.Refused, share(type = "video/mp4", stream = "content://vid/4"))
        assertEquals(ShareEntry.Refused, share(type = "application/pdf", stream = "content://doc/5"))
        assertEquals(ShareEntry.Refused, share(type = "", stream = "content://x/6"))
        assertEquals(ShareEntry.Refused, share(stream = "content://x/7"))
        assertEquals(ShareEntry.Refused, share(type = "image/png", stream = "content://png/9"))
    }

    @Test
    fun aMissingStreamWithAnImageTypeIsRefused() {
        assertEquals(ShareEntry.Refused, share(type = "image/jpeg"))
        assertEquals(ShareEntry.Refused, share(type = "image/jpeg", stream = ""))
    }

    @Test
    fun aTextOnlyShareIsComposeTextWithItsWords() {
        assertEquals(ShareEntry.Text("hello"), share(type = "text/plain", caption = "hello"))
        assertEquals(ShareEntry.Text(null), share(type = ""))
        assertEquals(ShareEntry.Text(null), share())
        assertEquals(ShareEntry.Text(null), share(type = "text/plain"))
    }

    @Test
    fun anUnsupportedMimeWithoutAStreamIsRefused() {
        assertEquals(ShareEntry.Refused, share(type = "application/pdf"))
        assertEquals(ShareEntry.Refused, share(type = "video/mp4"))
    }

    @Test
    fun otherActionsAreNotShares() {
        assertEquals(ShareEntry.Refused, share(action = "android.intent.action.SENDTO"))
        assertEquals(ShareEntry.Refused, share(action = "android.intent.action.VIEW", type = "image/jpeg", stream = "content://p/1"))
    }

    @Test
    fun aBlankCaptionIsCarriedAsNull() {
        assertEquals(ShareEntry.Picture("content://p/8", null), share(type = "image/jpeg", stream = "content://p/8", caption = "   "))
        assertEquals(ShareEntry.Text(null), share(type = "text/plain", caption = ""))
    }

    /** The Activity assembles the intent fields itself; every read is crash-guarded (#1152 grant/parse edge). */
    @Test
    fun shareParsingIsCrashGuarded() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(java.io.File(path), java.io.File("app/$path")).first { it.exists() }.readText()
        val share = source.substringAfter("private fun shareFromEntry(intent: Intent)").substringBefore("override fun onSaveInstanceState(")
        assertTrue(share.contains("intent.extras?.get(Intent.EXTRA_STREAM)"))
        assertTrue(share.contains("runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }"))
        assertFalse(share.contains("intent.getParcelableExtra"))
    }
}
