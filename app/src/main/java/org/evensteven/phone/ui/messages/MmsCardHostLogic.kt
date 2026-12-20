package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.InboundMmsMessage
import org.evensteven.smsprovider.InboundMmsRecord
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsTransferFailure

/**
 * Pure, Android-free card-host logic (issue #42 residual Messages wiring).
 *
 * Everything here maps one registry [InboundMmsRecord] onto what
 * [MmsCardHost] renders through [MmsMessageUiState]: the body text, the
 * first image sequence whose retained bytes become the card picture, and
 * the sync event that folds a record's settled transfer state back into
 * the user's lineage without double-reducing user actions.
 *
 * No Android types, no Compose, no holder access: unit-testable on the JVM.
 */
object MmsCardHostLogic {

    /**
     * Body text of [message]: every TEXT part's inline text joined by a
     * newline, in sequence order. Parts without inline text (or non-TEXT
     * parts) contribute nothing. Null when nothing is left — the card then
     * renders no text bubble.
     */
    fun mmsTextOf(message: InboundMmsMessage): String? =
        message.parts
            .filter { it.part.type == MmsPartType.TEXT }
            .mapNotNull { it.part.text }
            .joinToString("\n")
            .ifBlank { null }

    /**
     * Sequence index of [message]'s first IMAGE part in sequence order,
     * or null when the message carries no image. The host reads that
     * sequence's retained bytes for the card picture (READY only).
     */
    fun mmsFirstImageSequence(message: InboundMmsMessage): Int? =
        message.parts.firstOrNull { it.part.type == MmsPartType.IMAGE }?.sequence

    /**
     * The one sync event folding [record]'s settled transfer state into
     * the user's [lineage], or null when nothing changed that the lineage
     * has not already folded in.
     *
     * Mappings, in order:
     * - record READY while the lineage still shows DOWNLOADING ->
     *   [MmsMessageUiEvent.DownloadSucceeded];
     * - record FAILED while DOWNLOADING -> [MmsMessageUiEvent.DownloadFailed]
     *   carrying the record's failure category (fallback FETCH_FAILED when
     *   the record somehow carries none);
     * - record UNAVAILABLE while the lineage is anything but UNAVAILABLE ->
     *   [MmsMessageUiEvent.AccessRevoked].
     *
     * Everything else (including a record state the lineage already
     * reflects, and READY/FAILED outside a DOWNLOADING lineage) syncs
     * nothing; the reducer no-ops wrong-state events anyway, so applying
     * this repeatedly is safe.
     */
    fun syncEventFor(
        lineage: MmsMessageUiState,
        record: InboundMmsRecord,
    ): MmsMessageUiEvent? {
        val state = record.transferState
        return when {
            state == InboundMmsTransferState.READY &&
                lineage.transferState == InboundMmsTransferState.DOWNLOADING ->
                MmsMessageUiEvent.DownloadSucceeded

            state == InboundMmsTransferState.FAILED &&
                lineage.transferState == InboundMmsTransferState.DOWNLOADING ->
                MmsMessageUiEvent.DownloadFailed(record.failure ?: MmsTransferFailure.FETCH_FAILED)

            state == InboundMmsTransferState.UNAVAILABLE &&
                lineage.transferState != InboundMmsTransferState.UNAVAILABLE ->
                MmsMessageUiEvent.AccessRevoked

            else -> null
        }
    }
}
