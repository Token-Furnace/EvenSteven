package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.InboundMmsMessage
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPart
import org.evensteven.smsprovider.MmsPartPreview
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsTransferFailure
import org.evensteven.smsprovider.SequencedMmsPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests wiring MmsMessageUiState into a render-ready display model.
 * No Android, no Compose, no Robolectric.
 */
class MmsMessageDisplayMapperTest {

    private fun textPart(): MmsPart = MmsPart(
        MmsPartType.TEXT,
        "text/plain",
        5,
        name = "secret-note.txt",
        location = "content://mms/secret-text",
        text = "secret body",
    )

    private fun imagePart(): MmsPart = MmsPart(
        MmsPartType.IMAGE,
        "image/jpeg",
        6,
        name = "secret-photo.jpg",
        location = "content://mms/secret-photo",
    )

    private fun audioPart(): MmsPart = MmsPart(
        MmsPartType.AUDIO,
        "audio/ogg",
        7,
        name = "secret-audio.ogg",
        location = "content://mms/secret-audio",
    )

    private fun videoPart(): MmsPart = MmsPart(
        MmsPartType.VIDEO,
        "video/mp4",
        8,
        name = "secret-video.mp4",
        location = "content://mms/secret-video",
    )

    private fun pdfPart(): MmsPart = MmsPart(
        MmsPartType.APPLICATION,
        "application/pdf",
        9,
        name = "secret-doc.pdf",
        location = "content://mms/secret-doc",
    )

    private fun message(
        parts: List<SequencedMmsPart> = listOf(
            SequencedMmsPart(0, textPart()),
            SequencedMmsPart(1, imagePart()),
        ),
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
        recipients: List<String> = listOf("bob-secret"),
    ): InboundMmsMessage = InboundMmsMessage.create(
        senderId = "alice-secret",
        recipientIds = recipients,
        subscriptionId = 1,
        transactionId = "txn-secret-1",
        messageId = "msg-secret-1",
        parts = parts,
        transferState = state,
        failure = failure,
    )

    private fun uiState(
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
        parts: List<SequencedMmsPart> = listOf(
            SequencedMmsPart(0, textPart()),
            SequencedMmsPart(1, imagePart()),
        ),
        recipients: List<String> = listOf("bob-secret"),
    ): MmsMessageUiState = MmsMessageUiState.from(message(parts, state, failure, recipients))

    @Test
    fun pendingDownloadMapsToDownloadNowActionAndNotReadyStatus() {
        val model = MmsMessageDisplayMapper.map(uiState())

        assertEquals(MmsTransferStatusKind.PENDING_DOWNLOAD, model.transferStatus)
        assertEquals(MmsActionKind.DOWNLOAD_NOW, model.action)
        assertEquals(MmsAttachmentBadgeKind.IMAGE, model.attachmentBadge)
        assertTrue(model.showAttachmentPlaceholder)
        assertFalse(model.canOpenAttachment)
        assertFalse(model.isGroup)
        assertEquals(2, model.participantCount)
    }

    @Test
    fun failedMapsToRetryAction() {
        val model = MmsMessageDisplayMapper.map(
            uiState(state = InboundMmsTransferState.FAILED, failure = MmsTransferFailure.FETCH_FAILED),
        )

        assertEquals(MmsTransferStatusKind.FAILED, model.transferStatus)
        assertEquals(MmsActionKind.RETRY, model.action)
        assertFalse(model.canOpenAttachment)
    }

    @Test
    fun readyAttachmentIsOpenableWithNoPrimaryAction() {
        val model = MmsMessageDisplayMapper.map(
            uiState(state = InboundMmsTransferState.READY),
        )

        assertEquals(MmsTransferStatusKind.READY, model.transferStatus)
        assertEquals(MmsActionKind.NONE, model.action)
        assertTrue(model.canOpenAttachment)
        assertTrue(model.showAttachmentPlaceholder)
    }

    @Test
    fun downloadingAndUnavailableHaveNoAction() {
        val downloading = MmsMessageDisplayMapper.map(
            uiState(state = InboundMmsTransferState.DOWNLOADING),
        )
        val unavailable = MmsMessageDisplayMapper.map(
            uiState(state = InboundMmsTransferState.UNAVAILABLE, failure = MmsTransferFailure.ACCESS_REVOKED),
        )

        assertEquals(MmsActionKind.NONE, downloading.action)
        assertEquals(MmsTransferStatusKind.DOWNLOADING, downloading.transferStatus)
        assertEquals(MmsActionKind.NONE, unavailable.action)
        assertEquals(MmsTransferStatusKind.UNAVAILABLE, unavailable.transferStatus)
    }

