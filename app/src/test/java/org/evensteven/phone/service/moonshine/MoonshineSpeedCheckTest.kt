package org.evensteven.phone.service.moonshine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: the verdict of the speed check. Each side runs on its own thread with its own fake clock. */
class MoonshineSpeedCheckTest {

    private val clocks = ThreadLocal.withInitial { FakeClock() }
    private val sidesDone = AtomicInteger()
    private val feeds = AtomicInteger()
    private val stops = AtomicInteger()

    /** A pass on every third call, as with the 200 ms update interval of the library. */
    private inner class Side(val rtf: Double, val firstPassMs: Long = 0, val text: String = "words") : MoonshineDecoder {
        var beforeFeed: (Int) -> Unit = {}
        private lateinit var listener: (MoonshineEvent) -> Unit
        private var calls = 0

        override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
            this.listener = listener
        }

        override fun createStream() = 1
        override fun startStream(handle: Int) = Unit
        override fun stopStream(handle: Int) { stops.incrementAndGet() }
        override fun freeStream(handle: Int) = Unit

        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
            feeds.incrementAndGet()
            beforeFeed(++calls)
            if (calls % 3 != 0) return
            clocks.get().advance(if (calls == 3 && firstPassMs > 0) firstPassMs else (240 * rtf).toLong())
            listener(MoonshineEvent.LineTextChanged(1L, text))
        }

        fun error() = listener(MoonshineEvent.Error("x"))
    }

    private fun run(
        near: Side,
        far: Side,
        seconds: Int = 5,
        timeoutMs: Long = 20_000,
        tooHot: () -> Boolean = { false },
        cancelled: () -> Boolean = { false },
    ): CaptionSpeed = MoonshineSpeedCheck(
        speech = ShortArray(seconds * 16_000) { 5_000 },
        decoders = { if (it == PcmTapDirection.NEAR) near else far },
        nowMs = { clocks.get().read() },
        tooHot = tooHot,
        onSideDone = { sidesDone.incrementAndGet() },
    ).run(timeoutMs, cancelled)

    @Test
    fun fastOnlyWhenBothSidesKeepUpWithRoomToSpare() {
        assertEquals(CaptionSpeed.FAST, run(Side(0.5), Side(0.6)))
        assertEquals("the limit a paused side must reach", CaptionSpeed.SLOW, run(Side(0.5), Side(0.8)))
        assertEquals(CaptionSpeed.SLOW, run(Side(0.9), Side(0.5)))
        assertEquals(6, sidesDone.get())
    }

    @Test
    fun theSlowFirstPassDoesNotCount() {
        assertEquals(CaptionSpeed.FAST, run(Side(0.5, firstPassMs = 4_000), Side(0.5, firstPassMs = 4_000)))
    }

    @Test
    fun aVerySlowPhoneIsKnownBeforeTheAudioEnds() {
        assertEquals(CaptionSpeed.SLOW, run(Side(4.0), Side(4.0)))
        assertTrue("stopped early: ${feeds.get()}", feeds.get() < 2 * 63)
    }

    @Test
    fun bothSidesDecodeAtTheSameTime() {
        val together = CyclicBarrier(2)
        val meet: (Int) -> Unit = { if (it <= 10) together.await(10, TimeUnit.SECONDS) }
        val near = Side(0.5).apply { beforeFeed = meet }
        val far = Side(0.5).apply { beforeFeed = meet }
        assertEquals(CaptionSpeed.FAST, run(near, far))
    }

    @Test
    fun noTextMeansTheInputProvedNothing() {
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), Side(0.1, text = " ")))
    }

    @Test
    fun tooLittleAudioIsNoEvidence() {
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), Side(0.1), seconds = 1))
    }

    @Test
    fun anErrorIsUnknownNotFast() {
        val throwing = Side(0.1).apply { beforeFeed = { if (it == 20) throw IllegalStateException("engine") } }
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), throwing))
        val reporting = Side(0.1)
        reporting.beforeFeed = { if (it == 20) reporting.error() }
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), reporting))
    }

    @Test
    fun aHangingEngineTimesOut() {
        val release = CountDownLatch(1)
        fun hanging() = Side(0.1).apply { beforeFeed = { release.await() } }
        assertEquals(CaptionSpeed.UNKNOWN, run(hanging(), hanging(), timeoutMs = 100))
        assertEquals("the engine is still in use", 0, sidesDone.get())
        release.countDown()
        waitForSides(2)
    }

    @Test
    fun aCallThatIsAlreadyThereStartsNothing() {
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), Side(0.1), cancelled = { true }))
        assertEquals(0, feeds.get())
        assertEquals("the engine is given back", 2, sidesDone.get())
    }

    private fun waitForSides(count: Int) {
        val end = System.nanoTime() + 10_000_000_000L
        while (sidesDone.get() < count && System.nanoTime() < end) Thread.sleep(5)
        assertTrue("sides ended: ${sidesDone.get()}", sidesDone.get() >= count)
    }

    /** The model is closed when both sides are done, so they must end after the call they are in. */
    @Test
    fun aCallInTheMiddleEndsBothSidesAfterTheirRunningPass() {
        val inPass = CountDownLatch(2)
        val release = CountDownLatch(1)
        fun side() = Side(0.1).apply { beforeFeed = { if (it == 10) { inPass.countDown(); release.await() } } }
        assertEquals(CaptionSpeed.UNKNOWN, run(side(), side(), cancelled = { inPass.count == 0L }))
        assertEquals(0, sidesDone.get())
        release.countDown()
        waitForSides(2)
        assertEquals("no engine call after the running one", 20, feeds.get())
        assertEquals("no last pass either", 0, stops.get())
    }

    @Test
    fun anInterruptedWaitEndsTheCheck() {
        val inPass = CountDownLatch(2)
        val release = CountDownLatch(1)
        fun side() = Side(0.1).apply { beforeFeed = { if (it == 10) { inPass.countDown(); release.await() } } }
        var result: CaptionSpeed? = null
        var interrupted = false
        val caller = Thread {
            result = run(side(), side())
            interrupted = Thread.currentThread().isInterrupted
        }
        caller.start()
        inPass.await()
        caller.interrupt()
        caller.join(10_000)
        assertEquals(CaptionSpeed.UNKNOWN, result)
        assertTrue(interrupted)
        release.countDown()
        waitForSides(2)
        assertEquals(20, feeds.get())
    }

    @Test
    fun aHotPhoneIsUnknownBeforeAndAfterTheMeasurement() {
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), Side(0.1), tooHot = { true }))
        assertEquals("not even started", 0, feeds.get())
        assertEquals("the engine is given back", 2, sidesDone.get())
        assertEquals(CaptionSpeed.UNKNOWN, run(Side(0.1), Side(0.1), tooHot = { feeds.get() > 0 }))
    }
}
