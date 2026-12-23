package org.evensteven.phone.service

import android.app.job.JobScheduler
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CompletableFuture
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** #834 on a device: the real Keystore key, the encrypted history and the job. Needs a phone without a call. */
@RunWith(AndroidJUnit4::class)
class NearWriteUpInstrumentedTest {
    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as EvenStevenApp
    private val log = app.callLogRepository
    private val writeUps = app.nearWriteUps
    private val realEngine = writeUps.engine
    private val name = "near-write-up-${System.nanoTime()}"
    private val dir = File(app.noBackupFilesDir, "nearaudio")

    @After
    fun tearDown() {
        writeUps.engine = realEngine
        log.deleteCallRecords(log.callLogs.value.filter { it.remoteName == name })
    }

    private fun waitFor(what: String, seconds: Int = 20, condition: () -> Boolean) {
        repeat(seconds * 10) {
            if (condition()) return
            Thread.sleep(100)
        }
        throw AssertionError("timed out: $what")
    }

    private fun saveCall(): Long {
        val writer = checkNotNull(writeUps.store.open("test", CaptionDirection.NEAR)) { "no recording possible" }
        repeat(3) { second -> writer.append(second * 1000L, ShortArray(16_000) { 1000 }) }
        val far = CaptionSegment(0, CaptionDirection.FAR, CaptionKind.FINAL, "hello", 500)
        log.addSipCallRecord(
            remoteNumber = "+15550100",
            remoteName = name,
            accountId = "a",
            accountLabel = "A",
            direction = CallDirection.INCOMING,
            timestampMs = System.currentTimeMillis(),
            durationSec = 3,
            transcriptFuture = CompletableFuture.completedFuture(ClosedTranscript(listOf(far))),
            nearAudio = writer,
        )
        waitFor("call row") { log.callLogs.value.any { it.remoteName == name } }
        val id = log.callLogs.value.first { it.remoteName == name }.localDbId!!
        waitFor("queued") { log.nearWriteUps.value[id]?.state == NearWriteUp.PENDING }
        return id
    }

    @Test
    fun theKeystoreKeyIsTheSameEveryTime() {
        writeUps.store.open("test", CaptionDirection.NEAR)!!.discard()
        val first = KeystoreNearAudioKey(app, dir).load(mayReplace = false)
        assertNotNull(first)
        assertArrayEquals(first, KeystoreNearAudioKey(app, dir).load(mayReplace = false))
    }

    @Test
    fun theJobWritesUpTheOwnSideAndDeletesTheAudio() {
        assumeTrue("only on a phone where nothing else waits", dir.listFiles().isNullOrEmpty())
        writeUps.engine = {
            object : NearWriteUpEngine {
                override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult =
                    WriteUpResult.Done(audio.map { WriteUpLine(it.tMs, "own ${it.samples.size}") }.toList())
            }
        }
        val id = saveCall()
        waitFor("scheduled") {
            app.getSystemService(JobScheduler::class.java).getPendingJob(NearWriteUps.JOB_ID) != null ||
                log.nearWriteUps.value[id]?.state == NearWriteUp.DONE
        }
        waitFor("written up", seconds = 120) { log.nearWriteUps.value[id]?.state == NearWriteUp.DONE }
        val saved = log.transcriptForCall(id)!!
        assertEquals(listOf("own 16000", "hello", "own 16000", "own 16000"), saved.segments.map { it.text })
        assertEquals(NearWriteUp.DONE, saved.meta.nearWriteUp)
        waitFor("audio deleted") { dir.listFiles().isNullOrEmpty() }
    }

    @Test
    fun deletingTheCallDeletesItsAudio() {
        val before = dir.listFiles().orEmpty().toSet()
        val id = saveCall()
        val audio = dir.listFiles().orEmpty().toSet() - before
        assertEquals(1, audio.size)
        log.deleteCallRecords(log.callLogs.value.filter { it.localDbId == id })
        waitFor("audio deleted") { audio.none { it.exists() } }
        waitFor("state gone") { id !in log.nearWriteUps.value }
        assertNull(log.transcriptForCall(id))
    }
}
