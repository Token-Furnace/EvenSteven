package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption
import org.junit.Assert.assertEquals
import org.junit.Test

/** Issue #1566: an encrypted call that plays sound before the answer is not reported as plain. */
class EarlyMediaEncryptionCheckTest {

    private var nowMs = 0L
    private val tasks = mutableListOf<Pair<Long, () -> Unit>>()
    private val reports = mutableListOf<Pair<Long, SipMediaEncryption>>()
    private var encryption: SipMediaEncryption? = SipMediaEncryption.NONE
    private val check = EarlyMediaEncryptionCheck { delayMs, task -> tasks += (nowMs + delayMs) to task }

    private fun start(key: String = "a") = check.start(key, { encryption }) { reports += nowMs to it }

    private fun runUntil(endMs: Long) {
        while (true) {
            val next = tasks.filter { it.first <= endMs }.minByOrNull { it.first } ?: break
            tasks.remove(next)
            nowMs = next.first
            next.second()
        }
        nowMs = endMs
    }

    @Test
    fun srtpThatShowsUpAfterTheStateChangeIsNeverReportedAsPlain() {
        start()
        runUntil(60)
        encryption = SipMediaEncryption.SRTP
        runUntil(10_000)
        assertEquals(listOf(100L to SipMediaEncryption.SRTP), reports)
    }

    @Test
    fun encryptionThatIsAlreadyKnownIsReportedAtOnce() {
        encryption = SipMediaEncryption.SRTP
        start()
        runUntil(10_000)
        assertEquals(listOf(0L to SipMediaEncryption.SRTP), reports)
    }

    @Test
    fun plainSoundIsReportedOnceAfterOneSecond() {
        start()
        runUntil(999)
        assertEquals(emptyList<Any>(), reports)
        runUntil(10_000)
        assertEquals(listOf(1_000L to SipMediaEncryption.NONE), reports)
        assertEquals(0, tasks.size)
    }

    @Test
    fun anUpdateToPlainSoundIsReportedAtOnceAndCorrectedWhenItWasTooEarly() {
        encryption = SipMediaEncryption.SRTP
        start()
        runUntil(5_000)
        encryption = SipMediaEncryption.NONE
        start()
        runUntil(5_150)
        encryption = SipMediaEncryption.SRTP
        runUntil(20_000)
        assertEquals(
            listOf(
                0L to SipMediaEncryption.SRTP,
                5_000L to SipMediaEncryption.NONE,
                5_200L to SipMediaEncryption.SRTP,
            ),
            reports,
        )
    }

    @Test
    fun anAnsweredOrEndedCallGetsNoLateReport() {
        start()
        runUntil(300)
        encryption = null
        runUntil(10_000)
        encryption = SipMediaEncryption.NONE
        start("b")
        runUntil(10_300)
        check.forget("b")
        runUntil(20_000)
        assertEquals(emptyList<Any>(), reports)
    }

    @Test
    fun aSecondStartReplacesTheFirst() {
        start()
        runUntil(500)
        start()
        runUntil(10_000)
        assertEquals(listOf(1_500L to SipMediaEncryption.NONE), reports)
    }
}
