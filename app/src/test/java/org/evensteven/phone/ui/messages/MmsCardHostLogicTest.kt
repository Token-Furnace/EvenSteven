package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.FakeMmsContentFetcher
import org.evensteven.smsprovider.FakeMmsProviderAdapter
import org.evensteven.smsprovider.InboundMmsMessage
import org.evensteven.smsprovider.InboundMmsRecord
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsFetchResult
import org.evensteven.smsprovider.MmsPart
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsTransferController
import org.evensteven.smsprovider.MmsTransferFailure
import org.evensteven.smsprovider.SequencedMmsPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure logic tests for [MmsCardHostLogic]: body text, first image
 * sequence and the record->lineage sync mapping. No Compose, no Android.
 */
class MmsCardHostLogicTest {

    private fun text(sequence: Int, text: String?): SequencedMmsPart = SequencedMmsPart(
        sequence,
        MmsPart(MmsPartType.TEXT, "text/plain", 1, text = text),
    )

    private fun image(sequence: Int): SequencedMmsPart = SequencedMmsPart(
        sequence,
        MmsPart(MmsPartType.IMAGE, "image/jpeg", 2),
    )

    private fun message(
        parts: List<SequencedMmsPart>,
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
    ): InboundMmsMessage = InboundMmsMessage.create(
        senderId = "s",
        recipientIds = listOf("r"),
        subscriptionId = 1,
        transactionId = "t",
        messageId = "m",
        parts = parts,
        transferState = state,
        failure = failure,
    )

