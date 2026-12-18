package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reducer tests for the pure carrier notification + quick-reply state:
 * thread grouping, MMS attachment summaries, blocked/screened sender
 * silence, lockscreen redaction, inline quick-reply validation and
 * optimistic send/mark-read/dismiss transitions. No Compose, no Android types.
 */
class CarrierMessageNotificationStateTest {

    private val baseState = CarrierMessageNotificationReducer.rebuild(emptyList())

    private fun smsInbound(
        threadKey: String = "thread-1",
        sender: String = "alice@example.com",
        body: String = "hello there",
        timestampMs: Long = 1_000L,
        isGroup: Boolean = false,
        isSuppressed: Boolean = false,
        kind: CarrierMessageKind = CarrierMessageKind.SMS,
        attachmentSummary: String = "",
    ): CarrierMessageNotificationState = CarrierMessageNotificationReducer.onInboundMessage(
        baseState,
        threadKey = threadKey,
        kind = kind,
        isGroup = isGroup,
        sender = sender,
        bodyPreview = body,
        timestampMs = timestampMs,
        attachmentSummary = attachmentSummary,
        isSuppressed = isSuppressed,
    )

    // ---------- Thread grouping + unread ----------

    @Test
    fun inboundSmsCreatesThreadWithUnreadOne() {
        val state = smsInbound()
        assertEquals(1, state.totalUnread)
        assertEquals(1, state.threads.size)
        assertEquals(1, state.threads[0].unreadCount)
        assertFalse(state.threads[0].dismissed)
        assertTrue(state.threads[0].shouldAlert)
    }

    @Test
    fun sameThreadInboundIncrementsUnreadCount() {
        val state1 = smsInbound()
        val state2 = CarrierMessageNotificationReducer.onInboundMessage(
            state1, "thread-1", CarrierMessageKind.SMS, false,
            "alice@example.com", "second message", 2_000L,
        )
        assertEquals(2, state2.totalUnread)
        assertEquals(1, state2.threads.size)
        assertEquals(2, state2.threads[0].unreadCount)
        assertEquals("second message", state2.threads[0].lastBodyPreview)
        assertEquals(2_000L, state2.threads[0].lastTimestampMs)
    }

    @Test
    fun distinctThreadsAreGroupedSeparatelyAndTotalUnreadSums() {
        val state = CarrierMessageNotificationReducer.onInboundMessage(
            smsInbound("thread-1", "alice@example.com", "a", 1_000L),
            "thread-2", CarrierMessageKind.SMS, false,
            "bob@example.com", "b", 2_000L,
        )
        assertEquals(2, state.totalUnread)
        assertEquals(2, state.threads.size)
        assertEquals("thread-1", state.threads[0].threadKey)
        assertEquals("thread-2", state.threads[1].threadKey)
    }

    // ---------- MMS attachment summaries ----------

    @Test
    fun mmsAttachmentSummaryPhotoIsOneImage() {
        assertEquals("Photo", AttachmentSummaryDerivation.of(attachmentCount = 1, imageCount = 1))
        assertEquals("Attachment", AttachmentSummaryDerivation.of(attachmentCount = 1, imageCount = 0))
        assertEquals("2 attachments", AttachmentSummaryDerivation.of(attachmentCount = 2, imageCount = 1))
        assertEquals("3 attachments", AttachmentSummaryDerivation.of(attachmentCount = 3, imageCount = 3))
        assertEquals("", AttachmentSummaryDerivation.of(attachmentCount = 0, imageCount = 0))
    }

    @Test
    fun mmsThreadRendersAttachmentSummaryNotBody() {
        val state = CarrierMessageNotificationReducer.onInboundMessage(
            baseState, "mms-1", CarrierMessageKind.MMS, false,
            "alice@example.com", "body text ignored for MMS", 1_000L,
            attachmentSummary = "Photo",
        )
        val thread = state.threads[0]
        assertEquals(CarrierMessageKind.MMS, thread.kind)
        assertEquals("Photo", thread.lastAttachmentSummary)
        assertEquals(1, thread.unreadCount)
        assertEquals(1, state.totalUnread)
    }

