package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.InboundMmsMessage
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPart
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsTransferFailure
import org.evensteven.smsprovider.SequencedMmsPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reducer tests for the pure MMS message UI state: state-to-action
 * mapping, disabled reasons and exactly-once temp release on
 * dismiss/role-loss. No Compose, no Android types.
 */
class MmsMessageUiStateTest {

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

    private fun message(
        parts: List<SequencedMmsPart> = listOf(
            SequencedMmsPart(0, textPart()),
            SequencedMmsPart(1, imagePart()),
        ),
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
    ): InboundMmsMessage = InboundMmsMessage.create(
        senderId = "alice-secret",
        recipientIds = listOf("bob-secret"),
        subscriptionId = 1,
        transactionId = "txn-secret-1",
        messageId = "msg-secret-1",
        parts = parts,
        transferState = state,
        failure = failure,
    )

    private fun state(
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
        parts: List<SequencedMmsPart> = listOf(
            SequencedMmsPart(0, textPart()),
            SequencedMmsPart(1, imagePart()),
        ),
    ): MmsMessageUiState = MmsMessageUiState.from(message(parts, state, failure))

    @Test
    fun pendingOffersDownloadNowAndDisablesOpenAsNotReady() {
        val ui = state()

        assertEquals(MmsMessagePrimaryAction.DOWNLOAD_NOW, ui.primaryAction)
        assertFalse(ui.canOpenAttachment)
        assertEquals(MmsOpenDisabledReason.NOT_READY, ui.openDisabledReason)
        assertNull(ui.failure)
        assertEquals(2, ui.previews.size)
        assertTrue(ui.hasAttachment)
    }

    @Test
    fun downloadNowStartsDownloadAndClearsFailure() {
        val step = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.DownloadNow)

