package org.evensteven.phone.service

import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.service.NearWriteUpFixture.Companion.far
import org.evensteven.phone.service.NearWriteUpFixture.Companion.farGap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NearWriteUpRunnerTest {
    private val fixture = NearWriteUpFixture()

    @After
    fun tearDown() = fixture.close()

    private val farSide = ClosedTranscript(
        segments = TranscriptSanitizer.sanitize(listOf(far(500, "hello"), farGap(1200, 1800), far(2500, "bye"))).segments,
        meta = TranscriptMeta(actual = "MOONSHINE", gapCount = 1),
    )
    private val merged = listOf(
        "NEAR 0 w1", "FAR 500 hello", "NEAR 1000 w2", "FAR 1200 gap-1800", "NEAR 2000 w3", "FAR 2500 bye",
    )

    @Test
    fun `own lines go between the saved ones by time`() = with(fixture) {
        val id = savedCall(1, 2, 3, far = farSide)
        assertEquals(NearWriteUp.PENDING, tables.read(id)!!.meta.nearWriteUp)
        assertTrue(runner.run { false })
        assertEquals(merged, lines(id))
        val saved = tables.read(id)!!
        assertEquals((0L..5L).toList(), saved.segments.map { it.seq })
        assertEquals(
            TranscriptMeta(actual = "MOONSHINE", gapCount = 1, segmentCount = 6, nearWriteUp = NearWriteUp.DONE),
            saved.meta,
        )
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `a call without any text of the other person gets a transcript`() = with(fixture) {
        val id = savedCall(1)
        runner.run { false }
        assertEquals(listOf("NEAR 0 w1"), lines(id))
    }

    @Test
    fun `speech that gave no text is marked in the transcript`() = with(fixture) {
        engine = object : NearWriteUpEngine {
            override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean) =
                WriteUpResult.Done(emptyList(), unheard = listOf(200L..1_900L))
        }
        val id = savedCall(1, 2)
        runner.run { false }
        assertEquals(listOf("NEAR 200 gap-1900"), lines(id))
        assertEquals(1, tables.read(id)!!.meta.gapCount)
    }

    @Test
    fun `the live transcript may arrive after the write-up`() = with(fixture) {
        val id = savedCall(1, 2, 3)
        runner.run { false }
        tables.attach(id, farSide)
        assertEquals(merged, lines(id))
        assertEquals("MOONSHINE", tables.read(id)!!.meta.actual)
    }

    @Test
    fun `a kill at any step neither loses nor doubles the text`() {
        for (step in listOf("addPart", "seal", "bind")) for (after in listOf(false, true)) {
            NearWriteUpFixture().use { f ->
                with(f) {
                    val writer = files.open("call", CaptionDirection.NEAR)!!
                    writer.speak(1, 2, 3)
                    val id = addCall()
                    tables.attach(id, farSide)
                    if (after) dieAfter = step else dieBefore = step
                    assertThrows(NearWriteUpFixture.Killed::class.java) {
                        writer.commit(id)
                        runner.run { false }
                    }
                    restart()
                    runner.run { false }
                    val name = "$step after=$after"
                    if (step == "bind" && !after) {
                        assertEquals(name, NearWriteUp.NONE, state(id))
                    } else {
                        assertEquals(name, merged.filter { "gap" !in it }, lines(id).filter { "gap" !in it })
                        assertEquals(name, NearWriteUp.DONE, state(id))
                    }
                    assertTrue(name, audio().isEmpty())
                }
            }
        }
    }

    @Test
    fun `a long call continues after the last saved part`() = with(fixture) {
        val seconds = IntArray(200) { it + 1 }
        val id = savedCall(*seconds)
        engine = EchoEngine { if (it == 150) throw NearWriteUpFixture.Killed().also { dieBefore = "addPart" } }
        runner.run { false }
        val firstPart = lines(id).size
        assertTrue("$firstPart", firstPart in 105..119)
        assertEquals(NearWriteUp.PENDING, state(id))
        restart()
        val second = EchoEngine().also { engine = it }
        assertTrue(runner.run { false })
        assertEquals(firstPart + 1, second.heard.first())
        assertEquals(seconds.map { "NEAR ${(it - 1) * 1000} w$it" }, lines(id))
    }

    @Test
    fun `parts are cut where it is quiet`() = with(fixture) {
        val id = savedCall(*IntArray(130) { if (it == 110 || it == 111) 0 else 5000 })
        engine = EchoEngine { if (it == 0 && lines(id).isNotEmpty()) error("stop after the first part") }
        runner.run { false }
        assertEquals(111, lines(id).size)
    }

    @Test
    fun `a call that starts stops it at once and costs no attempt`() = with(fixture) {
        val id = savedCall(1, 2, 3)
        val heard = EchoEngine { if (it == 2) inCall = true }.also { engine = it }
        assertFalse(runner.run { false })
        assertEquals(listOf(1), heard.heard)
        assertEquals(0, queue.pending()!!.single().attempts)
        assertFalse(runner.run { false })
        assertEquals("not even started during the call", listOf(1), heard.heard)
        inCall = false
        engine = EchoEngine()
        assertTrue(runner.run { false })
        assertEquals(3, lines(id).size)
    }

    @Test
    fun `a hot phone waits, before and during the work`() = with(fixture) {
        savedCall(1, 2)
        val heard = EchoEngine { hot = true }.also { engine = it }
        hot = true
        assertFalse(runner.run { false })
        hot = false
        assertFalse(runner.run { false })
        assertTrue(heard.heard.isEmpty())
        assertEquals(0, queue.pending()!!.single().attempts)
        assertEquals(1, audio().size)
    }

    @Test
    fun `after five failures the audio is deleted and the transcript says so`() = with(fixture) {
        engine = null
        val id = savedCall(1, 2, 3, far = farSide)
        repeat(4) {
            assertFalse(runner.run { false })
            assertEquals(NearWriteUp.PENDING, state(id))
        }
        assertTrue(runner.run { false })
        assertEquals(NearWriteUp.FAILED, tables.read(id)!!.meta.nearWriteUp)
        assertTrue(audio().isEmpty())
        assertEquals(listOf("NEAR 0 gap-3000", "FAR 500 hello", "FAR 1200 gap-1800", "FAR 2500 bye"), lines(id))
    }

    @Test
    fun `an app that dies in every attempt gives up too`() = with(fixture) {
        val id = savedCall(1)
        repeat(5) { queue.setAttempts(id, queue.pending()!!.single().attempts + 1) }
        assertTrue(runner.run { false })
        assertEquals(NearWriteUp.FAILED, state(id))
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `a job that is always stopped before a part is done gives up in the end`() = with(fixture) {
        val id = savedCall(1)
        var stop = false
        engine = EchoEngine { stop = true }
        repeat(6) {
            stop = false
            runner.run { stop }
        }
        assertEquals(NearWriteUp.FAILED, state(id))
    }

    @Test
    fun `a kill between giving up and deleting still deletes`() = with(fixture) {
        val id = savedCall(1)
        now += NearWriteUpRunner.MAX_AGE_MS + 1
        dieAfter = "giveUp"
        assertThrows(NearWriteUpFixture.Killed::class.java) { runner.run { false } }
        assertEquals(1, audio().size)
        restart()
        assertTrue(audio().isEmpty())
        assertEquals(NearWriteUp.FAILED, state(id))
    }

    @Test
    fun `damaged audio is given up without another try, the next call goes on`() = with(fixture) {
        val bad = savedCall(1, 2)
        val file = audio().single()
        file.writeBytes(file.readBytes().also { it[100] = (it[100] + 1).toByte() })
        val good = savedCall(3)
        assertTrue(runner.run { false })
        assertEquals(listOf(NearWriteUp.FAILED, NearWriteUp.DONE), listOf(state(bad), state(good)))
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `missing audio is a failure, not a success`() = with(fixture) {
        val id = savedCall(1)
        audio().single().delete()
        runner.run { false }
        assertEquals(NearWriteUp.FAILED, state(id))
    }

    @Test
    fun `a call deleted during the write-up stays deleted`() = with(fixture) {
        val id = savedCall(1, 2)
        engine = EchoEngine {
            if (it == 2) {
                deleteCall(id)
                files.sweep()
            }
        }
        runner.run { false }
        assertTrue(audio().isEmpty())
        assertEquals(null, tables.read(id))
        assertTrue(queue.pending()!!.isEmpty())
    }

    @Test
    fun `saved audio deleted by the user leaves no state`() = with(fixture) {
        val id = savedCall(1, 2, 3, far = farSide)
        files.deleteAll()
        queue.forget(id)
        assertEquals(NearWriteUp.NONE, state(id))
        assertEquals("NEAR 0 gap-3000", lines(id).first())
        assertTrue(runner.run { false })
    }

    @Test
    fun `audio queued during a run asks for another run`() = with(fixture) {
        savedCall(1)
        var late = 0L
        engine = EchoEngine { if (it == 1) late = savedCall(2) }
        assertFalse(runner.run { false })
        assertTrue(runner.run { false })
        assertEquals(NearWriteUp.DONE, state(late))
    }

    @Test
    fun `the other person's side goes between the own lines by time`() = with(fixture) {
        val nearLive = ClosedTranscript(
            segments = TranscriptSanitizer.sanitize(
                listOf(
                    CaptionSegment(0, CaptionDirection.NEAR, CaptionKind.FINAL, "mine1", 500),
                    CaptionSegment(0, CaptionDirection.NEAR, CaptionKind.FINAL, "mine2", 2500),
                ),
            ).segments,
        )
        val id = savedCall(1, 2, 3, far = nearLive, side = CaptionDirection.FAR)
        assertEquals(CaptionDirection.FAR, info(id).side)
        assertTrue(runner.run { false })
        assertEquals(
            listOf("FAR 0 w1", "NEAR 500 mine1", "FAR 1000 w2", "FAR 2000 w3", "NEAR 2500 mine2"),
            lines(id),
        )
        assertEquals(NearWriteUp.DONE, state(id))
        assertEquals(CaptionDirection.FAR, info(id).side)
        assertEquals(null, info(id).failure)
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `attach after a fast write-up of the other side keeps its side`() = with(fixture) {
        val id = savedCall(1, 2, side = CaptionDirection.FAR)
        assertTrue(runner.run { false })
        tables.attach(id, farSide.copy(segments = farSide.segments.map { it.copy(direction = CaptionDirection.NEAR) }))
        assertEquals(CaptionDirection.FAR, info(id).side)
        assertEquals(NearWriteUp.DONE, state(id))
        assertEquals(listOf("FAR 0 w1", "NEAR 500 hello", "FAR 1000 w2", "NEAR 1200 gap-1800", "NEAR 2500 bye"), lines(id))
    }

    @Test
    fun `every failure reason is stored when giving up`() = with(fixture) {
        // No engine at all.
        engine = null
        val noModel = savedCall(1)
        repeat(5) { runner.run { false } }
        assertEquals(WriteUpFailure.NO_MODEL, info(noModel).failure)
        assertTrue(audio().isEmpty())

        // The engine fails.
        engine = object : NearWriteUpEngine {
            override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean) =
                WriteUpResult.Failed("boom")
        }
        val engineFailed = savedCall(1)
        repeat(5) { runner.run { false } }
        assertEquals(WriteUpFailure.ENGINE_FAILED, info(engineFailed).failure)

        // The engine throws.
        engine = object : NearWriteUpEngine {
            override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult {
                throw IllegalStateException("native gone")
            }
        }
        val thrown = savedCall(1)
        repeat(5) { runner.run { false } }
        assertEquals(WriteUpFailure.ENGINE_FAILED, info(thrown).failure)
    }

    @Test
    fun `damaged missing and keyless audio store their reason`() = with(fixture) {
        val damaged = savedCall(1, 2)
        val file = audio().single()
        file.writeBytes(file.readBytes().also { it[100] = (it[100] + 1).toByte() })
        assertTrue(runner.run { false })
        assertEquals(WriteUpFailure.AUDIO_DAMAGED, info(damaged).failure)
        assertEquals("NEAR 0 gap-2000", lines(damaged).single())

        val missing = savedCall(1)
        audio().single().delete()
        runner.run { false }
        assertEquals(WriteUpFailure.AUDIO_DAMAGED, info(missing).failure)

        engine = EchoEngine()
        val keyless = savedCall(1)
        key = null
        repeat(5) { runner.run { false } }
        assertEquals(WriteUpFailure.KEY_LOST, info(keyless).failure)
        assertTrue(audio().isEmpty())
    }

    @Test
    fun `audio older than a day expires as too old, even hot and in a call`() = with(fixture) {
        val id = savedCall(1, 2, side = CaptionDirection.FAR)
        now += NearWriteUpRunner.MAX_AGE_MS + 1
        inCall = true
        hot = true
        batteryLow = true
        assertTrue(runner.expireOld())
        assertEquals(NearWriteUp.FAILED, state(id))
        assertEquals(WriteUpFailure.TOO_OLD, info(id).failure)
        assertEquals(CaptionDirection.FAR, info(id).side)
        assertTrue(audio().isEmpty())
        assertEquals(listOf("FAR 0 gap-2000"), lines(id))
    }

    @Test
    fun `expiry is due exactly a day after the audio was saved`() {
        assertEquals(0L, NearWriteUpRunner.expiryLatencyMs(1_000L, 1_000L + NearWriteUpRunner.MAX_AGE_MS + 5))
        assertEquals(
            NearWriteUpRunner.MAX_AGE_MS - 5,
            NearWriteUpRunner.expiryLatencyMs(1_000L, 1_005L),
        )
        assertTrue("promised: 24 hours, with room for Doze", NearWriteUpRunner.MAX_AGE_MS <= 18L * 60 * 60 * 1000)
    }

    @Test
    fun `a low battery waits before and during the work and costs no attempt`() = with(fixture) {
        val id = savedCall(1, 2, 3)
        val heard = EchoEngine { if (it == 2) batteryLow = true }.also { engine = it }
        batteryLow = true
        assertFalse(runner.run { false })
        batteryLow = false
        assertFalse(runner.run { false })
        assertEquals(listOf(1), heard.heard)
        assertEquals(0, queue.pending()!!.single().attempts)
        assertEquals(NearWriteUp.PENDING, state(id))
        batteryLow = false
        engine = EchoEngine()
        assertTrue(runner.run { false })
        assertEquals(3, lines(id).size)
    }

    @Test
    fun `cancelling while writing up deletes the audio and writes nothing more`() = with(fixture) {
        val id = savedCall(1, 2, 3, far = farSide)
        engine = EchoEngine { if (it == 2) cancel(id) }
        runner.run { false }
        assertTrue(audio().isEmpty())
        assertTrue(queue.pending()!!.isEmpty())
        assertEquals(NearWriteUp.NONE, state(id))
        assertEquals(
            listOf("NEAR 0 gap-3000", "FAR 500 hello", "FAR 1200 gap-1800", "FAR 2500 bye"),
            lines(id),
        )
    }

    @Test
    fun `cancelling a waiting write-up deletes its audio at once`() = with(fixture) {
        val id = savedCall(1, 2)
        cancel(id)
        assertTrue(audio().isEmpty())
        assertEquals(NearWriteUp.NONE, state(id))
        assertTrue(runner.run { false })
        assertEquals(null, tables.read(id))
    }

    @Test
    fun `a crash between saving the text and deleting the audio leaves the text`() = with(fixture) {
        val id = savedCall(1, 2)
        dieAfter = "addPart"
        assertThrows(NearWriteUpFixture.Killed::class.java) { runner.run { false } }
        assertEquals(NearWriteUp.DONE, state(id))
        assertEquals(1, audio().size)
        restart()
        assertTrue(audio().isEmpty())
        assertEquals(listOf("NEAR 0 w1", "NEAR 1000 w2"), lines(id))
    }

    @Test
    fun `the same part is saved only once`() = with(fixture) {
        val id = savedCall(1, 2)
        val entry = tables.pending().single()
        val near = listOf(CaptionSegment(0, CaptionDirection.NEAR, CaptionKind.FINAL, "w1", 0))
        assertTrue(tables.addPart(entry, nextFrame = 1, resumeMs = 1000, segments = near, last = false))
        assertFalse(tables.addPart(entry, nextFrame = 1, resumeMs = 1000, segments = near, last = false))
        assertEquals(listOf("NEAR 0 w1"), lines(id))
        assertEquals(1, tables.pending().single().nextFrame)
    }
}