    // ---------- Group threads ----------

    @Test
    fun groupThreadFlagIsRecordedAndSurvivesMultipleMessages() {
        val state = CarrierMessageNotificationReducer.onInboundMessage(
            smsInbound("group-1", isGroup = true),
            "group-1", CarrierMessageKind.SMS, true,
            "alice@example.com", "second", 2_000L,
        )
        assertTrue(state.threads[0].isGroup)
        assertEquals(2, state.threads[0].unreadCount)
    }

    // ---------- Blocked / screened sender suppression ----------

    @Test
    fun screenedThreadDoesNotAlertOrIncrementUnread() {
        val state = smsInbound(isSuppressed = true)
        assertEquals(0, state.totalUnread)
        assertEquals(0, state.threads[0].unreadCount)
        assertTrue(state.threads[0].lastIsSuppressed)
        assertFalse(state.threads[0].shouldAlert)
        assertTrue(state.suppressedThreads().contains(state.threads[0]))
        assertFalse(state.shouldNotify)
        // Review HOLD #490: suppressed identity/timestamp blanked at record.
        assertEquals("", state.threads[0].lastSender)
        assertEquals(0L, state.threads[0].lastTimestampMs)
    }

    @Test
    fun screenedMessageOnExistingThreadDoesNotChangeUnreadOrAlert() {
        val withUnread = smsInbound("thread-1", "alice@example.com", "hi", 1_000L)
        assertEquals(1, withUnread.totalUnread)
        assertTrue(withUnread.threads[0].shouldAlert)

        val suppressed = CarrierMessageNotificationReducer.onInboundMessage(
            withUnread, "thread-1", CarrierMessageKind.SMS, false,
            "mallory@example.com", "spam body", 2_000L,
            isSuppressed = true,
        )
        assertEquals(1, suppressed.totalUnread)
        assertEquals(1, suppressed.threads[0].unreadCount)
        assertFalse(suppressed.threads[0].shouldAlert)
        assertTrue(suppressed.threads[0].lastIsSuppressed)
        assertEquals("", suppressed.threads[0].lastBodyPreview)
        // Review HOLD #490: prior allowed sender/timestamp blanked too.
        assertEquals("", suppressed.threads[0].lastSender)
        assertEquals(0L, suppressed.threads[0].lastTimestampMs)
    }

    @Test
    fun suppressedThenFreshMessageReArmsThreadAndUnread() {
        val suppressed = smsInbound("thread-1", isSuppressed = true)
        val fresh = CarrierMessageNotificationReducer.onInboundMessage(
            suppressed, "thread-1", CarrierMessageKind.SMS, false,
            "alice@example.com", "fresh", 2_000L,
        )
        assertEquals(1, fresh.totalUnread)
        assertEquals(1, fresh.threads[0].unreadCount)
        assertFalse(fresh.threads[0].lastIsSuppressed)
        assertTrue(fresh.threads[0].shouldAlert)
    }

    // ---------- Lockscreen privacy ----------

    @Test
    fun publicPrivacyShowsSenderBodyTimestamp() {
        val state = smsInbound("thread-1", "alice@example.com", "hello world", 5_000L)
        val preview = state.previewFor("thread-1", PrivacyMode.PUBLIC)
        assertNotNull(preview)
        assertEquals("alice@example.com", preview!!.sender)
        assertEquals("hello world", preview.bodyPreview)
        assertEquals(5_000L, preview.timestampMs)
    }