        assertEquals(MmsMessageUiEffect.START_DOWNLOAD, step.effect)
        assertEquals(
            InboundMmsTransferState.DOWNLOADING, step.state.transferState)
        assertNull(step.state.primaryAction)
        assertEquals(
            MmsOpenDisabledReason.NOT_READY, step.state.openDisabledReason)
    }

    @Test
    fun downloadNowIsIgnoredOnceDownloading() {
        val downloading = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.DownloadNow).state

        val again = MmsMessageUiReducer.reduce(
            downloading, MmsMessageUiEvent.DownloadNow)

        assertEquals(MmsMessageUiEffect.NONE, again.effect)
        assertEquals(downloading, again.state)
    }

    @Test
    fun failedOffersRetryAndRetryRestartsDownload() {
        val failed = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.DownloadNow).state
        val failure = MmsMessageUiReducer.reduce(
            failed,
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.INTERRUPTED),
        )
        assertEquals(MmsMessageUiEffect.NONE, failure.effect)
        assertEquals(
            InboundMmsTransferState.FAILED, failure.state.transferState)
        assertEquals(MmsTransferFailure.INTERRUPTED, failure.state.failure)
        assertEquals(
            MmsMessagePrimaryAction.RETRY, failure.state.primaryAction)
        assertEquals(
            MmsOpenDisabledReason.NOT_READY, failure.state.openDisabledReason)

        val retry = MmsMessageUiReducer.reduce(
            failure.state, MmsMessageUiEvent.Retry)
        assertEquals(MmsMessageUiEffect.START_DOWNLOAD, retry.effect)
        assertEquals(
            InboundMmsTransferState.DOWNLOADING, retry.state.transferState)
        assertNull(retry.state.failure)
    }

    @Test
    fun spuriousLifecycleEventsOutsideDownloadingAreIgnored() {
        val ready = state(state = InboundMmsTransferState.READY)

        val started = MmsMessageUiReducer.reduce(
            ready, MmsMessageUiEvent.DownloadStarted)
        val succeeded = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.DownloadSucceeded)
        val failed = MmsMessageUiReducer.reduce(
            state(),
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.FETCH_FAILED),
        )

        assertEquals(ready, started.state)
        assertEquals(MmsMessageUiEffect.NONE, started.effect)
        assertEquals(
            InboundMmsTransferState.PENDING_DOWNLOAD,
            succeeded.state.transferState,
        )
        assertEquals(
            InboundMmsTransferState.PENDING_DOWNLOAD,
            failed.state.transferState,
        )
    }

    @Test
    fun readyWithAttachmentEnablesOpen() {
        val ui = state(state = InboundMmsTransferState.READY)

        assertTrue(ui.canOpenAttachment)
        assertNull(ui.openDisabledReason)
        assertNull(ui.primaryAction)
    }

    @Test
    fun readyTextOnlyDisablesOpenAsNoAttachment() {
        val ui = state(
            state = InboundMmsTransferState.READY,
            parts = listOf(SequencedMmsPart(0, textPart())),
        )

        assertFalse(ui.canOpenAttachment)
        assertEquals(MmsOpenDisabledReason.NO_ATTACHMENT, ui.openDisabledReason)
    }

    @Test
    fun unavailableDisablesOpenAsAccessUnavailable() {
        val ui = state(
            state = InboundMmsTransferState.UNAVAILABLE,
            failure = MmsTransferFailure.ACCESS_REVOKED,
        )

        assertFalse(ui.canOpenAttachment)
        assertEquals(
            MmsOpenDisabledReason.ACCESS_UNAVAILABLE, ui.openDisabledReason)
        assertNull(ui.primaryAction)
        assertFalse(ui.accessAvailable)
    }

    @Test
    fun accessRevokedEventMovesStateToUnavailable() {
        val step = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.AccessRevoked)

        assertEquals(MmsMessageUiEffect.NONE, step.effect)
        assertEquals(
            InboundMmsTransferState.UNAVAILABLE, step.state.transferState)
        assertEquals(
            MmsTransferFailure.ACCESS_REVOKED, step.state.failure)
        assertFalse(step.state.accessAvailable)
    }

    @Test
    fun dismissReleasesTempExactlyOnceAndBlocksActions() {
        val first = MmsMessageUiReducer.reduce(
            state(), MmsMessageUiEvent.Dismiss)
        assertEquals(MmsMessageUiEffect.RELEASE_TEMP, first.effect)
        assertTrue(first.state.dismissed)
        assertTrue(first.state.tempReleaseRequested)
        assertNull(first.state.primaryAction)
        assertEquals(
            MmsOpenDisabledReason.DISMISSED, first.state.openDisabledReason)

        val second = MmsMessageUiReducer.reduce(
            first.state, MmsMessageUiEvent.Dismiss)
        assertEquals(MmsMessageUiEffect.NONE, second.effect)

        val download = MmsMessageUiReducer.reduce(
            first.state, MmsMessageUiEvent.DownloadNow)
        assertEquals(MmsMessageUiEffect.NONE, download.effect)
    }

    @Test
    fun roleLossReleasesTempExactlyOnceAcrossDismissAndRoleLoss() {
        val lost = MmsMessageUiReducer.reduce(
            state(state = InboundMmsTransferState.READY),
            MmsMessageUiEvent.RoleLost,
        )
        assertEquals(MmsMessageUiEffect.RELEASE_TEMP, lost.effect)
        assertFalse(lost.state.accessAvailable)
        assertFalse(lost.state.canOpenAttachment)
        assertEquals(
            MmsOpenDisabledReason.ACCESS_UNAVAILABLE,
            lost.state.openDisabledReason,
        )

        val dismissed = MmsMessageUiReducer.reduce(
            lost.state, MmsMessageUiEvent.Dismiss)
        assertEquals(MmsMessageUiEffect.NONE, dismissed.effect)
        assertTrue(dismissed.state.dismissed)

        val lostAgain = MmsMessageUiReducer.reduce(
            dismissed.state, MmsMessageUiEvent.RoleLost)
        assertEquals(MmsMessageUiEffect.NONE, lostAgain.effect)
    }

    @Test
    fun uiStateToStringHidesParticipantsNamesLocatorsAndBody() {
        val ui = state(state = InboundMmsTransferState.READY)

        val rendered = ui.toString() +
            ui.previews.toString() +
            ui.threadKey.toString()
        for (secret in listOf(
            "secret body",
            "alice-secret",
            "bob-secret",
            "secret-note.txt",
            "secret-photo.jpg",
            "content://mms/secret-text",
            "content://mms/secret-photo",
        )) {
            assertFalse("$secret leaked into: $rendered", rendered.contains(secret))
        }
        assertTrue(ui.threadKey.value.startsWith("mms:1:"))
    }
}
