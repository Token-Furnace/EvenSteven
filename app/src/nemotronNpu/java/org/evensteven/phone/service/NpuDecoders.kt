package org.evensteven.phone.service

import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.sip.PcmTapDirection

/** What a decoder needs of its [NpuSession]; pure Kotlin, so a JVM test can play the service. */
internal interface NpuSideLink {
    val opened: Boolean
    val binderDead: Boolean
    fun isClosed(): Boolean
    fun enqueueAudio(side: Int, pcm: ByteArray, rateHz: Int): Boolean
    fun enqueueControl(what: Int, side: Int, mode: Int = 0)
    fun pollText(side: Int): List<NpuSession.TextMsg>
    fun pollError(side: Int): String?
    fun finishedSeq(side: Int): Long
    fun clearSide(side: Int)
}

/**
 * Makes the decoders of one call (#834) and owns the line numbers of both sides.
 *
 * The caption store drops a line whose number is already finished in this part
 * of the call. A new `:npu` process therefore must not count from 1 again:
 * that lost as many lines per side as the side had finished before (seen on
 * the S25: two lines on one side, all of them on the other).
 */
internal class NpuDecoders(private val policy: NpuRetryPolicy) {

    private val lineNumbers = PcmTapDirection.entries.associateWith { AtomicLong(LINES_START) }

    fun create(session: NpuSideLink): Map<PcmTapDirection, NpuNemotronDecoder> =
        PcmTapDirection.entries.associateWith { direction ->
            NpuNemotronDecoder(direction, session, policy, lineNumbers.getValue(direction))
        }

    private companion object {
        /**
         * Far above the numbers of ML Kit, which counts from 1: AUTO can move
         * from it to this engine in the middle of a call.
         */
        const val LINES_START = 1L shl 32
    }
}