    @Test
    fun redactedPrivacyHidesSenderBodyTimestampAttachmentSummary() {
        val state = smsInbound("thread-1", "alice@example.com", "secret body", 5_000L,
            attachmentSummary = "Photo")
        val preview = state.previewFor("thread-1", PrivacyMode.REDACTED)
        assertNotNull(preview)
        assertEquals("[Redacted]", preview!!.sender)
        assertEquals("[Hidden]", preview.bodyPreview)
        assertEquals("[Hidden]", preview.attachmentSummary)
        assertEquals(0L, preview.timestampMs)

        val mmsState = CarrierMessageNotificationReducer.onInboundMessage(
            baseState, "mms-1", CarrierMessageKind.MMS, false,
            "alice@example.com", "", 5_000L,
            attachmentSummary = "Photo",
        )
        val mmsPreview = mmsState.previewFor("mms-1", PrivacyMode.REDACTED)
        assertNotNull(mmsPreview)
        assertEquals("[Hidden]", mmsPreview!!.attachmentSummary)
        assertEquals("[Redacted]", mmsPreview.sender)
    }

    @Test
    fun redactedPreviewIsNeverEmpty() {
        val state = smsInbound()
        val preview = state.previewFor("thread-1", PrivacyMode.REDACTED)
        assertTrue("redacted sender must not be blank", preview!!.sender.isNotBlank())
        assertTrue("redacted body must not be blank", preview.bodyPreview.isNotBlank())
        assertTrue("redacted timestamp must not equal raw", preview.timestampMs == 0L)
    }

    // ---------- Quick-reply validation ----------

    @Test
    fun validQuickReplyIsArmed() {
        val state = smsInbound()
        val step = CarrierMessageNotificationReducer.onQuickReplyDraft(
            state, "thread-1", "  hi there  ",
        )
        assertFalse(step.quickReplyRejected)
        assertEquals(CarrierMessageNotificationEffect.QUICK_REPLY, step.effect)
        assertNotNull(step.state.quickReplyDraft)
        assertEquals("  hi there  ", step.state.quickReplyDraft!!.text)
    }

    @Test
    fun blankQuickReplyIsRejected() {
        val state = smsInbound()
        val step = CarrierMessageNotificationReducer.onQuickReplyDraft(
            state, "thread-1", "",
        )
        assertTrue(step.quickReplyRejected)
        assertEquals(CarrierMessageNotificationEffect.NONE, step.effect)
        assertNull(step.state.quickReplyDraft)
    }

    @Test
    fun whitespaceOnlyQuickReplyIsRejected() {
        val state = smsInbound()
        for (text in listOf("   ", "\t\n", " \n ")) {
            val step = CarrierMessageNotificationReducer.onQuickReplyDraft(
                state, "thread-1", text,
            )
            assertTrue("expected rejection for '$text'", step.quickReplyRejected)
            assertNull(step.state.quickReplyDraft)
        }
    }

    @Test
    fun quickReplySentClearsDraft() {
        val state = smsInbound()
        val armed = CarrierMessageNotificationReducer.onQuickReplyDraft(
            state, "thread-1", "ok",
        ).state
        assertNotNull(armed.quickReplyDraft)
        val sent = CarrierMessageNotificationReducer.onQuickReplySent(armed)
        assertNull(sent.quickReplyDraft)
        // Thread unread is unchanged: the user hasn't opened the thread
        assertEquals(1, sent.threads[0].unreadCount)
    }

    @Test
    fun quickReplySentWithNoDraftIsIdempotent() {
        val state = smsInbound()
        val sent = CarrierMessageNotificationReducer.onQuickReplySent(state)
        assertEquals(state, sent)
    }

    // ---------- Mark-read / open / dismiss ----------

    @Test
    fun markReadClearsUnreadButKeepsPreview() {
        val state = smsInbound("thread-1", body = "keep me", timestampMs = 1_000L)
        val read = CarrierMessageNotificationReducer.onMarkRead(state, "thread-1")
        assertEquals(0, read.threads[0].unreadCount)
        assertTrue(read.threads[0].dismissed)
        assertEquals(0, read.totalUnread)
        assertEquals("keep me", read.threads[0].lastBodyPreview)
        assertFalse(read.threads[0].shouldAlert)
    }

