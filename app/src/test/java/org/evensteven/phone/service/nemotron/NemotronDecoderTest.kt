package org.evensteven.phone.service.nemotron

import java.io.File
import java.nio.file.Files
import org.evensteven.phone.service.moonshine.LegDecoderCore
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NemotronDecoderTest {

    /** Buffers like the real model: a pass needs 1.21 s and moves on by 1.12 s. */
    private class FakeStream(private val clock: LongArray, private val passCostMs: Long = 0) : NemotronStream {
        val passes = ArrayDeque<String>()
        var spoken = StringBuilder()
        var decoded = 0
        var resets = 0
        var closed = false
        var failNext = false
        private var bufferedMs = 0L

        override fun accept(samples: FloatArray, sampleRateHz: Int) {
            check(!closed)
            bufferedMs += samples.size * 1000L / sampleRateHz
        }

        override fun isReady() = bufferedMs > NemotronTuning.WINDOW_MS
        override fun decode() {
            if (failNext) { failNext = false; error("a secret word") }
            bufferedMs -= NemotronTuning.PASS_MS
            clock[0] += passCostMs
            decoded++
            spoken.append(passes.removeFirstOrNull().orEmpty())
        }

        override fun text() = spoken.toString()
        override fun reset() { resets++; spoken = StringBuilder() }
        override fun close() { closed = true }
    }

    private class Sink : CaptionSink {
        val finals = ArrayList<Pair<PcmTapDirection, String>>()
        val partials = ArrayList<String>()
        val gaps = ArrayList<String>()
        override fun onPartial(key: CaptionKey, text: String) { partials += text }
        override fun onFinal(key: CaptionKey, text: String) { finals += key.direction to text }
        override fun onGap(key: CaptionKey, category: String) { gaps += category }
    }

    private val clock = longArrayOf(1_000L)
    private val events = ArrayList<MoonshineEvent>()
    private val streams = ArrayList<FakeStream>()
    private val decoder = NemotronDecoder({ true }) { FakeStream(clock).also(streams::add) }
        .also { it.setEventListener(events::add); it.startStream(1) }

    private fun pass(vararg texts: String) {
        streams.last().passes += texts
        repeat(texts.size) { decoder.addAudio(1, ShortArray((NemotronTuning.PASS_MS * 16).toInt()), 16_000) }
    }

    private fun warmUp() = decoder.addAudio(1, ShortArray(16 * 100), 16_000)

    @Test
    fun aPassWithoutNewTextEndsTheLine() {
        warmUp()
        pass(" Hello", " there.", "", " Next", "")
        assertEquals(
            listOf(
                MoonshineEvent.LineStarted(1, "Hello"),
                MoonshineEvent.LineTextChanged(1, "Hello there."),
                MoonshineEvent.LineCompleted(1, "Hello there."),
                MoonshineEvent.LineStarted(2, "Next"),
                MoonshineEvent.LineCompleted(2, "Next"),
            ),
            events,
        )
    }

    @Test
    fun aLongLineIsCutAtASentenceEndAndLosesNoWord() {
        warmUp()
        val all = (1..30).map { if (it % 4 == 0) " number$it said." else " number$it keeps talking" }
        pass(*all.toTypedArray(), "")
        val done = events.filterIsInstance<MoonshineEvent.LineCompleted>()
        assertTrue(done.size > 1)
        assertTrue(done.dropLast(1).all { it.text.endsWith(".") && it.text.length <= NemotronTuning.MAX_LINE_CHARS })
        assertEquals(all.joinToString("").trim(), done.joinToString(" ") { it.text })
        assertEquals(done.size, done.map { it.lineId }.toSet().size)
    }

    @Test
    fun textIsForgottenOnlyInAPauseAndTheNextLineIsComplete() {
        warmUp()
        pass(*Array(500) { " wordnumber" }, "", " After", "")
        assertEquals(1, streams.single().resets)
        assertEquals("After", (events.last() as MoonshineEvent.LineCompleted).text)
    }

    @Test
    fun stoppingBringsOutTheWordsStillInTheBuffer() {
        streams.last().passes += listOf(" Bye.")
        decoder.addAudio(1, ShortArray(16 * 500), 16_000)
        assertTrue(events.isEmpty())
        decoder.stopStream(1)
        assertEquals(MoonshineEvent.LineCompleted(1, "Bye."), events.last())
    }

    @Test
    fun startingOverClosesTheOldStreamAndDropsItsText() {
        warmUp()
        pass(" Old")
        decoder.startStream(1)
        assertTrue(streams[0].closed)
        warmUp()
        pass(" New", "")
        assertEquals("New", (events.last() as MoonshineEvent.LineCompleted).text)
        decoder.freeStream(1)
        assertTrue(streams[1].closed)
    }

    @Test
    fun anErrorCarriesOnlyItsKind() {
        warmUp()
        streams.last().failNext = true
        pass("")
        assertEquals(listOf(MoonshineEvent.Error("IllegalStateException")), events)
    }

    // ---- with the real leg core ----

    private val sink = Sink()
    private val legStreams = ArrayList<FakeStream>()

    private fun core(passCostMs: Long, settled: () -> Boolean = { true }) = MoonshineBackendCore(
        sink = sink,
        decoderFactory = { NemotronDecoder(settled) { FakeStream(clock, passCostMs).also(legStreams::add) } },
        config = NemotronTuning.config(),
        nowMs = { clock[0] },
    )

    private var capturedAt = 0L

    private fun chunk(side: PcmTapDirection, loud: Boolean) =
        PcmChunk("call", side, 1L, 0L, ShortArray(1_280) { if (loud) 8_000 else 0 }, capturedAt)

    @Test
    fun aSentenceIsFinishedInTheSilenceAfterIt() {
        val leg: LegDecoderCore = core(0).also { it.start() }.leg(PcmTapDirection.FAR)
        leg.step()
        legStreams.single().passes += " Done."
        for (n in 0 until 60) {
            leg.pushPcm(chunk(PcmTapDirection.FAR, loud = n < 10))
            capturedAt += 80
            leg.step()
        }
        assertEquals(listOf(PcmTapDirection.FAR to "Done."), sink.finals)
        assertTrue("silence must stop reaching the model", leg.chunksGatedOut > 10)
    }

    @Test
    fun oneThreadServesBothSidesAndMeasuresEachAlone() {
        val core = core(passCostMs = 224)
        core.start()
        PcmTapDirection.entries.forEach { core.step(it) } // opens the streams, NEAR first
        legStreams[0].passes += List(3) { " near$it" }
        legStreams[1].passes += List(3) { " far$it" }
        var pushed = 0
        val loop = TwoSideLoop(core, idle = {
            if (pushed++ < 45) {
                PcmTapDirection.entries.forEach { core.pushPcm(chunk(it, loud = true)) }
                capturedAt += 80
                clock[0] += 80
            } else {
                core.requestStop()
            }
        })
        loop.run()
        assertTrue(loop.unfinished().isEmpty())
        assertEquals(
            setOf(PcmTapDirection.NEAR to "near0 near1 near2", PcmTapDirection.FAR to "far0 far1 far2"),
            sink.finals.toSet(),
        )
        assertTrue(sink.gaps.isEmpty())
        assertTrue(legStreams.all { it.closed })
        for (side in PcmTapDirection.entries) {
            assertEquals(0.2, core.leg(side).rtfSnapshot()!!.rtf, 0.03)
        }
    }

    @Test
    fun aProbeIsLongEnoughToMeasureSomething() {
        val config = NemotronTuning.config()
        assertTrue(config.probeChunks * config.chunkMs > NemotronTuning.WINDOW_MS + NemotronTuning.PASS_MS)
        assertTrue(config.gateHangoverMs >= NemotronTuning.FLUSH_MS)
    }

    @Test
    fun aFailedLoadEndsTheLegWithoutHoldingAudio() {
        val decoder = NemotronDecoder({ true }) { throw IllegalStateException("model not loaded") }
        val leg = LegDecoderCore(PcmTapDirection.NEAR, sink, decoder, NemotronTuning.config(), nowMs = { clock[0] })
        leg.start()
        leg.pushPcm(chunk(PcmTapDirection.NEAR, loud = true))
        assertTrue(leg.step())
        assertEquals(0, leg.queueSize())
    }

    @Test
    fun anInterruptedCopyIsNotAModel() {
        val root = Files.createTempDirectory("nemotron").toFile()
        try {
            val files = NemotronModelFiles(root)
            assertFalse(files.present())
            files.dir.mkdirs()
            NemotronModelFiles.FILES.forEach { f ->
                java.io.RandomAccessFile(File(files.dir, f.name), "rw").use { it.setLength(f.bytes) }
            }
            assertTrue(files.present())
            java.io.RandomAccessFile(File(files.dir, NemotronModelFiles.ENCODER), "rw").use { it.setLength(1_000) }
            assertFalse(files.present())
        } finally {
            root.deleteRecursively()
        }
    }
}