    @Test
    fun groupParticipantsMapToGroupSummaryModel() {
        val model = MmsMessageDisplayMapper.map(
            uiState(recipients = listOf("bob-secret", "carol-secret")),
        )

        assertTrue(model.isGroup)
        assertEquals(3, model.participantCount)
    }

    @Test
    fun attachmentBadgeMapsMimeTypesNeutrally() {
        assertEquals(MmsAttachmentBadgeKind.IMAGE, MmsMessageDisplayMapper.badgeForContentType("image/jpeg"))
        assertEquals(MmsAttachmentBadgeKind.AUDIO, MmsMessageDisplayMapper.badgeForContentType("audio/ogg"))
        assertEquals(MmsAttachmentBadgeKind.VIDEO, MmsMessageDisplayMapper.badgeForContentType("video/mp4"))
        assertEquals(MmsAttachmentBadgeKind.FILE, MmsMessageDisplayMapper.badgeForContentType("application/pdf"))
        assertEquals(MmsAttachmentBadgeKind.UNSUPPORTED, MmsMessageDisplayMapper.badgeForContentType("model/3mf"))
        assertEquals(MmsAttachmentBadgeKind.UNSUPPORTED, MmsMessageDisplayMapper.badgeForContentType(""))
        assertEquals(MmsAttachmentBadgeKind.NONE, MmsMessageDisplayMapper.badgeForContentType("text/plain"))
    }

    @Test
    fun attachmentBadgeSelectionUsesFirstNonTextPreview() {
        val image = MmsMessageDisplayMapper.attachmentBadgeFor(
            previews = listOf(
                MmsPartPreview(0, "text/plain", 1, "a.txt"),
                MmsPartPreview(1, "image/jpeg", 2, "b.jpg"),
            ),
            hasAttachment = true,
        )
        val audio = MmsMessageDisplayMapper.attachmentBadgeFor(
            listOf(MmsPartPreview(0, "audio/ogg", 2, "a.ogg")),
            hasAttachment = true,
        )
        val video = MmsMessageDisplayMapper.attachmentBadgeFor(
            listOf(MmsPartPreview(0, "video/mp4", 2, "a.mp4")),
            hasAttachment = true,
        )
        val file = MmsMessageDisplayMapper.attachmentBadgeFor(
            listOf(MmsPartPreview(0, "application/pdf", 2, "a.pdf")),
            hasAttachment = true,
        )
        val unsupported = MmsMessageDisplayMapper.attachmentBadgeFor(
            listOf(MmsPartPreview(0, "model/3mf", 2, "a.3mf")),
            hasAttachment = true,
        )
        val none = MmsMessageDisplayMapper.attachmentBadgeFor(emptyList(), hasAttachment = false)

        assertEquals(MmsAttachmentBadgeKind.IMAGE, image)
        assertEquals(MmsAttachmentBadgeKind.AUDIO, audio)
        assertEquals(MmsAttachmentBadgeKind.VIDEO, video)
        assertEquals(MmsAttachmentBadgeKind.FILE, file)
        assertEquals(MmsAttachmentBadgeKind.UNSUPPORTED, unsupported)
        assertEquals(MmsAttachmentBadgeKind.NONE, none)
    }

    @Test
    fun textOnlyReadyMessageHasNoAttachmentPlaceholderOrOpen() {
        val model = MmsMessageDisplayMapper.map(
            uiState(
                state = InboundMmsTransferState.READY,
                parts = listOf(SequencedMmsPart(0, textPart())),
            ),
        )

        assertEquals(MmsAttachmentBadgeKind.NONE, model.attachmentBadge)
        assertFalse(model.showAttachmentPlaceholder)
        assertFalse(model.canOpenAttachment)
    }

    @Test
    fun displayModelToStringDoesNotLeakSecrets() {
        val model = MmsMessageDisplayMapper.map(uiState())
        val rendered = model.toString()

        listOf(
            "alice-secret",
            "bob-secret",
            "carol-secret",
            "secret body",
            "secret-photo.jpg",
            "secret-note.txt",
            "secret-audio.ogg",
            "secret-video.mp4",
            "secret-doc.pdf",
            "content://mms/",
            "txn-secret-1",
            "msg-secret-1",
        ).forEach { secret ->
            assertFalse("model leaked '$secret': $rendered", rendered.contains(secret))
        }
    }
}
