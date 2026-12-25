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

    /** #1152 D1/D5 wiring: the cache copy runs before the entry activity finishes, and the sender uri never travels as a bare string. */
    @Test
    fun shareWiringCopiesToCacheBeforeFinish() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(java.io.File(path), java.io.File("app/$path")).first { it.exists() }.readText()
        val entry = source.substringAfter("private fun shareFromEntry(intent: Intent)").substringBefore("override fun onSaveInstanceState(")
        assertTrue(entry.contains("shareCachePicture(entry.uri, type.orEmpty().lowercase(), deliveryId)"))
        assertTrue(entry.contains("shareOpenCompose(cache, entry.caption, deliveryId)"))
        assertTrue(entry.indexOf("shareCachePicture(") < entry.indexOf("startActivity("))
        assertFalse(entry.contains("EXTRA_SHARE_STREAM, entry.uri"))
        assertTrue(source.contains("putExtra(MainActivity.EXTRA_SHARE_STREAM, uri)"))
        assertTrue(source.contains("putExtra(MainActivity.EXTRA_SHARE_CAPTION, words ?: \"\")"))
        assertTrue(source.contains("putExtra(MainActivity.EXTRA_SHARE_ID, deliveryId)"))
        assertTrue(source.contains("MmsWire.readBounded(input, SHARE_COPY_MAX_BYTES)"))
        assertTrue(source.contains("FileProvider.getUriForFile(this, packageName + \".mmspdu\""))
        assertTrue(source.contains("file.writeBytes(bytes)"))
        assertTrue(source.contains("internal const val SHARE_COPY_MAX_BYTES = 16 * 1024 * 1024"))
        // round3: per-delivery cache file (unique uri per reshare) and empty bytes refuse.
        assertTrue(source.contains("File(dir, \"share_picture_\${deliveryId.take(12)}.\$ext\")"))
        assertTrue(source.contains("if (bytes.isEmpty()) return@runCatching null"))
    }

    /** #1152 D5: refusal is Toast plus finish, nothing forwarded. */
    @Test
    fun shareRefusalIsToastAndFinish() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(java.io.File(path), java.io.File("app/$path")).first { it.exists() }.readText()
        val refused = source.substringAfter("ShareEntry.Refused -> {").substringBefore("is ShareEntry.Picture ->")
        assertTrue(refused.contains("Toast.makeText(this, R.string.messages_mms_unsupported_attachment, Toast.LENGTH_LONG).show()"))
        assertTrue(refused.contains("finish()"))
        assertFalse(refused.contains("startActivity"))
        // round3: the unreadable/oversize/empty copy branch refuses with the same visible message.
        val unreadable = source.substringAfter("SHARE category=unreadable_picture").substringBefore("shareOpenCompose(cache")
        assertTrue(unreadable.contains("Toast.makeText(this, R.string.messages_mms_unsupported_attachment, Toast.LENGTH_LONG).show()"))
        assertTrue(unreadable.contains("finish()"))
        assertFalse(unreadable.contains("startActivity"))
    }

    /** #1152 D3/D5: consume-once delivery id, parse precedence, cache cleanup on dismiss. */
    @Test
    fun shareMainActivityWiring() {
        fun read(name: String): String {
            val path = "src/main/java/org/evensteven/phone/ui/$name"
            return listOf(java.io.File(path), java.io.File("app/$path")).first { it.exists() }.readText()
        }
        val main = read("MainActivity.kt")
        val shareBranch = main.indexOf("intent.hasExtra(EXTRA_SHARE_STREAM)")
        val router = main.indexOf("MainIntentRouter.routeNullable")
        assertTrue(shareBranch >= 0 && router > shareBranch)
        assertTrue(main.contains("shareDeliveryConsumed(id)"))
        assertTrue(main.contains("ShareRequest(uri, caption, id)"))
        assertTrue(main.contains("deliveryId?.let { shareRememberConsumed(it) }"))
        assertTrue(main.contains("\"evensteven_share_consumed\""))
        assertTrue(main.contains("SHARE_CONSUMED_KEPT = 32"))
        assertTrue(main.contains("\"ordered_consumed\""))
        assertTrue(main.contains("joinToString(\",\")).commit()"))
        assertTrue(main.contains("initialShareId = shareDeliveryId"))
        assertFalse(main.contains("clearShareCache"))
        val tab = read("messages/MessagesTab.kt")
        assertTrue(tab.contains("""val shareIdentity = (initialPictureUri ?: "") + "|" + (initialCaption ?: "") + "|" + (initialShareId ?: "")"""))
        assertTrue(tab.contains("rememberSaveable(\n        shareIdentity,"))
        assertTrue(tab.contains("record = null,"))
        assertTrue(tab.contains("out.copy(attachedPicture = initialPictureUri, draftStarted = true)"))
        assertTrue(tab.contains("out.copy(body = initialCaption)"))
        assertTrue(tab.contains("initialShareId != null"))
        // round4: guard-before-forget ordering in the dialog dismiss span, scoped clear only.
        val dismissTab = tab.substringAfter("val token = sendToken").substringBefore("dismissWithClear()")
        assertTrue(dismissTab.contains("NewMessageSends.shared.isOutstanding(token)"))
        assertTrue(dismissTab.indexOf("isOutstanding(token)") < dismissTab.indexOf("::forget"))
        assertTrue(dismissTab.contains("scopedShareCacheClear(dialogContext, it)"))
        assertTrue(tab.contains("share_picture_\${it}."))
        assertTrue(main.contains(".takeLast(SHARE_CONSUMED_KEPT)"))
        // round5: send-terminal branches clear scoped immediately, retryable failure does not.
        val dispatched = tab.substringAfter("is VoipMessageSendResult.Dispatched -> {").substringBefore("is VoipMessageSendResult.Failed ->")
        assertTrue(dispatched.contains("clearShareScopedTerminal()"))
        assertTrue(dispatched.indexOf("clearShareScopedTerminal()") < dispatched.indexOf("dismissWithClear()"))
        val mayHaveLeft = tab.substringAfter("if (res.storedInThread) onOpenThread(payload.accountId, payload.target, \"\")").substringBefore("} else {")
        assertTrue(mayHaveLeft.contains("clearShareScopedTerminal()"))
        assertTrue(mayHaveLeft.indexOf("clearShareScopedTerminal()") < mayHaveLeft.indexOf("dismissWithClear()"))
        val retryable = tab.substringAfter("NewMessageUiEvent.SendFailed(res.reason)").substringBefore("\n                true")
        assertFalse(retryable.contains("clearShareScopedTerminal()"))
        assertTrue(tab.contains("fun clearShareScopedTerminal()"))
        val composer = read("messages/MessagesComposer.kt")
        assertTrue(composer.contains("produceState<ImageBitmap?>(null, uri)"))
    }
}