    @Test
    fun threadOpenedClearsUnreadPreviewAndDraft() {
        val state = smsInbound("thread-1", body = "hello", timestampMs = 1_000L)
            .copy(quickReplyDraft = QuickReplyDraft("thread-1", "reply"))
        val opened = CarrierMessageNotificationReducer.onThreadOpened(state, "thread-1")
        assertEquals(0, opened.threads[0].unreadCount)
        assertTrue(opened.threads[0].dismissed)
        assertEquals("", opened.threads[0].lastBodyPreview)
        assertNull(opened.quickReplyDraft)
    }

    @Test
    fun markReadClearsQuickReplyDraft() {
        val state = smsInbound("thread-1")
            .copy(quickReplyDraft = QuickReplyDraft("thread-1", "reply"))
        val read = CarrierMessageNotificationReducer.onMarkRead(state, "thread-1")
        assertNull(read.quickReplyDraft)
    }

    @Test
    fun markReadOnUnknownThreadIsNoOp() {
        val state = smsInbound()
        val read = CarrierMessageNotificationReducer.onMarkRead(state, "no-such-thread")
        assertEquals(state, read)
    }

    @Test
    fun dismissIsSameAsOpen() {
        val state = smsInbound("thread-1", body = "hello")
        val dismissed = CarrierMessageNotificationReducer.onDismiss(state, "thread-1")
        assertEquals(0, dismissed.threads[0].unreadCount)
        assertTrue(dismissed.threads[0].dismissed)
        assertEquals("", dismissed.threads[0].lastBodyPreview)
    }

    // ---------- Privacy toggle ----------

    @Test
    fun privacyToggleIsReflected() {
        val state = smsInbound()
        val redacted = CarrierMessageNotificationReducer.onPrivacyChanged(
            state, PrivacyMode.REDACTED,
        )
        assertEquals(PrivacyMode.REDACTED, redacted.privacy)
        assertEquals("[Redacted]", redacted.previewFor("thread-1")!!.sender)
    }

    // ---------- MMS thread-mark-read/open ----------

    @Test
    fun mmsThreadMarkReadClearsAttachmentSummary() {
        val state = CarrierMessageNotificationReducer.onInboundMessage(
            baseState, "mms-1", CarrierMessageKind.MMS, false,
            "alice@example.com", "body", 1_000L,
            attachmentSummary = "Photo",
        )
        val opened = CarrierMessageNotificationReducer.onThreadOpened(state, "mms-1")
        assertEquals(0, opened.threads[0].unreadCount)
        assertEquals("", opened.threads[0].lastAttachmentSummary)
    }

    // ---------- State toString privacy ----------

    @Test
    fun stateAndPreviewToStringHideSenderBodyAttachmentRawTimestamp() {
        val state = smsInbound("thread-1", "alice-secret", "secret body", 5_000L)
        val rendered = state.toString() +
            state.previewFor("thread-1", PrivacyMode.PUBLIC).toString() +
            state.threads[0].toString()
        assertFalse("sender leaked", rendered.contains("alice-secret"))
        assertFalse("body leaked", rendered.contains("secret body"))
        assertFalse("attachment summary leaked", rendered.contains("Photo"))
        assertFalse("raw timestamp leaked", rendered.contains("5000"))
    }

    @Test
    fun redactedToStringHidesRedactedPlaceholdersOnly() {
        val state = smsInbound("thread-1", "alice-secret", "secret body", 5_000L)
        val preview = state.previewFor("thread-1", PrivacyMode.REDACTED)!!
        val rendered = preview.toString()
        assertFalse(rendered.contains("alice-secret"))
        assertFalse(rendered.contains("secret body"))
        assertFalse(rendered.contains("5000"))
    }

    // ---------- Empty state ----------

    @Test
    fun emptyStateHasNoAlertsAndZeroUnread() {
        val state = CarrierMessageNotificationReducer.rebuild(emptyList())
        assertEquals(0, state.totalUnread)
        assertFalse(state.shouldNotify)
        assertTrue(state.alertThreads().isEmpty())
        assertTrue(state.suppressedThreads().isEmpty())
        assertTrue(state.mmsThreads().isEmpty())
    }
}