    private fun record(
        parts: List<SequencedMmsPart> = listOf(text(0, "hello")),
        state: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        failure: MmsTransferFailure? = null,
    ): InboundMmsRecord {
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
        )
        return controller.onDelivery(
            InboundMmsMessage.create(
                senderId = "s",
                recipientIds = listOf("r"),
                subscriptionId = 1,
                transactionId = "t",
                messageId = "m",
                parts = parts,
                transferState = state,
                failure = failure,
            ),
        )
    }

    @Test
    fun textJoinConcatenatesTextPartsInSequenceOrder() {
        val msg = message(
            listOf(
                image(0),
                text(1, "first"),
                SequencedMmsPart(2, MmsPart(MmsPartType.APPLICATION, "application/pdf", 3)),
                text(3, null),
                text(4, "second"),
            ),
        )

        assertEquals("first\nsecond", MmsCardHostLogic.mmsTextOf(msg))
    }

    @Test
    fun textOfSingleBlankTextPartIsNull() {
        val msg = message(listOf(text(0, "")))

        assertNull(MmsCardHostLogic.mmsTextOf(msg))
    }

    @Test
    fun textOfMessageWithoutInlineTextIsNull() {
        val msg = message(listOf(text(0, null), image(1)))

        assertNull(MmsCardHostLogic.mmsTextOf(msg))
    }

    @Test
    fun firstImageSequencePicksEarliestImageInSequenceOrder() {
        val msg = message(listOf(text(0, "x"), image(1), text(2, "y"), image(3)))

        assertEquals(1, MmsCardHostLogic.mmsFirstImageSequence(msg))
    }

    @Test
    fun firstImageSequenceIsNullWithoutImage() {
        val msg = message(listOf(text(0, "x")))

        assertNull(MmsCardHostLogic.mmsFirstImageSequence(msg))
    }

    @Test
    fun syncReadyWhileDownloadingYieldsDownloadSucceeded() {
        val rec = record(state = InboundMmsTransferState.READY)
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )

        assertEquals(
            MmsMessageUiEvent.DownloadSucceeded,
            MmsCardHostLogic.syncEventFor(lineage, rec),
        )
    }

    @Test
    fun syncFailedWhileDownloadingYieldsDownloadFailedWithRecordFailure() {
        val rec = record(
            state = InboundMmsTransferState.FAILED,
            failure = MmsTransferFailure.INTERRUPTED,
        )
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )

        assertEquals(
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.INTERRUPTED),
            MmsCardHostLogic.syncEventFor(lineage, rec),
        )
    }

    @Test
    fun syncFailedWithoutFailureFallsBackToFetchFailed() {
        val rec = record(state = InboundMmsTransferState.FAILED, failure = null)
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )

        assertEquals(
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.FETCH_FAILED),
            MmsCardHostLogic.syncEventFor(lineage, rec),
        )
    }

    @Test
    fun syncCancelledByControllerMapsToDownloadFailedCancelled() {
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
        )
        val adapter = FakeMmsProviderAdapter(controller)
        val rec = adapter.deliver(
            senderId = "s",
            recipientIds = listOf("r"),
            subscriptionId = 1,
            transactionId = "t",
            messageId = "m",
            parts = listOf(text(0, "hello")),
        )
        val cancelled = controller.cancel(1, "t")!!

        assertEquals(InboundMmsTransferState.FAILED, cancelled.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, cancelled.failure)
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )
        assertEquals(
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.CANCELLED),
            MmsCardHostLogic.syncEventFor(lineage, cancelled),
        )
    }

    @Test
    fun postIoDownloadSettleSyncsFailedThenRetryOfferedReducerAndSyncLogicOnly() {
        // Logic-level walk of the post-fix settle sequence: the host's
        // DownloadNow reduce leaves the lineage DOWNLOADING, the controller
        // download settles FAILED, syncEventFor yields DownloadFailed and the
        // reduce offers Retry. This exercises reducer + syncEventFor logic
        // only — NOT the Compose refresh tick itself (no Compose test infra
        // in this tree; the tick-triggered recomposition that folds this
        // mapping is device/emulator-owed).
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
        )
        val rec = controller.onDelivery(
            InboundMmsMessage.create(
                senderId = "s",
                recipientIds = listOf("r"),
                subscriptionId = 1,
                transactionId = "t",
                messageId = "m",
                parts = listOf(text(0, "hello")),
            ),
        )
        assertEquals(InboundMmsTransferState.PENDING_DOWNLOAD, rec.transferState)

        // Host DownloadNow reduce: lineage DOWNLOADING + START_DOWNLOAD.
        var lineage = MmsMessageUiState.from(rec)
        val start = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.DownloadNow)
        assertEquals(InboundMmsTransferState.DOWNLOADING, start.state.transferState)
        assertEquals(MmsMessageUiEffect.START_DOWNLOAD, start.effect)
        lineage = start.state

        // Controller download settles FAILED(FETCH_FAILED) while IO runs.
        controller.download(1, "t")
        assertEquals(InboundMmsTransferState.FAILED, rec.transferState)
        assertEquals(MmsTransferFailure.FETCH_FAILED, rec.failure)

        // syncEventFor folds it exactly once the tick-triggered recomposition
        // re-runs this mapping; reduce lands FAILED and offers Retry.
        assertEquals(
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.FETCH_FAILED),
            MmsCardHostLogic.syncEventFor(lineage, rec),
        )
        val failed = MmsMessageUiReducer.reduce(
            lineage,
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.FETCH_FAILED),
        )
        assertEquals(InboundMmsTransferState.FAILED, failed.state.transferState)
        assertEquals(MmsTransferFailure.FETCH_FAILED, failed.state.failure)
        assertEquals(MmsMessageUiEffect.NONE, failed.effect)
        assertEquals(MmsMessagePrimaryAction.RETRY, failed.state.primaryAction)
    }

    @Test
    fun postIoCancelWhileDownloadingSyncsCancelledThenRetryOfferedReducerAndSyncLogicOnly() {
        // Logic-level walk of Cancel while DOWNLOADING: the controller settles
        // FAILED(CANCELLED), syncEventFor yields DownloadFailed(CANCELLED) and
        // the reduce offers Retry. Reducer + syncEventFor logic only — NOT the
        // Compose tick itself (Cancel's only recomposition trigger in the host;
        // no Compose test infra here, tick execution device/emulator-owed).
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
        )
        val rec = controller.onDelivery(
            InboundMmsMessage.create(
                senderId = "s",
                recipientIds = listOf("r"),
                subscriptionId = 1,
                transactionId = "t",
                messageId = "m",
                parts = listOf(text(0, "hello")),
            ),
        )

        // Lineage DOWNLOADING — what the host's DownloadNow reduce leaves
        // before Cancel is offered.
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )

        // Host Cancel IO: controller settles FAILED(CANCELLED), no reducer
        // event fabricated by the host itself.
        val cancelled = controller.cancel(1, "t")!!
        assertEquals(InboundMmsTransferState.FAILED, cancelled.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, cancelled.failure)

        assertEquals(
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.CANCELLED),
            MmsCardHostLogic.syncEventFor(lineage, cancelled),
        )
        val failed = MmsMessageUiReducer.reduce(
            lineage,
            MmsMessageUiEvent.DownloadFailed(MmsTransferFailure.CANCELLED),
        )
        assertEquals(InboundMmsTransferState.FAILED, failed.state.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, failed.state.failure)
        assertEquals(MmsMessagePrimaryAction.RETRY, failed.state.primaryAction)
    }

    @Test
    fun syncUnavailableOutsideUnavailableLineageYieldsAccessRevoked() {
        val rec = record(state = InboundMmsTransferState.UNAVAILABLE)
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.PENDING_DOWNLOAD,
        )

        assertEquals(
            MmsMessageUiEvent.AccessRevoked,
            MmsCardHostLogic.syncEventFor(lineage, rec),
        )
    }

    @Test
    fun syncNullWhenRecordStateAlreadyReflected() {
        val ready = record(state = InboundMmsTransferState.READY)
        val failed = record(
            state = InboundMmsTransferState.FAILED,
            failure = MmsTransferFailure.FETCH_FAILED,
        )
        val unavailable = record(state = InboundMmsTransferState.UNAVAILABLE)
        val pending = record(state = InboundMmsTransferState.PENDING_DOWNLOAD)

        assertNull(MmsCardHostLogic.syncEventFor(MmsMessageUiState.from(ready), ready))
        assertNull(MmsCardHostLogic.syncEventFor(MmsMessageUiState.from(failed), failed))
        assertNull(
            MmsCardHostLogic.syncEventFor(
                MmsMessageUiState.from(unavailable), unavailable,
            ),
        )
        assertNull(MmsCardHostLogic.syncEventFor(MmsMessageUiState.from(pending), pending))
        // Outside a DOWNLOADING lineage a settled READY/FAILED record syncs nothing.
        assertNull(
            MmsCardHostLogic.syncEventFor(
                MmsMessageUiState.from(ready).copy(
                    transferState = InboundMmsTransferState.PENDING_DOWNLOAD,
                ), ready,
            ),
        )
        assertNull(
            MmsCardHostLogic.syncEventFor(
                MmsMessageUiState.from(ready).copy(
                    transferState = InboundMmsTransferState.READY,
                ), failed,
            ),
        )
        // In-flight: record still pending while the user started a download.
        assertNull(
            MmsCardHostLogic.syncEventFor(
                MmsMessageUiState.from(pending).copy(
                    transferState = InboundMmsTransferState.DOWNLOADING,
                ), pending,
            ),
        )
    }

    @Test
    fun cancelThenDismissReleasesTempExactlyOnceAtHostFlow() {
        val released = mutableListOf<InboundMmsMessage>()
        val controller = MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = 1024,
            maxMessageBytes = 4096,
            releaseTemp = { released.add(it) },
        )
        val rec = controller.onDelivery(
            InboundMmsMessage.create(
                senderId = "s",
                recipientIds = listOf("r"),
                subscriptionId = 1,
                transactionId = "t",
                messageId = "m",
                parts = listOf(text(0, "hi")),
            ),
        )

        // Host Cancel: controller settles FAILED(CANCELLED) and releases temp once.
        val cancelled = controller.cancel(1, "t")!!
        assertEquals(InboundMmsTransferState.FAILED, cancelled.transferState)
        assertEquals(MmsTransferFailure.CANCELLED, cancelled.failure)
        assertEquals(1, released.size)

        // Host Dismiss: the reducer emits RELEASE_TEMP (first dismiss of the
        // lineage) and the host performs it through the seam — already spent,
        // so the fake release must not run twice.
        val lineage = MmsMessageUiState.from(rec).copy(
            transferState = InboundMmsTransferState.DOWNLOADING,
        )
        val step = MmsMessageUiReducer.reduce(lineage, MmsMessageUiEvent.Dismiss)
        assertEquals(MmsMessageUiEffect.RELEASE_TEMP, step.effect)
        assertFalse(controller.releaseTemp(1, "t"))
        assertEquals(1, released.size)
    }
}
